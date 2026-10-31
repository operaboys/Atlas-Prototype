package org.atlas.prototype.domain.files

/**
 * A transport-neutral submission boundary. Implementations may complete later and must
 * correlate every result with the original execution ID. The event sink supports in-process
 * completion; adapters with durable OS callbacks may apply events through the shared execution
 * repository/reducer so callback handling survives process recreation. They must never block
 * waiting for filesystem completion.
 */
sealed interface DirectoryDispatchReceipt {
    data object Accepted : DirectoryDispatchReceipt
    data class Rejected(val reason: String? = null, val error: ActionError? = null) : DirectoryDispatchReceipt
}

fun interface DirectoryExecutionEventSink {
    fun emit(event: DirectoryExecutionEvent)
}

fun interface AsyncDirectoryCreationPort {
    fun dispatch(
        request: DirectoryCreationRequest,
        eventSink: DirectoryExecutionEventSink
    ): DirectoryDispatchReceipt
}

/**
 * Persistence contract for execution tracking. A record must be stored before dispatch.
 * Implementations must make insertIfAbsent atomic for a given execution ID.
 *
 * Phase telemetry is deliberately categorical. Implementations must reject unknown values and
 * must never persist command text, paths, callback extras, stdout/stderr, or exception messages.
 */
interface DirectoryExecutionRepository {
    fun insertIfAbsent(execution: DirectoryExecution): Boolean
    fun get(executionId: ExecutionId): DirectoryExecution?
    fun update(execution: DirectoryExecution): Boolean
    fun getUnfinished(): List<DirectoryExecution>
    fun recordPhaseEvent(executionId: ExecutionId, phase: ExecutionJournalPhase, outcome: ExecutionJournalOutcome) {}
    fun getJournal(executionId: ExecutionId): List<ExecutionJournalEntry> = emptyList()
}
