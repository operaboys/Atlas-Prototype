package org.atlas.prototype.domain.files

/**
 * Coordinates one asynchronous CreateDirectory submission.
 *
 * The repository reservation is committed before the adapter is called. Events emitted
 * re-entrantly during dispatch are buffered until the dispatch receipt is known.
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

    fun submit(input: CreateDirectoryInput): Submission = synchronized(lock) {
        val id = idGenerator.newId()
        val validation = validator.validate(input)
        if (!validation.isValid) {
            return@synchronized Submission(id, DirectoryExecution(
                executionId = id,
                status = DirectoryExecutionStatus.FAILED,
                error = validation.errors.first()
            ))
        }

        val request = DirectoryCreationRequest(id, input.parent, input.directoryName, input.conflictPolicy)
        val prepared = DirectoryExecution(id)
        if (!repository.insertIfAbsent(prepared)) {
            return@synchronized Submission(id, null)
        }

        dispatching += id
        earlyEvents[id] = mutableListOf()
        val receipt = try {
            port.dispatch(request, DirectoryExecutionEventSink { event ->
                synchronized(lock) {
                    if (event.executionId != id) return@synchronized
                    if (id in dispatching) earlyEvents.getValue(id).add(event)
                    else applyEventLocked(event)
                }
            })
        } catch (error: Exception) {
            null
        }

        val buffered = earlyEvents.remove(id).orEmpty()
        dispatching -= id

        when (receipt) {
            DirectoryDispatchReceipt.Accepted -> {
                applyEventLocked(DirectoryExecutionEvent.DispatchAccepted(id))
                buffered.forEach(::applyEventLocked)
            }
            is DirectoryDispatchReceipt.Rejected -> {
                if (buffered.isEmpty()) {
                    applyEventLocked(DirectoryExecutionEvent.DispatchRejected(id, receipt.reason))
                } else {
                    applyEventLocked(DirectoryExecutionEvent.OutcomeUncertain(id, "Dispatch receipt contradicted an early callback."))
                    // A rejection is authoritative only when no callback was emitted.
                    // Conflicting evidence remains UNKNOWN; do not promote it to success.
                }
            }
            null -> {
                applyEventLocked(DirectoryExecutionEvent.OutcomeUncertain(id, "Dispatch threw or returned no reliable receipt."))
                buffered.forEach(::applyEventLocked)
            }
        }

        Submission(id, repository.get(id))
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

    private fun applyEventLocked(event: DirectoryExecutionEvent) {
        val current = repository.get(event.executionId) ?: return
        val next = DirectoryExecutionReducer.apply(current, event)
        if (next != current) repository.update(next)
    }
}
