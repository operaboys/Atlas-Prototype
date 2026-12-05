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
 * Transactional persistence boundary for resource admission.
 *
 * Admission reads the complete unresolved-owner snapshot, evaluates it, and inserts the
 * owner plus every claim in one SQLite transaction. This prevents two callers from
 * evaluating stale snapshots and both acquiring overlapping resources.
 *
 * This repository is not wired into the Application, dispatch path, or any existing DB.
 * Callers must still keep claims until authoritative terminal evidence exists.
 */
class RoomResourceClaimRepository(
    private val database: Experiment5ResourceClaimDatabase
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
            dao.insertOwner(
                ResourceClaimOwnerEntity(
                    executionId = decision.executionId,
                    state = ResourceClaimOwnerState.PREPARING.name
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

    /** Updates only the unresolved owner state; claims remain held unchanged. */
    suspend fun updateState(
        executionId: String,
        state: ResourceClaimOwnerState
    ): Boolean = database.withTransaction {
        dao.updateState(executionId, state.name) == 1
    }

    /** Returns a consistent snapshot or fails closed if persisted rows are malformed. */
    suspend fun loadOwners(): List<ResourceClaimOwner> = database.withTransaction {
        readOwnersOrNull() ?: throw IllegalStateException(
            "Persisted resource-claim owner snapshot is malformed"
        )
    }

    private suspend fun readOwnersOrNull(): List<ResourceClaimOwner>? {
        val owners = dao.getOwners()
        val result = ArrayList<ResourceClaimOwner>(owners.size)

        for (owner in owners) {
            val state = enumValueOrNull<ResourceClaimOwnerState>(owner.state) ?: return null
            val storedClaims = dao.getClaims(owner.executionId)
            if (storedClaims.isEmpty()) return null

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

    private fun encodeSegments(segments: List<String>): String =
        segments.joinToString(SEGMENT_SEPARATOR)

    private fun decodeSegments(encoded: String): List<String>? {
        if (encoded.isEmpty()) return emptyList()
        val segments = encoded.split(SEGMENT_SEPARATOR)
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
