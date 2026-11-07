package org.atlas.prototype.observability.journal

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface ExecutionJournalDao {
    @Query("SELECT * FROM observability_execution_events WHERE eventId = :eventId LIMIT 1")
    suspend fun findByEventId(eventId: String): ExecutionJournalEntity?

    @Query("SELECT MAX(sequence) FROM observability_execution_events WHERE executionId = :executionId")
    suspend fun maxSequence(executionId: String): Long?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: ExecutionJournalEntity)

    @Query("""
        SELECT * FROM observability_execution_events
        WHERE executionId = :executionId
        ORDER BY sequence ASC
        LIMIT :limit
    """)
    suspend fun getForExecution(executionId: String, limit: Int): List<ExecutionJournalEntity>

    @Query("SELECT COUNT(*) FROM observability_execution_events")
    suspend fun countAll(): Int

    @Query("SELECT COUNT(*) FROM observability_execution_events WHERE executionId = :executionId")
    suspend fun countForExecution(executionId: String): Int
}
