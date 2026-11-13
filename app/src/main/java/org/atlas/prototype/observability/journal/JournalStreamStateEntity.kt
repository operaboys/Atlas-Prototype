package org.atlas.prototype.observability.journal

import androidx.room.Entity

/**
 * Compact sequence checkpoint for a stream. It survives event-row pruning while the stream
 * remains active, so a bounded journal does not reuse sequence numbers after its oldest row
 * has been evicted.
 */
@Entity(
    tableName = "observability_journal_stream_state",
    primaryKeys = ["streamType", "streamId"]
)
data class JournalStreamStateEntity(
    val streamType: JournalStreamType,
    val streamId: String,
    val lastSequence: Long,
    val lastAppendedAtEpochMs: Long
)
