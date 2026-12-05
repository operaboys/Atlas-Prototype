package org.atlas.prototype.infrastructure.persistence

import androidx.room.Database
import androidx.room.RoomDatabase

/**
 * Isolated resource-claim store for the Experiment 5 concurrency prototype.
 *
 * This database is deliberately not opened or wired by AtlasPrototypeApplication.
 * Tests own its lifecycle and use a disposable file-backed database to verify restart
 * durability. It is separate from atlas-executions.db and the Observability Journal.
 */
@Database(
    entities = [
        Experiment5ExecutionProjectionEntity::class,
        ResourceClaimOwnerEntity::class,
        ResourceClaimEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class Experiment5ResourceClaimDatabase : RoomDatabase() {
    abstract fun resourceClaimDao(): ResourceClaimDao
}
