package org.atlas.prototype.infrastructure.persistence

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface ExecutionOutboxDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insert(entity: ExecutionOutboxEntity)

    @Query("SELECT * FROM execution_outbox WHERE eventId = :eventId LIMIT 1")
    fun get(eventId: String): ExecutionOutboxEntity?

    /**
     * Returns only stream-head rows that are due. An earlier BLOCKED row also
     * prevents later rows from becoming eligible, preserving per-stream order.
     */
    @Query("""
        SELECT candidate.* FROM execution_outbox AS candidate
        WHERE candidate.deliveryState = 'PENDING'
          AND candidate.nextAttemptAtEpochMs <= :nowEpochMs
          AND NOT EXISTS (
              SELECT 1 FROM execution_outbox AS earlier
              WHERE earlier.executionId = candidate.executionId
                AND earlier.sequence < candidate.sequence
          )
        ORDER BY candidate.createdAtEpochMs ASC, candidate.executionId ASC
        LIMIT :limit
    """)
    fun getNextDeliverable(nowEpochMs: Long, limit: Int): List<ExecutionOutboxEntity>

    @Query("""
        SELECT * FROM execution_outbox
        WHERE executionId = :executionId
        ORDER BY sequence ASC
    """)
    fun getForExecution(executionId: String): List<ExecutionOutboxEntity>

    @Query("SELECT eventId FROM execution_outbox")
    fun getAllEventIds(): List<String>

    @Query("SELECT COUNT(*) FROM execution_outbox")
    fun countAll(): Int

    @Query("SELECT COALESCE(SUM(LENGTH(CAST(encodedEvent AS BLOB))), 0) FROM execution_outbox")
    fun totalEncodedBytes(): Long

    @Query("""
        UPDATE execution_outbox
        SET attemptCount = attemptCount + 1,
            nextAttemptAtEpochMs = :nextAttemptAtEpochMs,
            lastFailureCode = :failureCode
        WHERE eventId = :eventId AND deliveryState = 'PENDING'
    """)
    fun scheduleRetry(
        eventId: String,
        nextAttemptAtEpochMs: Long,
        failureCode: String
    ): Int

    @Query("""
        UPDATE execution_outbox
        SET deliveryState = 'BLOCKED',
            lastFailureCode = :failureCode,
            blockedAtEpochMs = :blockedAtEpochMs
        WHERE eventId = :eventId AND deliveryState = 'PENDING'
    """)
    fun markBlocked(
        eventId: String,
        failureCode: String,
        blockedAtEpochMs: Long
    ): Int

    /** Call only after Journal returns Appended or an idempotent Duplicate. */
    @Query("DELETE FROM execution_outbox WHERE eventId = :eventId")
    fun acknowledge(eventId: String): Int
}
