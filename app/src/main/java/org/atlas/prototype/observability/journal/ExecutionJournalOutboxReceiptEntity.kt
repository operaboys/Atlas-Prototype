package org.atlas.prototype.observability.journal

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Durable proof that one immutable Experiment 5 Outbox event was accepted by the Journal.
 * Receipts outlive ordinary event-row retention until the corresponding Outbox row is gone.
 */
@Entity(
    tableName = "observability_journal_outbox_receipts",
    indices = [
        Index(value = ["executionId", "outboxSequence"], unique = true),
        Index(value = ["storedAtEpochMs"])
    ]
)
data class ExecutionJournalOutboxReceiptEntity(
    @PrimaryKey val eventId: String,
    val executionId: String,
    val outboxSequence: Long,
    val payloadSha256: String,
    val journalSequence: Long,
    val storedAtEpochMs: Long
)
