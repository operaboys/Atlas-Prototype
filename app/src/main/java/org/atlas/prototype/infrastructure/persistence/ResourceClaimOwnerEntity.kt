package org.atlas.prototype.infrastructure.persistence

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "experiment5_resource_claim_owners")
data class ResourceClaimOwnerEntity(
    @PrimaryKey val executionId: String,
    val state: String,
    val claimCount: Int
)
