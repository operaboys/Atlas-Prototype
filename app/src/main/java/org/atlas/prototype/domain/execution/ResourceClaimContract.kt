package org.atlas.prototype.domain.execution

/**
 * A stable, hierarchical identity for a resource protected by execution admission.
 *
 * The namespace separates independent resource domains (for example, Termux filesystem
 * resources from an unrelated capability). An empty [segments] list denotes the whole
 * namespace and can be used as a conservative capability-wide claim.
 *
 * Segments are already-canonical identity components, not raw paths. This contract does
 * not normalize case, separators, Unicode, or filesystem aliases.
 */
data class ResourceKey(
    val namespace: String,
    val segments: List<String> = emptyList()
) {
    fun isValid(): Boolean =
        namespace.isNotBlank() &&
            namespace == namespace.trim() &&
            namespace.none { it.isISOControl() || it == '/' || it == '\\' } &&
            segments.all { segment ->
                segment.isNotBlank() &&
                    segment != "." &&
                    segment != ".." &&
                    segment.none { it.isISOControl() || it == '/' }
            }

    /** Returns true when this key is the same resource as, or an ancestor of, [other]. */
    fun isSameOrAncestorOf(other: ResourceKey): Boolean {
        if (namespace != other.namespace || segments.size > other.segments.size) return false
        return segments.indices.all { index -> segments[index] == other.segments[index] }
    }
}

enum class ResourceAccessMode {
    SHARED_READ,
    EXCLUSIVE_WRITE
}

data class ResourceClaim(
    val resource: ResourceKey,
    val accessMode: ResourceAccessMode
)

/**
 * Only unresolved/non-terminal executions belong in the admission snapshot.
 * SUCCEEDED/FAILED require authoritative terminal evidence; NOT_STARTED is reserved
 * for the repository's guarded pre-dispatch PREPARING rejection path.
 */
enum class ResourceClaimOwnerState {
    PREPARING,
    DISPATCH_INTENT,
    DISPATCHED,
    UNKNOWN,
    NOT_STARTED,
    SUCCEEDED,
    FAILED;

    /** Historical terminal states no longer participate in admission or hold claims. */
    val isTerminal: Boolean
        get() = this == NOT_STARTED || isVerifiedOutcome

    /** Outcomes that require authoritative Termux callback/result-file evidence. */
    val isVerifiedOutcome: Boolean
        get() = this == SUCCEEDED || this == FAILED
}

/**
 * The source-specific verifier's proof token for a complete, authoritative terminal result.
 *
 * The internal constructor prevents callers outside this module from passing raw callbacks
 * or result-file contents directly to the persistence boundary. A future adapter must issue
 * this value only after validating the source record and matching its execution ID.
 *
 * This contract does not parse or claim to verify Termux payloads; no runtime adapter is
 * wired in this implementation slice.
 */
data class VerifiedTerminalEvidence internal constructor(
    val executionId: String,
    val terminalState: ResourceClaimOwnerState,
    val source: TerminalEvidenceSource,
    val evidenceId: String,
    val verifiedAtEpochMs: Long
)

enum class TerminalEvidenceSource {
    CALLBACK,
    RESULT_FILE
}

data class ResourceClaimOwner(
    val executionId: String,
    val state: ResourceClaimOwnerState,
    val claims: List<ResourceClaim>
)

data class ResourceAdmissionRequest(
    val executionId: String,
    val claims: List<ResourceClaim>
)

enum class ResourceAdmissionReason {
    INVALID_CAPACITY,
    INVALID_EXECUTION_ID,
    INVALID_REQUEST_CLAIMS,
    INVALID_ACTIVE_OWNERS,
    EXECUTION_ALREADY_OWNED,
    RESOURCE_CONFLICT,
    CAPACITY_REACHED
}

data class ResourceClaimConflict(
    val heldByExecutionId: String,
    val requestedClaim: ResourceClaim,
    val heldClaim: ResourceClaim
)

sealed interface ResourceAdmissionDecision {
    data class Granted(
        val executionId: String,
        val claims: List<ResourceClaim>,
        val activeExecutionCountAfterAdmission: Int
    ) : ResourceAdmissionDecision

    /**
     * The request was not admitted by this evaluation. RESOURCE_CONFLICT and
     * CAPACITY_REACHED do not decide whether a caller should reject, queue, or retry.
     */
    data class NotAdmitted(
        val reason: ResourceAdmissionReason,
        val conflicts: List<ResourceClaimConflict> = emptyList()
    ) : ResourceAdmissionDecision
}

/**
 * Pure, all-or-nothing admission evaluation.
 *
 * This function does not acquire, persist, release, queue, or dispatch anything. The
 * caller must atomically persist the returned complete claim set with the durable
 * Execution state before crossing the external dispatch boundary.
 *
 * Resource conflict and global capacity are intentionally separate outcomes. Blocked
 * means "not admitted by this evaluation"; it does not choose final rejection versus
 * queue/serialization. Queue policy and numeric production capacity remain decisions
 * for a later validated stage.
 */
object ResourceClaimAdmission {
    fun evaluate(
        request: ResourceAdmissionRequest,
        activeOwners: List<ResourceClaimOwner>,
        maxConcurrentExecutions: Int
    ): ResourceAdmissionDecision {
        if (maxConcurrentExecutions <= 0) {
            return notAdmitted(ResourceAdmissionReason.INVALID_CAPACITY)
        }
        if (request.executionId.isBlank()) {
            return notAdmitted(ResourceAdmissionReason.INVALID_EXECUTION_ID)
        }
        if (!hasValidClaims(request.claims)) {
            return notAdmitted(ResourceAdmissionReason.INVALID_REQUEST_CLAIMS)
        }
        if (!hasValidOwners(activeOwners)) {
            return notAdmitted(ResourceAdmissionReason.INVALID_ACTIVE_OWNERS)
        }
        if (activeOwners.any { it.executionId == request.executionId }) {
            return notAdmitted(ResourceAdmissionReason.EXECUTION_ALREADY_OWNED)
        }

        val conflicts = activeOwners.flatMap { owner ->
            request.claims.flatMap { requested ->
                owner.claims.mapNotNull { held ->
                    if (claimsConflict(requested, held)) {
                        ResourceClaimConflict(owner.executionId, requested, held)
                    } else {
                        null
                    }
                }
            }
        }.sortedWith(conflictComparator)

        if (conflicts.isNotEmpty()) {
            return ResourceAdmissionDecision.NotAdmitted(
                reason = ResourceAdmissionReason.RESOURCE_CONFLICT,
                conflicts = conflicts
            )
        }

        if (activeOwners.size >= maxConcurrentExecutions) {
            return notAdmitted(ResourceAdmissionReason.CAPACITY_REACHED)
        }

        return ResourceAdmissionDecision.Granted(
            executionId = request.executionId,
            claims = request.claims.sortedWith(claimComparator),
            activeExecutionCountAfterAdmission = activeOwners.size + 1
        )
    }

    private fun hasValidOwners(owners: List<ResourceClaimOwner>): Boolean {
        if (owners.any { it.executionId.isBlank() || !hasValidClaims(it.claims) }) return false
        return owners.map { it.executionId }.distinct().size == owners.size
    }

    private fun hasValidClaims(claims: List<ResourceClaim>): Boolean {
        if (claims.isEmpty() || claims.any { !it.resource.isValid() }) return false
        return claims.map { it.resource }.distinct().size == claims.size
    }

    private fun claimsConflict(requested: ResourceClaim, held: ResourceClaim): Boolean {
        val resourcesOverlap =
            requested.resource.isSameOrAncestorOf(held.resource) ||
                held.resource.isSameOrAncestorOf(requested.resource)
        if (!resourcesOverlap) return false
        return requested.accessMode == ResourceAccessMode.EXCLUSIVE_WRITE ||
            held.accessMode == ResourceAccessMode.EXCLUSIVE_WRITE
    }

    private fun notAdmitted(reason: ResourceAdmissionReason) =
        ResourceAdmissionDecision.NotAdmitted(reason)

    private val claimComparator = Comparator<ResourceClaim> { left, right ->
        compareClaims(left, right)
    }

    private val conflictComparator = Comparator<ResourceClaimConflict> { left, right ->
        var result = left.heldByExecutionId.compareTo(right.heldByExecutionId)
        if (result == 0) result = compareClaims(left.requestedClaim, right.requestedClaim)
        if (result == 0) result = compareClaims(left.heldClaim, right.heldClaim)
        result
    }

    private fun compareClaims(left: ResourceClaim, right: ResourceClaim): Int {
        var result = left.resource.namespace.compareTo(right.resource.namespace)
        if (result != 0) return result

        val commonSize = minOf(left.resource.segments.size, right.resource.segments.size)
        for (index in 0 until commonSize) {
            result = left.resource.segments[index].compareTo(right.resource.segments[index])
            if (result != 0) return result
        }
        result = left.resource.segments.size.compareTo(right.resource.segments.size)
        if (result != 0) return result
        return left.accessMode.name.compareTo(right.accessMode.name)
    }
}
