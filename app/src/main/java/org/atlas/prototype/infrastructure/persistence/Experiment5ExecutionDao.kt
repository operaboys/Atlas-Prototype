package org.atlas.prototype.infrastructure.persistence

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update

@Dao
interface Experiment5ExecutionDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insert(entity: Experiment5ExecutionEntity)

    @Query("SELECT * FROM experiment5_executions WHERE executionId = :executionId LIMIT 1")
    fun get(executionId: String): Experiment5ExecutionEntity?

    @Query("""
        SELECT * FROM experiment5_executions
        WHERE state IN ('PREPARING', 'DISPATCH_INTENT', 'DISPATCHED', 'UNKNOWN')
        ORDER BY updatedAtEpochMs ASC, executionId ASC
    """)
    fun getNonTerminal(): List<Experiment5ExecutionEntity>

    @Update
    fun update(entity: Experiment5ExecutionEntity): Int

    @Query("DELETE FROM experiment5_executions WHERE executionId = :executionId")
    fun delete(executionId: String): Int
}
