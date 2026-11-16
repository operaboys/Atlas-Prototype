package org.atlas.prototype.observability.journal

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface ExecutionJournalDao {
    @Query("SELECT * FROM observability_journal_events WHERE eventId = :eventId LIMIT 1")
    suspend fun findByEventId(eventId: String): ExecutionJournalEntity?

    @Query("""
        SELECT MAX(sequence) FROM observability_journal_events
        WHERE streamType = :streamType AND streamId = :streamId
    """)
    suspend fun maxSequence(streamType: JournalStreamType, streamId: String): Long?

    @Query("""
        SELECT * FROM observability_journal_stream_state
        WHERE streamType = :streamType AND streamId = :streamId LIMIT 1
    """)
    suspend fun findStreamState(
        streamType: JournalStreamType,
        streamId: String
    ): JournalStreamStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertStreamState(state: JournalStreamStateEntity)

    @Query("""
        SELECT * FROM observability_journal_outbox_receipts
        WHERE eventId = :eventId LIMIT 1
    """)
    suspend fun findOutboxReceiptByEventId(eventId: String): ExecutionJournalOutboxReceiptEntity?

    @Query("""
        SELECT * FROM observability_journal_outbox_receipts
        WHERE executionId = :executionId AND outboxSequence = :outboxSequence LIMIT 1
    """)
    suspend fun findOutboxReceiptByExecutionAndSequence(
        executionId: String,
        outboxSequence: Long
    ): ExecutionJournalOutboxReceiptEntity?

    @Query("SELECT * FROM observability_journal_outbox_receipts")
    suspend fun getAllOutboxReceipts(): List<ExecutionJournalOutboxReceiptEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertOutboxReceipt(receipt: ExecutionJournalOutboxReceiptEntity)

    @Query("DELETE FROM observability_journal_outbox_receipts WHERE eventId = :eventId")
    suspend fun deleteOutboxReceipt(eventId: String): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: ExecutionJournalEntity)

    @Query("""
        SELECT * FROM observability_journal_events
        WHERE streamType = :streamType AND streamId = :streamId
        ORDER BY sequence ASC
        LIMIT :limit
    """)
    suspend fun getForStream(
        streamType: JournalStreamType,
        streamId: String,
        limit: Int
    ): List<ExecutionJournalEntity>

    @Query("""
        SELECT * FROM observability_journal_events
        ORDER BY storedAtEpochMs DESC, eventId DESC
        LIMIT :limit
    """)
    suspend fun getRecent(limit: Int): List<ExecutionJournalEntity>

    @Query("SELECT COUNT(*) FROM observability_journal_events")
    suspend fun countAll(): Int

    @Query("""
        DELETE FROM observability_journal_events
        WHERE storedAtEpochMs < :cutoffEpochMs
    """)
    suspend fun deleteExpiredEvents(cutoffEpochMs: Long): Int

    @Query("""
        DELETE FROM observability_journal_events
        WHERE eventId IN (
            SELECT eventId FROM observability_journal_events
            ORDER BY storedAtEpochMs ASC, eventId ASC
            LIMIT :limit
        )
    """)
    suspend fun deleteOldestEvents(limit: Int): Int

    @Query("""
        DELETE FROM observability_journal_stream_state
        WHERE lastAppendedAtEpochMs < :cutoffEpochMs
          AND NOT EXISTS (
              SELECT 1 FROM observability_journal_events AS events
              WHERE events.streamType = observability_journal_stream_state.streamType
                AND events.streamId = observability_journal_stream_state.streamId
          )
          AND NOT EXISTS (
              SELECT 1 FROM observability_journal_outbox_receipts AS receipts
              WHERE receipts.executionId = observability_journal_stream_state.streamId
                AND observability_journal_stream_state.streamType = 'EXECUTION'
          )
    """)
    suspend fun deleteInactiveStreamStates(cutoffEpochMs: Long): Int

    @Query("""
        SELECT COUNT(*) FROM observability_journal_events
        WHERE streamType = :streamType AND streamId = :streamId
    """)
    suspend fun countForStream(streamType: JournalStreamType, streamId: String): Int
}
