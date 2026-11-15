package org.atlas.prototype.infrastructure.persistence

import androidx.room.Database
import androidx.room.RoomDatabase

/**
 * Isolated persistence boundary for Experiment 5 execution projection and Outbox.
 *
 * This database intentionally has no Application/bootstrap builder yet. Its production
 * filename is reserved here so any future wiring uses a distinct file from G2's
 * existing atlas-executions.db. Creating or opening it from Application remains a
 * separate explicitly approved step.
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
