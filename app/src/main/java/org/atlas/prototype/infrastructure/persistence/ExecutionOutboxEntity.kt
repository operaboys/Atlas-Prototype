package org.atlas.prototype.infrastructure.persistence

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Durable hand-off record for immutable, already-sanitized ATLAS_EVENT_V1 records.
 *
 * Rows are acknowledged by deletion only after the separate Journal confirms
 * Appended or Duplicate. BLOCKED rows remain in place and hold later events in
 * the same execution stream; ordinary retention must never prune pending rows.
 */
@Entity(
    tableName = "execution_outbox",
    indices = [
        Index(value = ["executionId", "sequence"], unique = true),
        Index(value = ["deliveryState", "nextAttemptAtEpochMs"]),
        Index(value = ["executionId", "deliveryState", "sequence"])
    ]
)
data class ExecutionOutboxEntity(
    @PrimaryKey val eventId: String,
    val executionId: String,
    val sequence: Long,
    val occurredAtEpochMs: Long,
    val createdAtEpochMs: Long,
    val encodedEvent: String,
    val deliveryState: String = ExecutionOutboxDeliveryState.PENDING.name,
    val attemptCount: Int = 0,
    val nextAttemptAtEpochMs: Long = 0L,
    val lastFailureCode: String? = null,
    val blockedAtEpochMs: Long? = null
)

enum class ExecutionOutboxDeliveryState {
    PENDING,
    BLOCKED
}
