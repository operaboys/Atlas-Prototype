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
}
