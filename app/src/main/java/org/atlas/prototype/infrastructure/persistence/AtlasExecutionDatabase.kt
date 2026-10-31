package org.atlas.prototype.infrastructure.persistence

import androidx.room.Database
import androidx.room.RoomDatabase

@Database(
    entities = [DirectoryExecutionEntity::class],
    version = 1,
    exportSchema = true
)
abstract class AtlasExecutionDatabase : RoomDatabase() {
    abstract fun directoryExecutionDao(): DirectoryExecutionDao
}
