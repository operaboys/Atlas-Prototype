package org.atlas.prototype.infrastructure.persistence

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Schema-only migration for the Experiment 5 execution projection and Outbox.
 *
 * This migration is intentionally not registered in AtlasPrototypeApplication yet.
 * Registration in the application bootstrap and execution against the installed
 * database remain behind a separate explicit safety approval.
 */
object AtlasExecutionMigrations {
    val MIGRATION_1_2: Migration = object : Migration(1, 2) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `experiment5_executions` (
                    `executionId` TEXT NOT NULL,
                    `state` TEXT NOT NULL,
                    `dispatchState` TEXT NOT NULL,
                    `createdAtEpochMs` INTEGER NOT NULL,
                    `updatedAtEpochMs` INTEGER NOT NULL,
                    `revision` INTEGER NOT NULL,
                    `exitCode` INTEGER,
                    `diagnosticCode` TEXT,
                    PRIMARY KEY(`executionId`)
                )
                """.trimIndent()
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_experiment5_executions_state_updatedAtEpochMs` " +
                    "ON `experiment5_executions` (`state`, `updatedAtEpochMs`)"
            )
            database.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `execution_outbox` (
                    `eventId` TEXT NOT NULL,
                    `executionId` TEXT NOT NULL,
                    `sequence` INTEGER NOT NULL,
                    `occurredAtEpochMs` INTEGER NOT NULL,
                    `createdAtEpochMs` INTEGER NOT NULL,
                    `encodedEvent` TEXT NOT NULL,
                    `deliveryState` TEXT NOT NULL,
                    `attemptCount` INTEGER NOT NULL,
                    `nextAttemptAtEpochMs` INTEGER NOT NULL,
                    `lastFailureCode` TEXT,
                    `blockedAtEpochMs` INTEGER,
                    PRIMARY KEY(`eventId`)
                )
                """.trimIndent()
            )
            database.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_execution_outbox_executionId_sequence` " +
                    "ON `execution_outbox` (`executionId`, `sequence`)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_execution_outbox_deliveryState_nextAttemptAtEpochMs` " +
                    "ON `execution_outbox` (`deliveryState`, `nextAttemptAtEpochMs`)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_execution_outbox_executionId_deliveryState_sequence` " +
                    "ON `execution_outbox` (`executionId`, `deliveryState`, `sequence`)"
            )
        }
    }
}
