package org.atlas.prototype.observability.journal

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "observability_journal_events",
    indices = [
        Index(value = ["streamType", "streamId", "sequence"], unique = true),
        Index(value = ["actionId"]),
        Index(value = ["storedAtEpochMs"])
    ]
)
data class ExecutionJournalEntity(
    @PrimaryKey val eventId: String,
    val streamType: JournalStreamType,
    val streamId: String,
    val sequence: Long,
    val actionId: String?,
    val occurredAtEpochMs: Long,
    @ColumnInfo(defaultValue = "0") val storedAtEpochMs: Long,
    val encodedEvent: String
)
