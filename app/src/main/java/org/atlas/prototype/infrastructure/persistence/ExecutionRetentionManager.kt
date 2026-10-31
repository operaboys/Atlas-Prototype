package org.atlas.prototype.infrastructure.persistence

/**
 * Explicit, caller-driven retention. This class does not schedule cleanup and does not
 * choose an age. The caller supplies a cutoff after obtaining the product retention policy.
 *
 * Only terminal SUCCEEDED/FAILED executions with a journal whose newest event is older
 * than the cutoff are eligible. Non-terminal records are preserved regardless of age.
 */
class ExecutionRetentionManager(
    private val database: AtlasExecutionDatabase
) {
    data class Result(
        val executionsDeleted: Int,
        val orphanedEventsDeleted: Int
    )

    fun pruneBefore(cutoffEpochMillis: Long): Result {
        require(cutoffEpochMillis in 1L..System.currentTimeMillis()) {
            "Retention cutoff must be a positive timestamp no later than now."
        }
        val dao = database.directoryExecutionDao()
        return database.runInTransaction<Result> {
            val executions = dao.deleteExpiredTerminalExecutions(cutoffEpochMillis)
            val events = dao.deleteOrphanedEvents()
            Result(executions, events)
        }
    }
}
