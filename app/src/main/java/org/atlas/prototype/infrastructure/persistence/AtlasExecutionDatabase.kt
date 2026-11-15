package org.atlas.prototype.infrastructure.persistence

import androidx.room.Database
import androidx.room.RoomDatabase

@Database(
    entities = [
        DirectoryExecutionEntity::class,
        Experiment5ExecutionEntity::class,
        ExecutionOutboxEntity::class
    ],
    version = 2,
    exportSchema = true
)
abstract class AtlasExecutionDatabase : RoomDatabase() {
    abstract fun directoryExecutionDao(): DirectoryExecutionDao
    abstract fun experiment5ExecutionDao(): Experiment5ExecutionDao
    abstract fun executionOutboxDao(): ExecutionOutboxDao
}
