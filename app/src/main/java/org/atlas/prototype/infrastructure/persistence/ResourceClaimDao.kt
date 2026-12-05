package org.atlas.prototype.infrastructure.persistence

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface ResourceClaimDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertExecutionProjection(projection: Experiment5ExecutionProjectionEntity)

    @Query("SELECT * FROM experiment5_execution_projections ORDER BY executionId ASC")
    suspend fun getExecutionProjections(): List<Experiment5ExecutionProjectionEntity>

    @Query("SELECT * FROM experiment5_execution_projections WHERE executionId = :executionId LIMIT 1")
    suspend fun getExecutionProjection(executionId: String): Experiment5ExecutionProjectionEntity?

    @Query(
        """
        UPDATE experiment5_execution_projections
        SET state = :state, updatedAtEpochMs = :updatedAtEpochMs
        WHERE executionId = :executionId
        """
    )
    suspend fun updateExecutionProjectionState(
        executionId: String,
        state: String,
        updatedAtEpochMs: Long
    ): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertOwner(owner: ResourceClaimOwnerEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertClaims(claims: List<ResourceClaimEntity>)

    @Query("SELECT * FROM experiment5_resource_claim_owners ORDER BY executionId ASC")
    suspend fun getOwners(): List<ResourceClaimOwnerEntity>

    @Query("SELECT * FROM experiment5_resource_claim_owners WHERE executionId = :executionId LIMIT 1")
    suspend fun getOwner(executionId: String): ResourceClaimOwnerEntity?

    @Query(
        """
        SELECT * FROM experiment5_resource_claims
        WHERE executionId = :executionId
        ORDER BY claimIndex ASC
        """
    )
    suspend fun getClaims(executionId: String): List<ResourceClaimEntity>

    @Query(
        """
        UPDATE experiment5_resource_claim_owners
        SET state = :state, claimCount = :claimCount
        WHERE executionId = :executionId
        """
    )
    suspend fun updateState(
        executionId: String,
        state: String,
        claimCount: Int
    ): Int

    @Query("DELETE FROM experiment5_resource_claims WHERE executionId = :executionId")
    suspend fun deleteClaims(executionId: String): Int
}
