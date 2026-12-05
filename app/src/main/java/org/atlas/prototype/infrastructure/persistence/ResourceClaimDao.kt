package org.atlas.prototype.infrastructure.persistence

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface ResourceClaimDao {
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
        SET state = :state
        WHERE executionId = :executionId
        """
    )
    suspend fun updateState(executionId: String, state: String): Int
}
