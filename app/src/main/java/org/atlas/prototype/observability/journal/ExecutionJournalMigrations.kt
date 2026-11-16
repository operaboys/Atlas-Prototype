package org.atlas.prototype.observability.journal

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

object ExecutionJournalMigrations {
    val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL(
                """
                CREATE TABLE observability_journal_events (
                    eventId TEXT NOT NULL,
                    streamType TEXT NOT NULL,
                    streamId TEXT NOT NULL,
                    sequence INTEGER NOT NULL,
                    actionId TEXT,
                    occurredAtEpochMs INTEGER NOT NULL,
                    encodedEvent TEXT NOT NULL,
                    PRIMARY KEY(eventId)
                )
                """.trimIndent()
            )
            database.execSQL(
                """
                INSERT INTO observability_journal_events (
                    eventId, streamType, streamId, sequence, actionId,
                    occurredAtEpochMs, encodedEvent
                )
                SELECT eventId, 'EXECUTION', executionId, sequence, NULL,
                       occurredAtEpochMs, encodedEvent
                FROM observability_execution_events
                """.trimIndent()
            )
            database.execSQL(
                """
                CREATE UNIQUE INDEX index_observability_journal_events_streamType_streamId_sequence
                ON observability_journal_events (streamType, streamId, sequence)
                """.trimIndent()
            )
            database.execSQL(
                """
                CREATE INDEX index_observability_journal_events_actionId
                ON observability_journal_events (actionId)
                """.trimIndent()
            )
            database.execSQL("DROP TABLE observability_execution_events")
        }
    }

    /**
     * Adds append-time metadata and a compact per-stream sequence checkpoint.
     * Existing event rows and their sequence values are retained unchanged.
     * Retention is enforced on subsequent repository writes, not destructively in migration.
     */
    val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL(
                """
                ALTER TABLE observability_journal_events
                ADD COLUMN storedAtEpochMs INTEGER NOT NULL DEFAULT 0
                """.trimIndent()
            )
            // Legacy rows have no trustworthy append timestamp. Give every row and
            // stream checkpoint one shared, full retention window starting at migration.
            val migratedAtEpochMs = System.currentTimeMillis().coerceAtLeast(0L)
            database.execSQL(
                """
                UPDATE observability_journal_events
                SET storedAtEpochMs = ?
                """.trimIndent(),
                arrayOf(migratedAtEpochMs)
            )
            database.execSQL(
                """
                CREATE INDEX index_observability_journal_events_storedAtEpochMs
                ON observability_journal_events (storedAtEpochMs)
                """.trimIndent()
            )
            database.execSQL(
                """
                CREATE TABLE observability_journal_stream_state (
                    streamType TEXT NOT NULL,
                    streamId TEXT NOT NULL,
                    lastSequence INTEGER NOT NULL,
                    lastAppendedAtEpochMs INTEGER NOT NULL,
                    PRIMARY KEY(streamType, streamId)
                )
                """.trimIndent()
            )
            database.execSQL(
                """
                INSERT INTO observability_journal_stream_state (
                    streamType, streamId, lastSequence, lastAppendedAtEpochMs
                )
                SELECT latest.streamType, latest.streamId, latest.sequence, ?
                FROM observability_journal_events AS latest
                WHERE latest.sequence = (
                    SELECT MAX(candidate.sequence)
                    FROM observability_journal_events AS candidate
                    WHERE candidate.streamType = latest.streamType
                      AND candidate.streamId = latest.streamId
                )
                """.trimIndent(),
                arrayOf(migratedAtEpochMs)
            )
        }
    }

    /**
     * Adds durable delivery receipts for Experiment 5 Outbox events. Existing Journal
     * rows and stream checkpoints are intentionally left untouched.
     */
    val MIGRATION_3_4 = object : Migration(3, 4) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL(
                """
                CREATE TABLE observability_journal_outbox_receipts (
                    eventId TEXT NOT NULL,
                    executionId TEXT NOT NULL,
                    outboxSequence INTEGER NOT NULL,
                    payloadSha256 TEXT NOT NULL,
                    journalSequence INTEGER NOT NULL,
                    storedAtEpochMs INTEGER NOT NULL,
                    PRIMARY KEY(eventId)
                )
                """.trimIndent()
            )
            database.execSQL(
                """
                CREATE UNIQUE INDEX index_observability_journal_outbox_receipts_executionId_outboxSequence
                ON observability_journal_outbox_receipts (executionId, outboxSequence)
                """.trimIndent()
            )
            database.execSQL(
                """
                CREATE INDEX index_observability_journal_outbox_receipts_storedAtEpochMs
                ON observability_journal_outbox_receipts (storedAtEpochMs)
                """.trimIndent()
            )
        }
    }
}
