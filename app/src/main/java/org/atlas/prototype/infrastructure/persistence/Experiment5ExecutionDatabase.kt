package org.atlas.prototype.infrastructure.persistence

import androidx.room.Database
import androidx.room.RoomDatabase

/**
 * Isolated persistence boundary for Experiment 5 execution projection and Outbox.
 *
 * AtlasPrototypeApplication owns a dedicated instance using DATABASE_NAME. This file
 * remains separate from G2's existing atlas-executions.db and is never an alias for it.
 * Tests supply disposable in-memory or temporary file-backed instances.
 */
@Database(
    entities = [
        Experiment5ExecutionEntity::class,
        ExecutionOutboxEntity::class
    ],
    version = 1,
    exportSchema = true
)
abstract class Experiment5ExecutionDatabase : RoomDatabase() {
    abstract fun experiment5ExecutionDao(): Experiment5ExecutionDao
    abstract fun executionOutboxDao(): ExecutionOutboxDao

    companion object {
        const val DATABASE_NAME = "atlas-experiment5-executions.db"
    }
}
