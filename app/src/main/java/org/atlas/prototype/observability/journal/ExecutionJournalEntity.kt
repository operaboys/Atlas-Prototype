package org.atlas.prototype.observability.journal

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "observability_execution_events",
    indices = [
        Index(value = ["executionId", "sequence"], unique = true),
        Index(value = ["executionId", "occurredAtEpochMs"])
    ]
)
data class ExecutionJournalEntity(
    @PrimaryKey val eventId: String,
    val executionId: String,
    val sequence: Long,
    val occurredAtEpochMs: Long,
    val encodedEvent: String
)
