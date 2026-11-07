package org.atlas.prototype.observability.journal

import androidx.room.Database
import androidx.room.RoomDatabase

/**
 * Isolated Observability Journal database. This database is deliberately not part of
 * AtlasExecutionDatabase and has no production builder or application wiring in Gate C2.
 */
@Database(
    entities = [ExecutionJournalEntity::class],
    version = 1,
    exportSchema = true
)
abstract class ExecutionJournalDatabase : RoomDatabase() {
    abstract fun executionJournalDao(): ExecutionJournalDao
}
