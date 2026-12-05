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
import org.atlas.prototype.domain.execution.VerifiedTerminalEvidence

/**
 * Transactional persistence boundary for execution projection + resource admission.
 *
 * Admission reads and validates the complete persisted lifecycle snapshot, but only
 * unresolved executions participate in conflict and capacity evaluation. Terminal
 * executions remain as history while their resource-claim rows are removed atomically.
 *
 * This repository is not wired into the Application, dispatch path, or any existing DB.
 * Terminal release requires a VerifiedTerminalEvidence token from a trusted,
 * source-specific verifier. Raw callbacks, timeouts, missing evidence, and generic state
 * updates cannot release claims.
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
        val allOwners = readOwnersOrNull()
            ?: return@withTransaction ResourceAdmissionDecision.NotAdmitted(
                ResourceAdmissionReason.INVALID_ACTIVE_OWNERS
            )
        if (allOwners.any { it.executionId == request.executionId }) {
            return@withTransaction ResourceAdmissionDecision.NotAdmitted(
                ResourceAdmissionReason.EXECUTION_ALREADY_OWNED
            )
        }
        val activeOwners = allOwners.filterNot { it.state.isTerminal }

        val decision = ResourceClaimAdmission.evaluate(
            request = request,
            activeOwners = activeOwners,
            maxConcurrentExecutions = maxConcurrentExecutions
        )

        if (decision is ResourceAdmissionDecision.Granted) {
            val now = clockMillis()
            check(now > 0L) { "Clock must return a positive epoch timestamp" }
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
     * Advances only non-terminal execution phases. Terminal states are deliberately
     * rejected here; they can be reached only through [complete] with verified evidence.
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
        if (updatedAt <= 0L) return@withTransaction false

        check(dao.updateState(executionId, state.name, currentOwner.claimCount) == 1) {
            "Resource owner state update did not affect exactly one row"
        }
        check(
            dao.updateExecutionProjectionState(executionId, state.name, updatedAt) == 1
        ) {
            "Execution projection state update did not affect exactly one row"
        }
        true
    }

    /**
     * Resolves a PREPARING owner that is known not to have crossed the durable dispatch
     * boundary. This is not a generic force-release and must only be called when the
     * coordinator guarantees that no Termux dispatch can occur before DISPATCH_INTENT
     * is durably committed.
     *
     * The owner, execution projection, and complete claim-set release are one transaction.
     * DISPATCH_INTENT, DISPATCHED, and UNKNOWN are never eligible for this path.
     * Repeating an already completed NOT_STARTED resolution is idempotent.
     */
    suspend fun rejectBeforeDispatch(executionId: String): Boolean =
        database.withTransaction {
            val allOwners = readOwnersOrNull() ?: return@withTransaction false
            val owner = allOwners.singleOrNull { it.executionId == executionId }
                ?: return@withTransaction false
            val projection = dao.getExecutionProjection(executionId)
                ?: return@withTransaction false
            if (projection.state != owner.state.name) return@withTransaction false

            if (owner.state == ResourceClaimOwnerState.NOT_STARTED) {
                return@withTransaction true
            }
            if (owner.state != ResourceClaimOwnerState.PREPARING) {
                return@withTransaction false
            }

            val persistedOwner = dao.getOwner(executionId)
                ?: return@withTransaction false
            if (persistedOwner.claimCount <= 0 ||
                owner.claims.size != persistedOwner.claimCount
            ) {
                return@withTransaction false
            }

            val updatedAt = clockMillis()
            if (updatedAt <= 0L) return@withTransaction false

            check(
                dao.updateState(
                    executionId,
                    ResourceClaimOwnerState.NOT_STARTED.name,
                    claimCount = 0
                ) == 1
            ) {
                "Pre-dispatch rejection did not update exactly one resource owner"
            }
            check(dao.deleteClaims(executionId) == persistedOwner.claimCount) {
                "Pre-dispatch rejection did not release the complete claim set"
            }
            check(
                dao.updateExecutionProjectionState(
                    executionId,
                    ResourceClaimOwnerState.NOT_STARTED.name,
                    updatedAt
                ) == 1
            ) {
                "Pre-dispatch rejection did not update exactly one execution projection"
            }
            true
        }

    /**
     * Atomically records a verified terminal outcome and releases the complete claim set.
     *
     * DISPATCH_INTENT, DISPATCHED, and UNKNOWN may be resolved. PREPARING may not, because
     * it is before the durable dispatch boundary. Repeating the same terminal outcome is
     * idempotent; contradictory evidence cannot overwrite the first accepted outcome.
     *
     * The evidence token is a trust boundary, not a parser. A production caller must obtain
     * it from a source-specific verifier; this isolated slice does not wire such a verifier.
     */
    suspend fun complete(evidence: VerifiedTerminalEvidence): Boolean {
        if (!isValidEvidence(evidence)) return false

        return database.withTransaction {
            val allOwners = readOwnersOrNull() ?: return@withTransaction false
            val owner = allOwners.singleOrNull { it.executionId == evidence.executionId }
                ?: return@withTransaction false
            val projection = dao.getExecutionProjection(evidence.executionId)
                ?: return@withTransaction false
            if (projection.state != owner.state.name) return@withTransaction false

            if (owner.state.isTerminal) {
                return@withTransaction owner.state == evidence.terminalState
            }

            if (owner.state !in setOf(
                    ResourceClaimOwnerState.DISPATCH_INTENT,
                    ResourceClaimOwnerState.DISPATCHED,
                    ResourceClaimOwnerState.UNKNOWN
                )
            ) {
                return@withTransaction false
            }

            val persistedOwner = dao.getOwner(evidence.executionId)
                ?: return@withTransaction false
            if (persistedOwner.claimCount <= 0 ||
                owner.claims.size != persistedOwner.claimCount
            ) {
                return@withTransaction false
            }

            val updatedAt = clockMillis()
            if (updatedAt <= 0L) return@withTransaction false

            check(
                dao.updateState(
                    evidence.executionId,
                    evidence.terminalState.name,
                    claimCount = 0
                ) == 1
            ) {
                "Terminal resource owner update did not affect exactly one row"
            }
            check(dao.deleteClaims(evidence.executionId) == persistedOwner.claimCount) {
                "Terminal claim release did not delete the complete claim set"
            }
            check(
                dao.updateExecutionProjectionState(
                    evidence.executionId,
                    evidence.terminalState.name,
                    updatedAt
                ) == 1
            ) {
                "Terminal execution projection update did not affect exactly one row"
            }
            true
        }
    }

    /** Returns only unresolved owners; terminal history is retained but owns no claims. */
    suspend fun loadOwners(): List<ResourceClaimOwner> = database.withTransaction {
        (readOwnersOrNull() ?: throw IllegalStateException(
            "Persisted execution/resource-claim snapshot is malformed"
        )).filterNot { it.state.isTerminal }
    }

    /**
     * Returns a consistent lifecycle snapshot or fails closed if any persisted rows are
     * malformed. Terminal rows must have zero claims; unresolved rows must have all claims.
     */
    private suspend fun readOwnersOrNull(): List<ResourceClaimOwner>? {
        val owners = dao.getOwners()
        val projections = dao.getExecutionProjections()
        if (projections.size != owners.size) return null

        val projectionById = projections.associateBy { it.executionId }
        if (projectionById.size != projections.size) return null

        val result = ArrayList<ResourceClaimOwner>(owners.size)
        for (owner in owners) {
            val state = enumValueOrNull<ResourceClaimOwnerState>(owner.state) ?: return null
            val projection = projectionById[owner.executionId] ?: return null
            if (projection.state != owner.state) return null
            if (projection.createdAtEpochMs <= 0L || projection.updatedAtEpochMs <= 0L) return null

            val storedClaims = dao.getClaims(owner.executionId)
            if (state.isTerminal) {
                if (owner.claimCount != 0 || storedClaims.isNotEmpty()) return null
            } else {
                if (owner.claimCount <= 0 || storedClaims.size != owner.claimCount) return null
            }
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

    private fun isValidEvidence(evidence: VerifiedTerminalEvidence): Boolean =
        evidence.executionId.isNotBlank() &&
            evidence.executionId == evidence.executionId.trim() &&
            evidence.terminalState.isVerifiedOutcome &&
            evidence.evidenceId.isNotBlank() &&
            evidence.evidenceId == evidence.evidenceId.trim() &&
            evidence.evidenceId.none { it.isISOControl() } &&
            evidence.verifiedAtEpochMs > 0L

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
        ResourceClaimOwnerState.NOT_STARTED,
        ResourceClaimOwnerState.SUCCEEDED,
        ResourceClaimOwnerState.FAILED -> false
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
