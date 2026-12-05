package org.atlas.prototype.infrastructure.persistence

import androidx.room.withTransaction
import org.atlas.prototype.domain.execution.ResourceAccessMode
import org.atlas.prototype.domain.execution.ResourceAdmissionDecision
import org.atlas.prototype.domain.execution.ResourceAdmissionReason
import org.atlas.prototype.domain.execution.ResourceAdmissionRequest
import org.atlas.prototype.domain.execution.ResourceClaim
import org.atlas.prototype.domain.execution.ResourceClaimAdmission
import org.atlas.prototype.domain.execution.ResourceClaimOwner
import org.atlas.prototype.domain.execution.ResourceClaimOwnerState
import org.atlas.prototype.domain.execution.ResourceKey

/**
 * Transactional persistence boundary for execution projection + resource admission.
 *
 * Admission reads the complete unresolved-owner snapshot, evaluates it, and inserts the
 * execution projection, owner and every claim in one SQLite transaction. This prevents
 * two callers from evaluating stale snapshots and both acquiring overlapping resources.
 *
 * This repository is not wired into the Application, dispatch path, or any existing DB.
 * Claims remain held for every unresolved state, including UNKNOWN. Terminal release is
 * intentionally unavailable until an authoritative per-execution result verifier exists.
 */
class RoomResourceClaimRepository(
    private val database: Experiment5ResourceClaimDatabase,
    private val clockMillis: () -> Long = { System.currentTimeMillis() }
) {
    private val dao = database.resourceClaimDao()

    suspend fun admit(
        request: ResourceAdmissionRequest,
        maxConcurrentExecutions: Int
    ): ResourceAdmissionDecision = database.withTransaction {
        val activeOwners = readOwnersOrNull()
            ?: return@withTransaction ResourceAdmissionDecision.NotAdmitted(
                ResourceAdmissionReason.INVALID_ACTIVE_OWNERS
            )

        val decision = ResourceClaimAdmission.evaluate(
            request = request,
            activeOwners = activeOwners,
            maxConcurrentExecutions = maxConcurrentExecutions
        )

        if (decision is ResourceAdmissionDecision.Granted) {
            val now = clockMillis()
            dao.insertExecutionProjection(
                Experiment5ExecutionProjectionEntity(
                    executionId = decision.executionId,
                    state = ResourceClaimOwnerState.PREPARING.name,
                    createdAtEpochMs = now,
                    updatedAtEpochMs = now
                )
            )
            dao.insertOwner(
                ResourceClaimOwnerEntity(
                    executionId = decision.executionId,
                    state = ResourceClaimOwnerState.PREPARING.name,
                    claimCount = decision.claims.size
                )
            )
            dao.insertClaims(
                decision.claims.mapIndexed { index, claim ->
                    ResourceClaimEntity(
                        executionId = decision.executionId,
                        claimIndex = index,
                        namespace = claim.resource.namespace,
                        encodedSegments = encodeSegments(claim.resource.segments),
                        accessMode = claim.accessMode.name
                    )
                }
            )
        }

        decision
    }

    /**
     * Advances the owner and execution projection together. A mismatch or partial update
     * fails closed; the surrounding transaction rolls back both rows.
     */
    suspend fun updateState(
        executionId: String,
        state: ResourceClaimOwnerState
    ): Boolean = database.withTransaction {
        val currentOwner = dao.getOwner(executionId) ?: return@withTransaction false
        val currentProjection = dao.getExecutionProjection(executionId)
            ?: return@withTransaction false
        if (currentOwner.state != currentProjection.state) return@withTransaction false

        val currentState = enumValueOrNull<ResourceClaimOwnerState>(currentOwner.state)
            ?: return@withTransaction false
        if (!canAdvance(currentState, state)) return@withTransaction false

        val updatedAt = clockMillis()
        check(dao.updateState(executionId, state.name) == 1) {
            "Resource owner state update did not affect exactly one row"
        }
        check(
            dao.updateExecutionProjectionState(executionId, state.name, updatedAt) == 1
        ) {
            "Execution projection state update did not affect exactly one row"
        }
        true
    }

    /** Returns a consistent snapshot or fails closed if any persisted rows are malformed. */
    suspend fun loadOwners(): List<ResourceClaimOwner> = database.withTransaction {
        readOwnersOrNull() ?: throw IllegalStateException(
            "Persisted execution/resource-claim snapshot is malformed"
        )
    }

    private suspend fun readOwnersOrNull(): List<ResourceClaimOwner>? {
        val owners = dao.getOwners()
        val projections = dao.getExecutionProjections()
        if (projections.size != owners.size) return null

        val projectionById = projections.associateBy { it.executionId }
        if (projectionById.size != projections.size) return null

        val result = ArrayList<ResourceClaimOwner>(owners.size)
        for (owner in owners) {
            if (owner.claimCount <= 0) return null
            val state = enumValueOrNull<ResourceClaimOwnerState>(owner.state) ?: return null
            val projection = projectionById[owner.executionId] ?: return null
            if (projection.state != owner.state) return null
            if (projection.createdAtEpochMs <= 0L ||
                projection.updatedAtEpochMs < projection.createdAtEpochMs
            ) return null

            val storedClaims = dao.getClaims(owner.executionId)
            if (storedClaims.size != owner.claimCount) return null
            if (storedClaims.map { it.claimIndex } != storedClaims.indices.toList()) return null

            val claims = storedClaims.map { stored ->
                val accessMode = enumValueOrNull<ResourceAccessMode>(stored.accessMode)
                    ?: return null
                val segments = decodeSegments(stored.encodedSegments) ?: return null
                val resource = ResourceKey(stored.namespace, segments)
                if (!resource.isValid()) return null
                ResourceClaim(resource, accessMode)
            }

            if (claims.map { it.resource }.distinct().size != claims.size) return null
            result += ResourceClaimOwner(owner.executionId, state, claims)
        }

        if (result.map { it.executionId }.distinct().size != result.size) return null
        return result
    }

    private fun canAdvance(
        current: ResourceClaimOwnerState,
        next: ResourceClaimOwnerState
    ): Boolean = when (current) {
        ResourceClaimOwnerState.PREPARING ->
            next == ResourceClaimOwnerState.PREPARING ||
                next == ResourceClaimOwnerState.DISPATCH_INTENT
        ResourceClaimOwnerState.DISPATCH_INTENT ->
            next == ResourceClaimOwnerState.DISPATCH_INTENT ||
                next == ResourceClaimOwnerState.DISPATCHED ||
                next == ResourceClaimOwnerState.UNKNOWN
        ResourceClaimOwnerState.DISPATCHED ->
            next == ResourceClaimOwnerState.DISPATCHED ||
                next == ResourceClaimOwnerState.UNKNOWN
        ResourceClaimOwnerState.UNKNOWN ->
            next == ResourceClaimOwnerState.UNKNOWN
    }

    private fun encodeSegments(segments: List<String>): String =
        segments.joinToString(SEGMENT_SEPARATOR.toString())

    private fun decodeSegments(encoded: String): List<String>? {
        if (encoded.isEmpty()) return emptyList()
        val segments = encoded.split(SEGMENT_SEPARATOR.toString())
        return segments.takeIf { values ->
            values.all { segment -> segment.isNotBlank() && segment.none { it.isISOControl() } }
        }
    }

    private inline fun <reified T : Enum<T>> enumValueOrNull(value: String): T? =
        try {
            enumValueOf<T>(value)
        } catch (_: IllegalArgumentException) {
            null
        }

    private companion object {
        // ResourceKey rejects ISO control characters, so this delimiter is unambiguous.
        const val SEGMENT_SEPARATOR = '\u001F'
    }
}
