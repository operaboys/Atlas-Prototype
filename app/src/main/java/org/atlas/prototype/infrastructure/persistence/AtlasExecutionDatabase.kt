package org.atlas.prototype.infrastructure.persistence

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [DirectoryExecutionEntity::class, ExecutionEventEntity::class],
    version = 2,
    exportSchema = true
)
abstract class AtlasExecutionDatabase : RoomDatabase() {
    abstract fun directoryExecutionDao(): DirectoryExecutionDao

    companion object {
        /** Adds the journal while preserving all existing execution rows. */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS execution_events (
                        eventId TEXT NOT NULL,
                        executionId TEXT NOT NULL,
                        sequence INTEGER NOT NULL,
                        occurredAtEpochMillis INTEGER NOT NULL,
                        eventType TEXT NOT NULL,
                        source TEXT NOT NULL,
                        severity TEXT NOT NULL,
                        schemaVersion INTEGER NOT NULL,
                        phase TEXT,
                        outcome TEXT,
                        errorCategory TEXT,
                        PRIMARY KEY(eventId)
                    )
                """.trimIndent())
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_execution_events_executionId_sequence " +
                        "ON execution_events (executionId, sequence)"
                )
            }
        }
    }
}
