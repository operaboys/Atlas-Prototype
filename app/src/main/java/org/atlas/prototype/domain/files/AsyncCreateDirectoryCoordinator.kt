package org.atlas.prototype.domain.files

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
    private val idGenerator: ExecutionIdGenerator = UuidExecutionIdGenerator
) {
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
                    buffered.forEach(::applyEventLocked)
                }
                is DirectoryDispatchReceipt.Rejected -> {
                    if (buffered.isEmpty()) {
                        applyEventLocked(DirectoryExecutionEvent.DispatchRejected(id, receipt.reason, receipt.error))
                    } else {
                        applyEventLocked(DirectoryExecutionEvent.OutcomeUncertain(
                            id, "Dispatch receipt contradicted an early callback."
                        ))
                        // Contradictory evidence is not silently promoted to success.
                    }
                }
                null -> {
                    applyEventLocked(DirectoryExecutionEvent.OutcomeUncertain(
                        id, "Dispatch threw or returned no reliable receipt."
                    ))
                    // A correlated authoritative completion may still reconcile UNKNOWN.
                    buffered.forEach(::applyEventLocked)
                }
            }
            Submission(id, repository.get(id))
        }
    }

    fun accept(event: DirectoryExecutionEvent): DirectoryExecution? = synchronized(lock) {
        if (event.executionId in dispatching) {
            earlyEvents.getValue(event.executionId).add(event)
            repository.get(event.executionId)
        } else {
            applyEventLocked(event)
            repository.get(event.executionId)
        }
    }

    private fun receiveDuringOrAfterDispatch(event: DirectoryExecutionEvent) {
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
        if (next != current && !repository.update(next)) {
            throw IllegalStateException(
                "Execution state update was not persisted for ${event.executionId.value}."
            )
        }
    }
}
