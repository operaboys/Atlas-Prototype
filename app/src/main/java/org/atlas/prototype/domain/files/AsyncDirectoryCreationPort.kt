package org.atlas.prototype.domain.files

/**
 * A transport-neutral submission boundary. Implementations may complete later and must
 * report every event with the original execution ID. They must never block waiting for
 * filesystem completion.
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
 */
interface DirectoryExecutionRepository {
    fun insertIfAbsent(execution: DirectoryExecution): Boolean
    fun get(executionId: ExecutionId): DirectoryExecution?
    fun update(execution: DirectoryExecution): Boolean
    fun getUnfinished(): List<DirectoryExecution>
}
