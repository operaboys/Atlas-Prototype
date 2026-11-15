package org.atlas.prototype.infrastructure.persistence

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Durable, privacy-safe projection for the real Experiment 5 Termux execution path.
 *
 * This is deliberately separate from the G2 directory_executions table. It stores
 * state metadata only: never command text, paths, stdout/stderr, URIs, or raw errors.
 */
@Entity(
    tableName = "experiment5_executions",
    indices = [Index(value = ["state", "updatedAtEpochMs"])]
)
data class Experiment5ExecutionEntity(
    @PrimaryKey val executionId: String,
    val state: String,
    val dispatchState: String,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val revision: Long,
    val exitCode: Int? = null,
    val diagnosticCode: String? = null
)

enum class Experiment5ExecutionState {
    PREPARING,
    DISPATCH_INTENT,
    DISPATCHED,
    UNKNOWN,
    SUCCEEDED,
    FAILED,
    REJECTED
}

enum class Experiment5DispatchState {
    NOT_STARTED,
    DISPATCHING,
    DISPATCHED,
    ACKNOWLEDGED,
    REJECTED,
    TIMED_OUT
}
