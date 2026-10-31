package org.atlas.prototype.domain.files

/**
 * Domain-side state model for an adapter whose execution and confirmation are asynchronous.
 * This model contains no Android, Intent, PendingIntent, SAF, Termux, or coroutine types.
 */
enum class DirectoryExecutionStatus {
    PREPARED,
    DISPATCHED,
    SUCCEEDED,
    FAILED,
    UNKNOWN
}

data class DirectoryExecution(
    val executionId: ExecutionId,
    val status: DirectoryExecutionStatus = DirectoryExecutionStatus.PREPARED,
    val createdLocation: CreatedLocationRef? = null,
    val error: ActionError? = null
)

sealed interface DirectoryExecutionEvent {
    val executionId: ExecutionId

    data class DispatchAccepted(override val executionId: ExecutionId) : DirectoryExecutionEvent
    data class DispatchRejected(override val executionId: ExecutionId, val reason: String? = null) : DirectoryExecutionEvent
    data class CompletionVerified(override val executionId: ExecutionId, val location: CreatedLocationRef) : DirectoryExecutionEvent
    data class CompletionFailed(override val executionId: ExecutionId, val error: ActionError) : DirectoryExecutionEvent
    data class OutcomeUncertain(override val executionId: ExecutionId, val reason: String? = null) : DirectoryExecutionEvent
}

/**
 * Pure reducer. Events for another execution are ignored. UNKNOWN may be reconciled by
 * later authoritative evidence, but a terminal verified result is never overwritten.
 */
object DirectoryExecutionReducer {
    fun apply(current: DirectoryExecution, event: DirectoryExecutionEvent): DirectoryExecution {
        if (event.executionId != current.executionId) return current

        return when (event) {
            is DirectoryExecutionEvent.DispatchAccepted ->
                if (current.status == DirectoryExecutionStatus.PREPARED)
                    current.copy(status = DirectoryExecutionStatus.DISPATCHED)
                else current

            is DirectoryExecutionEvent.DispatchRejected ->
                if (current.status == DirectoryExecutionStatus.PREPARED)
                    current.copy(
                        status = DirectoryExecutionStatus.FAILED,
                        error = ActionError(
                            ActionErrorCategory.ADAPTER_REJECTED,
                            ActionErrorSource.ADAPTER,
                            "The operation was rejected before it started.",
                            event.reason
                        )
                    )
                else current

            is DirectoryExecutionEvent.CompletionVerified ->
                if (current.status == DirectoryExecutionStatus.DISPATCHED ||
                    current.status == DirectoryExecutionStatus.UNKNOWN)
                    current.copy(
                        status = DirectoryExecutionStatus.SUCCEEDED,
                        createdLocation = event.location,
                        error = null
                    )
                else current

            is DirectoryExecutionEvent.CompletionFailed ->
                if (current.status == DirectoryExecutionStatus.DISPATCHED ||
                    current.status == DirectoryExecutionStatus.UNKNOWN)
                    current.copy(
                        status = DirectoryExecutionStatus.FAILED,
                        createdLocation = null,
                        error = event.error
                    )
                else current

            is DirectoryExecutionEvent.OutcomeUncertain ->
                if (current.status == DirectoryExecutionStatus.PREPARED ||
                    current.status == DirectoryExecutionStatus.DISPATCHED)
                    current.copy(
                        status = DirectoryExecutionStatus.UNKNOWN,
                        error = ActionError(
                            ActionErrorCategory.FILESYSTEM_FAILURE,
                            ActionErrorSource.RUNTIME,
                            "The outcome could not be confirmed.",
                            event.reason
                        )
                    )
                else current
        }
    }
}
