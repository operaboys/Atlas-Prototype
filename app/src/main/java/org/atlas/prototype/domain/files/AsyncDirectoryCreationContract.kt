package org.atlas.prototype.domain.files

enum class DirectoryExecutionStatus { PREPARED, DISPATCHED, SUCCEEDED, FAILED, UNKNOWN }


enum class ExecutionJournalEventType {
    EXECUTION_PREPARED, DISPATCH_ACCEPTED, COMPLETION_VERIFIED,
    COMPLETION_FAILED, OUTCOME_UNCERTAIN, TERMUX_PHASE
}
enum class ExecutionJournalSource { COORDINATOR, EXECUTION_REPOSITORY, TERMUX_ADAPTER }
enum class ExecutionJournalSeverity { INFO, WARNING, ERROR }
enum class ExecutionJournalPhase {
    PARENT_CANONICAL, PARENT_DIRECTORY, PARENT_WRITABLE, CREATE, VERIFY, CLASSIFY_CREATE_FAILURE
}
enum class ExecutionJournalOutcome {
    PREPARED, DISPATCHED, SUCCEEDED, FAILED, UNKNOWN,
    DISPATCH_ATTEMPTED, CALLBACK_RECEIVED, RESULT_ACCEPTED, RESULT_UNPARSEABLE
}

/** Read-only, privacy-bounded view of a persisted execution event. */
data class ExecutionJournalEntry(
    val sequence: Long,
    val occurredAtEpochMillis: Long,
    val type: ExecutionJournalEventType,
    val source: ExecutionJournalSource,
    val severity: ExecutionJournalSeverity,
    val phase: ExecutionJournalPhase?,
    val outcome: ExecutionJournalOutcome?,
    val errorCategory: ActionErrorCategory?
)

/** Immutable, platform-neutral snapshot needed to reconcile the exact requested target. */
data class DirectoryExecutionRequestSnapshot(
    val parentReferenceId: String,
    val parentKind: LocationKind,
    val parentProvenance: ContextProvenance,
    val directoryName: String,
    val conflictPolicy: ConflictPolicy
)

data class DirectoryExecution(
    val executionId: ExecutionId,
    val status: DirectoryExecutionStatus = DirectoryExecutionStatus.PREPARED,
    val createdLocation: CreatedLocationRef? = null,
    val error: ActionError? = null,
    val request: DirectoryExecutionRequestSnapshot? = null,
    val revision: Long = 0
)

sealed interface DirectoryExecutionEvent {
    val executionId: ExecutionId
    data class DispatchAccepted(override val executionId: ExecutionId) : DirectoryExecutionEvent
    data class DispatchRejected(override val executionId: ExecutionId, val reason: String? = null, val error: ActionError? = null) : DirectoryExecutionEvent
    data class CompletionVerified(override val executionId: ExecutionId, val location: CreatedLocationRef) : DirectoryExecutionEvent
    data class CompletionFailed(override val executionId: ExecutionId, val error: ActionError) : DirectoryExecutionEvent
    data class OutcomeUncertain(override val executionId: ExecutionId, val reason: String? = null) : DirectoryExecutionEvent
}

/** Pure reducer. UNKNOWN may be reconciled by later authoritative evidence. */
object DirectoryExecutionReducer {
    fun apply(current: DirectoryExecution, event: DirectoryExecutionEvent): DirectoryExecution {
        if (event.executionId != current.executionId) return current
        return when (event) {
            is DirectoryExecutionEvent.DispatchAccepted ->
                if (current.status == DirectoryExecutionStatus.PREPARED)
                    current.copy(status = DirectoryExecutionStatus.DISPATCHED) else current
            is DirectoryExecutionEvent.DispatchRejected ->
                if (current.status == DirectoryExecutionStatus.PREPARED)
                    current.copy(status = DirectoryExecutionStatus.FAILED, error = event.error ?: ActionError(
                        ActionErrorCategory.ADAPTER_REJECTED, ActionErrorSource.ADAPTER,
                        "The operation was rejected before it started.", event.reason
                    )) else current
            is DirectoryExecutionEvent.CompletionVerified ->
                if (current.status == DirectoryExecutionStatus.DISPATCHED || current.status == DirectoryExecutionStatus.UNKNOWN)
                    current.copy(status = DirectoryExecutionStatus.SUCCEEDED, createdLocation = event.location, error = null)
                else current
            is DirectoryExecutionEvent.CompletionFailed ->
                if (current.status == DirectoryExecutionStatus.DISPATCHED || current.status == DirectoryExecutionStatus.UNKNOWN)
                    current.copy(status = DirectoryExecutionStatus.FAILED, createdLocation = null, error = event.error)
                else current
            is DirectoryExecutionEvent.OutcomeUncertain ->
                if (current.status == DirectoryExecutionStatus.PREPARED || current.status == DirectoryExecutionStatus.DISPATCHED)
                    current.copy(status = DirectoryExecutionStatus.UNKNOWN, error = ActionError(
                        ActionErrorCategory.FILESYSTEM_FAILURE, ActionErrorSource.RUNTIME,
                        "The outcome could not be confirmed.", event.reason
                    )) else current
        }
    }
}
