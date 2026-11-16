package org.atlas.prototype.observability.journal

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters

/**
 * Isolated Observability Journal database. PrototypeObservabilityRuntime owns its
 * dedicated named instance; it remains separate from the Experiment 5 execution database.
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
