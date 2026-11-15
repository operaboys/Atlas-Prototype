package org.atlas.prototype.infrastructure.persistence

import androidx.room.Database
import androidx.room.RoomDatabase

/**
 * Existing G2 execution store. Keep its v1 schema and filename unchanged.
 * Experiment 5 projection and Outbox belong to Experiment5ExecutionDatabase.
 */
@Database(
    entities = [DirectoryExecutionEntity::class],
    version = 1,
    exportSchema = true
)
abstract class AtlasExecutionDatabase : RoomDatabase() {
    abstract fun directoryExecutionDao(): DirectoryExecutionDao
}
