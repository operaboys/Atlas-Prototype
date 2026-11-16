package org.atlas.prototype.observability.journal

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters

/**
 * Isolated Observability Journal database. This database is deliberately not part of
 * AtlasExecutionDatabase and has no production builder or application wiring.
 */
@Database(
    entities = [
        ExecutionJournalEntity::class,
        JournalStreamStateEntity::class,
        ExecutionJournalOutboxReceiptEntity::class
    ],
    version = 4,
    exportSchema = true
)
@TypeConverters(JournalConverters::class)
abstract class ExecutionJournalDatabase : RoomDatabase() {
    abstract fun executionJournalDao(): ExecutionJournalDao
}
