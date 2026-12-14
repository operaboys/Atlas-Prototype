package org.atlas.prototype.infrastructure.persistence

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Isolated persistence boundary for the G2 CreateDirectory vertical slice.
 *
 * This database is intentionally separate from [AtlasExecutionDatabase].
 * It is opened only by the G2 runtime composition root after Application startup.
 */
@Database(
    entities = [DirectoryExecutionEntity::class, G2DirectoryExecutionPhaseEntity::class],
    version = 2,
    exportSchema = true
)
abstract class AtlasG2ExecutionDatabase : RoomDatabase() {
    abstract fun directoryExecutionDao(): DirectoryExecutionDao
    abstract fun g2DirectoryExecutionPhaseDao(): G2DirectoryExecutionPhaseDao

    companion object {
        const val DATABASE_NAME = "atlas-g2-executions.db"

        /**
         * Adds only the G2 phase-intent table. The existing execution table is untouched.
         * AtlasExecutionDatabase has its own entity declaration and is not migrated here.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS g2_directory_execution_phases (
                        executionId TEXT NOT NULL,
                        phase TEXT NOT NULL,
                        sequence INTEGER NOT NULL,
                        resultDirectoryId TEXT NOT NULL,
                        expectedAction TEXT NOT NULL,
                        intentRecordedAtEpochMillis INTEGER NOT NULL,
                        callbackAcceptedAtEpochMillis INTEGER,
                        phaseResolvedAtEpochMillis INTEGER,
                        PRIMARY KEY(executionId, phase)
                    )
                    """.trimIndent()
                )
                database.execSQL(
                    """
                    CREATE UNIQUE INDEX IF NOT EXISTS
                    index_g2_directory_execution_phases_executionId_sequence
                    ON g2_directory_execution_phases (executionId, sequence)
                    """.trimIndent()
                )
                database.execSQL(
                    """
                    CREATE UNIQUE INDEX IF NOT EXISTS
                    index_g2_directory_execution_phases_executionId_resultDirectoryId
                    ON g2_directory_execution_phases (executionId, resultDirectoryId)
                    """.trimIndent()
                )
            }
        }
    }
}
