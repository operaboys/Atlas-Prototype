package org.atlas.prototype.domain.execution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ResourceClaimAdmissionTest {
    private fun key(namespace: String = "termux.fs", vararg segments: String) =
        ResourceKey(namespace, segments.toList())

    private fun claim(
        vararg segments: String,
        namespace: String = "termux.fs",
        mode: ResourceAccessMode = ResourceAccessMode.EXCLUSIVE_WRITE
    ) = ResourceClaim(key(namespace, *segments), mode)

    private fun owner(
        id: String,
        vararg claims: ResourceClaim,
        state: ResourceClaimOwnerState = ResourceClaimOwnerState.DISPATCHED
    ) = ResourceClaimOwner(id, state, claims.toList())

    private fun request(
        vararg claims: ResourceClaim,
        id: String = "new"
    ) = ResourceAdmissionRequest(id, claims.toList())

    private fun evaluate(
        request: ResourceAdmissionRequest,
        owners: List<ResourceClaimOwner> = emptyList(),
        capacity: Int = 8
    ) = ResourceClaimAdmission.evaluate(request, owners, capacity)

    private fun assertGranted(decision: ResourceAdmissionDecision) {
        assertTrue("Expected admission, got $decision", decision is ResourceAdmissionDecision.Granted)
    }

    private fun assertRejected(
        decision: ResourceAdmissionDecision,
        reason: ResourceAdmissionRejection
    ) {
        assertTrue("Expected rejection, got $decision", decision is ResourceAdmissionDecision.Rejected)
        assertEquals(reason, (decision as ResourceAdmissionDecision.Rejected).reason)
    }

    @Test
    fun sharedReadersMayHoldTheSameResource() {
        val decision = evaluate(
            request(claim("home", "project", mode = ResourceAccessMode.SHARED_READ)),
            listOf(owner("reader-1", claim("home", "project", mode = ResourceAccessMode.SHARED_READ)))
        )

        assertGranted(decision)
    }

    @Test
    fun sharedParentAndChildReadsAreCompatible() {
        val decision = evaluate(
            request(claim("home", mode = ResourceAccessMode.SHARED_READ)),
            listOf(owner("child-reader", claim("home", "project", mode = ResourceAccessMode.SHARED_READ)))
        )

        assertGranted(decision)
    }

    @Test
    fun exclusiveWriteConflictsWithSharedReadOnSameResource() {
        val decision = evaluate(
            request(claim("home", "project", mode = ResourceAccessMode.EXCLUSIVE_WRITE)),
            listOf(owner("reader", claim("home", "project", mode = ResourceAccessMode.SHARED_READ)))
        )

        assertRejected(decision, ResourceAdmissionRejection.RESOURCE_CONFLICT)
        assertEquals(1, (decision as ResourceAdmissionDecision.Rejected).conflicts.size)
    }

    @Test
    fun sharedReadConflictsWithExistingExclusiveWriteOnSameResource() {
        val decision = evaluate(
            request(claim("home", "project", mode = ResourceAccessMode.SHARED_READ)),
            listOf(owner("writer", claim("home", "project", mode = ResourceAccessMode.EXCLUSIVE_WRITE)))
        )

        assertRejected(decision, ResourceAdmissionRejection.RESOURCE_CONFLICT)
    }

    @Test
    fun parentAndChildConflictWhenEitherClaimIsExclusive() {
        val cases = listOf(
            claim("home", mode = ResourceAccessMode.EXCLUSIVE_WRITE) to
                claim("home", "project", "file.txt", mode = ResourceAccessMode.SHARED_READ),
            claim("home", mode = ResourceAccessMode.SHARED_READ) to
                claim("home", "project", "file.txt", mode = ResourceAccessMode.EXCLUSIVE_WRITE)
        )

        cases.forEach { (requested, held) ->
            assertRejected(
                evaluate(request(requested), listOf(owner("held", held))),
                ResourceAdmissionRejection.RESOURCE_CONFLICT
            )
        }
    }

    @Test
    fun independentSiblingResourcesMayBeWrittenConcurrently() {
        val decision = evaluate(
            request(claim("home", "project-b")),
            listOf(owner("project-a", claim("home", "project-a")))
        )

        assertGranted(decision)
    }

    @Test
    fun namespacesAreIndependent() {
        val decision = evaluate(
            request(claim("profile", namespace = "termux.process")),
            listOf(owner("filesystem", claim("profile", namespace = "termux.fs")))
        )

        assertGranted(decision)
    }

    @Test
    fun namespaceRootClaimConflictsWithEveryDescendant() {
        val decision = evaluate(
            request(claim("home", "project", mode = ResourceAccessMode.SHARED_READ)),
            listOf(owner("capability-owner", claim()))
        )

        assertRejected(decision, ResourceAdmissionRejection.RESOURCE_CONFLICT)
    }

    @Test
    fun unknownRetainsItsOwnClaimsWithoutGloballyBlockingUnrelatedWork() {
        val unknown = owner(
            "uncertain",
            claim("home", "project-a"),
            state = ResourceClaimOwnerState.UNKNOWN
        )

        val conflicting = evaluate(
            request(claim("home", "project-a", mode = ResourceAccessMode.SHARED_READ), id = "blocked"),
            listOf(unknown)
        )
        val unrelated = evaluate(
            request(claim("home", "project-b"), id = "independent"),
            listOf(unknown)
        )

        assertRejected(conflicting, ResourceAdmissionRejection.RESOURCE_CONFLICT)
        assertGranted(unrelated)
    }

    @Test
    fun multiResourceRequestIsAllOrNothingWhenOneClaimConflicts() {
        val active = listOf(owner("held", claim("home", "shared")))
        val requested = request(claim("home", "free"), claim("home", "shared"), id = "multi")

        val decision = evaluate(requested, active)

        assertRejected(decision, ResourceAdmissionRejection.RESOURCE_CONFLICT)
        assertEquals(2, requested.claims.size)
        assertEquals(1, active.size)
    }

    @Test
    fun capacityIsIndependentFromResourceConflicts() {
        val oneActive = listOf(owner("one", claim("home", "one")))
        val twoActive = oneActive + owner("two", claim("home", "two"))

        assertGranted(
            evaluate(
                request(claim("home", "three"), id = "within-capacity"),
                oneActive,
                capacity = 2
            )
        )
        assertRejected(
            evaluate(
                request(claim("home", "three"), id = "at-capacity"),
                twoActive,
                capacity = 2
            ),
            ResourceAdmissionRejection.CAPACITY_REACHED
        )
    }

    @Test
    fun resourceConflictIsReportedSeparatelyFromCapacitySaturation() {
        val active = listOf(owner("held", claim("home")))

        val decision = evaluate(
            request(claim("home", "child", mode = ResourceAccessMode.SHARED_READ)),
            active,
            capacity = 1
        )

        assertRejected(decision, ResourceAdmissionRejection.RESOURCE_CONFLICT)
    }

    @Test
    fun duplicateClaimForOneResourceIsRejectedInsteadOfSilentlyMerged() {
        val duplicated = claim("home", mode = ResourceAccessMode.SHARED_READ)

        assertRejected(
            evaluate(request(duplicated, duplicated)),
            ResourceAdmissionRejection.INVALID_REQUEST_CLAIMS
        )
    }

    @Test
    fun emptyOrInvalidRequestClaimsFailClosed() {
        assertRejected(
            evaluate(request()),
            ResourceAdmissionRejection.INVALID_REQUEST_CLAIMS
        )
        assertRejected(
            evaluate(request(claim("home", "..", "escape"))),
            ResourceAdmissionRejection.INVALID_REQUEST_CLAIMS
        )
        assertRejected(
            evaluate(request(claim(namespace = " "))),
            ResourceAdmissionRejection.INVALID_REQUEST_CLAIMS
        )
    }

    @Test
    fun malformedActiveOwnerSnapshotFailsClosed() {
        val malformed = ResourceClaimOwner("bad-owner", ResourceClaimOwnerState.DISPATCHED, emptyList())

        assertRejected(
            evaluate(request(claim("home")), listOf(malformed)),
            ResourceAdmissionRejection.INVALID_ACTIVE_OWNERS
        )
    }

    @Test
    fun duplicateActiveOwnerIdsFailClosed() {
        val shared = claim("home", mode = ResourceAccessMode.SHARED_READ)
        val owners = listOf(owner("duplicate", shared), owner("duplicate", shared))

        assertRejected(
            evaluate(request(claim("elsewhere", mode = ResourceAccessMode.SHARED_READ)), owners),
            ResourceAdmissionRejection.INVALID_ACTIVE_OWNERS
        )
    }

    @Test
    fun executionAlreadyOwningClaimsCannotBeAdmittedAgain() {
        val active = listOf(owner("same-id", claim("home", mode = ResourceAccessMode.SHARED_READ)))

        assertRejected(
            evaluate(request(claim("elsewhere", mode = ResourceAccessMode.SHARED_READ), id = "same-id"), active),
            ResourceAdmissionRejection.EXECUTION_ALREADY_OWNED
        )
    }

    @Test
    fun nonPositiveCapacityFailsClosed() {
        assertRejected(
            evaluate(request(claim("home")), capacity = 0),
            ResourceAdmissionRejection.INVALID_CAPACITY
        )
    }

    @Test
    fun grantedClaimsAreReturnedInDeterministicOrder() {
        val decision = evaluate(
            request(claim("z"), claim("a", "child"))
        ) as ResourceAdmissionDecision.Granted

        assertEquals(
            listOf(key("termux.fs", "a", "child"), key("termux.fs", "z")),
            decision.claims.map { it.resource }
        )
    }

    @Test
    fun conflictEvidenceIsDeterministicRegardlessOfInputOrder() {
        val heldA = owner("owner-a", claim("home", "a"))
        val heldB = owner("owner-b", claim("home", "b"))
        val requested = request(
            claim("home", "b", mode = ResourceAccessMode.SHARED_READ),
            claim("home", "a", mode = ResourceAccessMode.SHARED_READ)
        )

        val forward = evaluate(requested, listOf(heldB, heldA)) as ResourceAdmissionDecision.Rejected
        val reversed = evaluate(requested, listOf(heldA, heldB)) as ResourceAdmissionDecision.Rejected

        assertEquals(ResourceAdmissionRejection.RESOURCE_CONFLICT, forward.reason)
        assertEquals(forward.conflicts, reversed.conflicts)
        assertEquals(listOf("owner-a", "owner-b"), forward.conflicts.map { it.heldByExecutionId })
    }

    @Test
    fun exclusiveWritersCannotHoldTheSameResource() {
        assertRejected(
            evaluate(
                request(claim("home", "project")),
                listOf(owner("existing-writer", claim("home", "project")))
            ),
            ResourceAdmissionRejection.RESOURCE_CONFLICT
        )
    }

    @Test
    fun everyUnresolvedOwnerStateRetainsItsClaims() {
        ResourceClaimOwnerState.values().forEach { state ->
            assertRejected(
                evaluate(
                    request(claim("home", "project", mode = ResourceAccessMode.SHARED_READ)),
                    listOf(owner("unresolved-$state", claim("home", "project"), state = state))
                ),
                ResourceAdmissionRejection.RESOURCE_CONFLICT
            )
        }
    }

    @Test
    fun blankExecutionIdFailsClosed() {
        assertRejected(
            evaluate(request(claim("home"), id = " ")),
            ResourceAdmissionRejection.INVALID_EXECUTION_ID
        )
    }

}
