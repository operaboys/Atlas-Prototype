package org.atlas.prototype.infrastructure.persistence

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update

@Dao
interface DirectoryExecutionDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertIfAbsent(entity: DirectoryExecutionEntity): Long

    @Query("SELECT * FROM directory_executions WHERE executionId = :id LIMIT 1")
    fun get(id: String): DirectoryExecutionEntity?

    @Query("""
        SELECT * FROM directory_executions
        WHERE status IN ('PREPARED', 'DISPATCHED', 'UNKNOWN')
        ORDER BY rowid ASC
    """)
    fun getUnfinished(): List<DirectoryExecutionEntity>

    @Update
    fun update(entity: DirectoryExecutionEntity): Int

    @Query("SELECT COALESCE(MAX(sequence), 0) + 1 FROM execution_events WHERE executionId = :executionId")
    fun nextEventSequence(executionId: String): Long

    @Insert
    fun appendEvent(event: ExecutionEventEntity)

    @Query("SELECT * FROM execution_events WHERE executionId = :executionId ORDER BY sequence ASC")
    fun getEvents(executionId: String): List<ExecutionEventEntity>

    /**
     * Removes journal rows only for terminal executions whose latest event is older
     * than the cutoff. PREPARED, DISPATCHED and UNKNOWN executions are never selected.
     */
    @Query("""
        DELETE FROM execution_events
        WHERE executionId IN (
            SELECT e.executionId
            FROM directory_executions e
            INNER JOIN execution_events j ON j.executionId = e.executionId
            WHERE e.status IN ('SUCCEEDED', 'FAILED')
            GROUP BY e.executionId
            HAVING MAX(j.occurredAtEpochMillis) < :cutoffEpochMillis
        )
    """)
    fun deleteExpiredTerminalEvents(cutoffEpochMillis: Long): Int

    @Query("""
        DELETE FROM directory_executions
        WHERE status IN ('SUCCEEDED', 'FAILED')
          AND executionId NOT IN (SELECT DISTINCT executionId FROM execution_events)
    """)
    fun deleteTerminalExecutionsWithoutEvents(): Int

    @Query("""
        DELETE FROM directory_executions
        WHERE status IN ('SUCCEEDED', 'FAILED')
          AND executionId IN (
              SELECT e.executionId
              FROM directory_executions e
              INNER JOIN execution_events j ON j.executionId = e.executionId
              GROUP BY e.executionId
              HAVING MAX(j.occurredAtEpochMillis) < :cutoffEpochMillis
          )
    """)
    fun deleteExpiredTerminalExecutions(cutoffEpochMillis: Long): Int
}
