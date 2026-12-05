package org.atlas.prototype.infrastructure.persistence

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index

@Entity(
    tableName = "experiment5_resource_claims",
    primaryKeys = ["executionId", "claimIndex"],
    foreignKeys = [
        ForeignKey(
            entity = ResourceClaimOwnerEntity::class,
            parentColumns = ["executionId"],
            childColumns = ["executionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["executionId"])]
)
data class ResourceClaimEntity(
    val executionId: String,
    val claimIndex: Int,
    val namespace: String,
    val encodedSegments: String,
    val accessMode: String
)
