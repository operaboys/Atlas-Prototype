package org.atlas.prototype.infrastructure.persistence

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** Append-only, privacy-bounded execution history. No free-form payloads are persisted. */
@Entity(tableName = "execution_events", indices = [Index(value = ["executionId", "sequence"], unique = true)])
data class ExecutionEventEntity(
    @PrimaryKey val eventId: String,
    val executionId: String,
    val sequence: Long,
    val occurredAtEpochMillis: Long,
    val eventType: String,
    val source: String,
    val severity: String,
    val schemaVersion: Int,
    val phase: String?,
    val outcome: String?,
    val errorCategory: String?
)
