package org.atlas.prototype.infrastructure.persistence

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Durable lifecycle projection paired transactionally with resource ownership.
 *
 * This table belongs only to the isolated Experiment 5 concurrency database. It is not
 * connected to AtlasPrototypeApplication or any existing application database.
 */
@Entity(tableName = "experiment5_execution_projections")
data class Experiment5ExecutionProjectionEntity(
    @PrimaryKey val executionId: String,
    val state: String,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long
)
