package org.atlas.prototype.domain.files

import org.atlas.prototype.observability.ExecutionEventObserver
import org.atlas.prototype.observability.NoOpExecutionEventObserver
import org.atlas.prototype.observability.SafeExecutionEventEmitter
import org.atlas.prototype.observability.model.*

/**
 * Coordinates asynchronous CreateDirectory submissions.
 *
 * External adapter code is never called while holding the coordinator lock. A per-execution
 * dispatch marker buffers callbacks racing with the dispatch receipt.
 */
class AsyncCreateDirectoryCoordinator(
    private val validator: CreateDirectoryValidator,
    private val port: AsyncDirectoryCreationPort,
    private val repository: DirectoryExecutionRepository,
    private val idGenerator: ExecutionIdGenerator = UuidExecutionIdGenerator,
    eventObserver: ExecutionEventObserver = NoOpExecutionEventObserver
) {
    private val eventEmitter = SafeExecutionEventEmitter(eventObserver)
    data class Submission(
        val executionId: ExecutionId,
        val execution: DirectoryExecution?
    )

    private val lock = Any()
    private val dispatching = mutableSetOf<ExecutionId>()
    private val earlyEvents = mutableMapOf<ExecutionId, MutableList<DirectoryExecutionEvent>>()

    fun submit(input: CreateDirectoryInput): Submission {
        val id = idGenerator.newId()
        val validation = validator.validate(input)
        if (!validation.isValid) {
            return Submission(id, DirectoryExecution(
                executionId = id,
                status = DirectoryExecutionStatus.FAILED,
                error = validation.errors.first()
            ))
        }

        val request = DirectoryCreationRequest(id, input.parent, input.directoryName, input.conflictPolicy)
        val prepared = DirectoryExecution(
            executionId = id,
            request = DirectoryExecutionRequestSnapshot(
                parentReferenceId = input.parent.referenceId,
                parentKind = input.parent.kind,
                parentProvenance = input.parent.provenance,
                directoryName = input.directoryName,
                conflictPolicy = input.conflictPolicy
            )
        )

        synchronized(lock) {
            if (!repository.insertIfAbsent(prepared)) return Submission(id, null)
            dispatching += id
            earlyEvents[id] = mutableListOf()
        }

        eventEmitter.emit(
            id.value, EventType.EXECUTION_PHASE_CHANGED, ComponentCode.ACTION_ENGINE,
            EventPhase.DISPATCHING, executionPhase = ExecutionPhase.DISPATCHING,
            dispatchState = DispatchState.NOT_STARTED
        )

        // Do not hold the coordinator lock across adapter code. The adapter may call the
        // event sink synchronously or from another thread before returning its receipt.
        val receipt = try {
            port.dispatch(request, DirectoryExecutionEventSink { event ->
                if (event.executionId == id) receiveDuringOrAfterDispatch(event)
            })
        } catch (error: Exception) {
            null
        }

        return synchronized(lock) {
            val buffered = earlyEvents.remove(id).orEmpty()
            dispatching -= id

            when (receipt) {
                DirectoryDispatchReceipt.Accepted -> {
                    applyEventLocked(DirectoryExecutionEvent.DispatchAccepted(id))
                    eventEmitter.emit(
                        id.value, EventType.EXECUTION_DISPATCHED, ComponentCode.ACTION_ENGINE,
                        EventPhase.ACCEPTED, executionPhase = ExecutionPhase.WAITING_CALLBACK,
                        dispatchState = DispatchState.ACKNOWLEDGED
                    )
                    buffered.forEach(::applyEventLocked)
                }
                is DirectoryDispatchReceipt.Rejected -> {
                    if (buffered.isEmpty()) {
                        applyEventLocked(DirectoryExecutionEvent.DispatchRejected(id, receipt.reason, receipt.error))
                        eventEmitter.emit(
                            id.value, EventType.EXECUTION_FAILED, ComponentCode.ACTION_ENGINE,
                            EventPhase.FAILED, EventOutcome.FAILURE,
                            ExecutionPhase.TERMINAL, DispatchState.REJECTED, EventSeverity.WARNING
                        )
                    } else {
                        applyEventLocked(DirectoryExecutionEvent.OutcomeUncertain(
                            id, "Dispatch receipt contradicted an early callback."
                        ))
                        eventEmitter.emit(
                            id.value, EventType.EXECUTION_PHASE_CHANGED, ComponentCode.ACTION_ENGINE,
                            EventPhase.UNKNOWN, EventOutcome.UNKNOWN,
                            ExecutionPhase.TERMINAL, DispatchState.REJECTED, EventSeverity.WARNING
                        )
                        // Contradictory evidence is not silently promoted to success.
                    }
                }
                null -> {
                    applyEventLocked(DirectoryExecutionEvent.OutcomeUncertain(
                        id, "Dispatch threw or returned no reliable receipt."
                    ))
                    eventEmitter.emit(
                        id.value, EventType.EXECUTION_PHASE_CHANGED, ComponentCode.ACTION_ENGINE,
                        EventPhase.UNKNOWN, EventOutcome.UNKNOWN,
                        ExecutionPhase.TERMINAL, DispatchState.NOT_STARTED, EventSeverity.WARNING
                    )
                    // A correlated authoritative completion may still reconcile UNKNOWN.
                    buffered.forEach(::applyEventLocked)
                }
            }
            Submission(id, repository.get(id))
        }
    }

    fun accept(event: DirectoryExecutionEvent): DirectoryExecution? = synchronized(lock) {
        if (event !is DirectoryExecutionEvent.DispatchAccepted &&
            event !is DirectoryExecutionEvent.DispatchRejected
        ) {
            eventEmitter.emit(
                event.executionId.value, EventType.EXECUTION_PHASE_CHANGED, ComponentCode.ACTION_ENGINE,
                EventPhase.CALLBACK_RECEIVED, executionPhase = ExecutionPhase.WAITING_CALLBACK,
                dispatchState = DispatchState.ACKNOWLEDGED
            )
        }
        if (event.executionId in dispatching) {
            earlyEvents.getValue(event.executionId).add(event)
            repository.get(event.executionId)
        } else {
            applyEventLocked(event)
            repository.get(event.executionId)
        }
    }

    private fun receiveDuringOrAfterDispatch(event: DirectoryExecutionEvent) {
        eventEmitter.emit(
            event.executionId.value, EventType.EXECUTION_PHASE_CHANGED, ComponentCode.ACTION_ENGINE,
            EventPhase.CALLBACK_RECEIVED, executionPhase = ExecutionPhase.WAITING_CALLBACK,
            dispatchState = DispatchState.ACKNOWLEDGED
        )
        synchronized(lock) {
            if (event.executionId in dispatching) {
                earlyEvents.getValue(event.executionId).add(event)
            } else {
                applyEventLocked(event)
            }
        }
    }

    private fun applyEventLocked(event: DirectoryExecutionEvent) {
        val current = repository.get(event.executionId) ?: return
        val next = DirectoryExecutionReducer.apply(current, event)
        if (next != current) {
            if (!repository.update(next)) {
                throw IllegalStateException(
                    "Execution state update was not persisted for ${event.executionId.value}."
                )
            }
            when (event) {
                is DirectoryExecutionEvent.CompletionVerified -> eventEmitter.emit(
                    event.executionId.value, EventType.EXECUTION_COMPLETED, ComponentCode.ACTION_ENGINE,
                    EventPhase.COMPLETED, EventOutcome.SUCCESS, ExecutionPhase.TERMINAL,
                    DispatchState.ACKNOWLEDGED
                )
                is DirectoryExecutionEvent.CompletionFailed -> eventEmitter.emit(
                    event.executionId.value, EventType.EXECUTION_FAILED, ComponentCode.ACTION_ENGINE,
                    EventPhase.FAILED, EventOutcome.FAILURE, ExecutionPhase.TERMINAL,
                    DispatchState.ACKNOWLEDGED, EventSeverity.ERROR
                )
                is DirectoryExecutionEvent.OutcomeUncertain -> eventEmitter.emit(
                    event.executionId.value, EventType.EXECUTION_PHASE_CHANGED, ComponentCode.ACTION_ENGINE,
                    EventPhase.UNKNOWN, EventOutcome.UNKNOWN, ExecutionPhase.TERMINAL,
                    DispatchState.TIMED_OUT, EventSeverity.WARNING
                )
                else -> Unit
            }
        }
    }
}
