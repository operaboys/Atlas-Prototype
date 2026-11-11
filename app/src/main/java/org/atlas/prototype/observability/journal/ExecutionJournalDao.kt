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

    @Query("SELECT COUNT(*) FROM observability_journal_events")
    suspend fun countAll(): Int

    @Query("""
        SELECT COUNT(*) FROM observability_journal_events
        WHERE streamType = :streamType AND streamId = :streamId
    """)
    suspend fun countForStream(streamType: JournalStreamType, streamId: String): Int
}
