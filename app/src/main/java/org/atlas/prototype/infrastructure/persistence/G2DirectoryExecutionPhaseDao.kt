package org.atlas.prototype.infrastructure.persistence

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface G2DirectoryExecutionPhaseDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertIfAbsent(entity: G2DirectoryExecutionPhaseEntity): Long

    @Query("""
        SELECT * FROM g2_directory_execution_phases
        WHERE executionId = :executionId AND phase = :phase
        LIMIT 1
    """)
    fun get(executionId: String, phase: String): G2DirectoryExecutionPhaseEntity?

    @Query("""
        SELECT * FROM g2_directory_execution_phases
        WHERE executionId = :executionId
        ORDER BY sequence DESC
        LIMIT 1
    """)
    fun getExpected(executionId: String): G2DirectoryExecutionPhaseEntity?

    @Query("""
        SELECT * FROM g2_directory_execution_phases
        WHERE executionId = :executionId AND resultDirectoryId = :resultDirectoryId
        LIMIT 1
    """)
    fun getByResultDirectoryId(
        executionId: String,
        resultDirectoryId: String
    ): G2DirectoryExecutionPhaseEntity?

    @Query("""
        SELECT * FROM g2_directory_execution_phases
        WHERE executionId = :executionId
        ORDER BY sequence ASC
    """)
    fun getAllForExecution(executionId: String): List<G2DirectoryExecutionPhaseEntity>

    @Query("""
        UPDATE g2_directory_execution_phases
        SET callbackAcceptedAtEpochMillis = :acceptedAtEpochMillis
        WHERE executionId = :executionId
          AND phase = :phase
          AND resultDirectoryId = :resultDirectoryId
          AND expectedAction = :action
          AND callbackAcceptedAtEpochMillis IS NULL
          AND phaseResolvedAtEpochMillis IS NULL
    """)
    fun markCallbackAccepted(
        executionId: String,
        phase: String,
        resultDirectoryId: String,
        action: String,
        acceptedAtEpochMillis: Long
    ): Int

    @Query("""
        UPDATE g2_directory_execution_phases
        SET phaseResolvedAtEpochMillis = :resolvedAtEpochMillis
        WHERE executionId = :executionId
          AND phase = :phase
          AND resultDirectoryId = :resultDirectoryId
          AND callbackAcceptedAtEpochMillis IS NOT NULL
          AND phaseResolvedAtEpochMillis IS NULL
    """)
    fun markPhaseResolved(
        executionId: String,
        phase: String,
        resultDirectoryId: String,
        resolvedAtEpochMillis: Long
    ): Int

    @Query("""
        UPDATE g2_directory_execution_phases
        SET phaseResolvedAtEpochMillis = :resolvedAtEpochMillis
        WHERE executionId = :executionId
          AND phase = :phase
          AND resultDirectoryId = :resultDirectoryId
          AND phaseResolvedAtEpochMillis IS NULL
    """)
    fun markPhaseResolvedFromRecovery(
        executionId: String,
        phase: String,
        resultDirectoryId: String,
        resolvedAtEpochMillis: Long
    ): Int
}
