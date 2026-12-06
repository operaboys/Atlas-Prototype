package org.atlas.prototype.infrastructure.persistence

import androidx.room.Database
import androidx.room.RoomDatabase

/**
 * Isolated persistence boundary for the G2 CreateDirectory vertical slice.
 *
 * This database is intentionally separate from [AtlasExecutionDatabase].
 * It is not opened by the application in this stage.
 */
@Database(
    entities = [DirectoryExecutionEntity::class],
    version = 1,
    exportSchema = true
)
abstract class AtlasG2ExecutionDatabase : RoomDatabase() {
    abstract fun directoryExecutionDao(): DirectoryExecutionDao

    companion object {
        const val DATABASE_NAME = "atlas-g2-executions.db"
    }
}
