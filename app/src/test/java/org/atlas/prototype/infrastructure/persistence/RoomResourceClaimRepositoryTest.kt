package org.atlas.prototype.infrastructure.persistence

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.coroutineScope
import org.atlas.prototype.domain.execution.ResourceAccessMode
import org.atlas.prototype.domain.execution.ResourceAdmissionDecision
import org.atlas.prototype.domain.execution.ResourceAdmissionReason
import org.atlas.prototype.domain.execution.ResourceAdmissionRequest
import org.atlas.prototype.domain.execution.ResourceClaim
import org.atlas.prototype.domain.execution.ResourceClaimOwner
import org.atlas.prototype.domain.execution.ResourceClaimOwnerState
import org.atlas.prototype.domain.execution.ResourceKey
import org.atlas.prototype.domain.execution.TerminalEvidenceSource
import org.atlas.prototype.domain.execution.VerifiedTerminalEvidence
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RoomResourceClaimRepositoryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var database: Experiment5ResourceClaimDatabase
    private lateinit var repository: RoomResourceClaimRepository
    private var databaseName: String? = null
    private var clock = 1_000L

    private fun open(name: String = ":memory:") {
        database = Room.databaseBuilder(
            context,
            Experiment5ResourceClaimDatabase::class.java,
            name
        ).allowMainThreadQueries().build()
        repository = RoomResourceClaimRepository(database) { clock }
    }

    private fun claim(
        vararg segments: String,
        namespace: String = "termux.fs",
        mode: ResourceAccessMode = ResourceAccessMode.EXCLUSIVE_WRITE
    ) = ResourceClaim(ResourceKey(namespace, segments.toList()), mode)

    private fun request(id: String, vararg claims: ResourceClaim) =
        ResourceAdmissionRequest(id, claims.toList())

    private suspend fun insertProjection(
        id: String,
        state: ResourceClaimOwnerState,
        createdAt: Long = 1_000L,
        updatedAt: Long = createdAt
    ) {
        database.resourceClaimDao().insertExecutionProjection(
            Experiment5ExecutionProjectionEntity(
                executionId = id,
                state = state.name,
                createdAtEpochMs = createdAt,
                updatedAtEpochMs = updatedAt
            )
        )
    }

    @Before
    fun setUp() {
        open()
    }

    @After
    fun tearDown() {
        if (::database.isInitialized) database.close()
        databaseName?.let(context::deleteDatabase)
    }

    @Test
    fun admissionPersistsExecutionAndWholeClaimSetAndSurvivesDatabaseReopen() = runBlocking {
        val name = "experiment5-resource-claims-restart-test.db"
        databaseName = name
        context.deleteDatabase(name)
        database.close()
        open(name)

        val expectedClaims = listOf(
            claim("home", "project", "src"),
            claim("home", "project", "build")
        )
        val admitted = repository.admit(request("execution-1", *expectedClaims.toTypedArray()), 4)
        assertTrue(admitted is ResourceAdmissionDecision.Granted)

        val beforeRestart = repository.loadOwners().single()
        assertEquals("execution-1", beforeRestart.executionId)
        assertEquals(ResourceClaimOwnerState.PREPARING, beforeRestart.state)
        assertEquals(2, beforeRestart.claims.size)
        val projectionBeforeRestart = database.resourceClaimDao()
            .getExecutionProjection("execution-1")!!
        assertEquals(ResourceClaimOwnerState.PREPARING.name, projectionBeforeRestart.state)
        assertEquals(1_000L, projectionBeforeRestart.createdAtEpochMs)
        assertEquals(1_000L, projectionBeforeRestart.updatedAtEpochMs)

        database.close()
        clock = 2_000L
        open(name)

        val restored = repository.loadOwners()
        assertEquals(
            ResourceClaimOwner("execution-1", ResourceClaimOwnerState.PREPARING, beforeRestart.claims),
            restored.single()
        )
        val restoredProjection = database.resourceClaimDao()
            .getExecutionProjection("execution-1")!!
        assertEquals(projectionBeforeRestart, restoredProjection)
    }

    @Test
    fun resourceConflictIsDeniedButAnUnrelatedResourceCanBeAdmitted() = runBlocking {
        assertTrue(repository.admit(request("owner", claim("home", "project")), 4) is ResourceAdmissionDecision.Granted)

        val conflict = repository.admit(
            request("conflict", claim("home", "project", "src", mode = ResourceAccessMode.SHARED_READ)),
            4
        )
        assertEquals(
            ResourceAdmissionReason.RESOURCE_CONFLICT,
            (conflict as ResourceAdmissionDecision.NotAdmitted).reason
        )

        val independent = repository.admit(request("independent", claim("home", "other-project")), 4)
        assertTrue(independent is ResourceAdmissionDecision.Granted)
        assertEquals(setOf("owner", "independent"), repository.loadOwners().map { it.executionId }.toSet())
    }

    @Test
    fun capacityIsEnforcedAgainstPersistedOwners() = runBlocking {
        assertTrue(repository.admit(request("first", claim("home", "one")), 1) is ResourceAdmissionDecision.Granted)

        val decision = repository.admit(request("second", claim("home", "two")), 1)
        assertEquals(
            ResourceAdmissionReason.CAPACITY_REACHED,
            (decision as ResourceAdmissionDecision.NotAdmitted).reason
        )
        assertEquals(listOf("first"), repository.loadOwners().map { it.executionId })
    }

    @Test
    fun stateUpdatesKeepExecutionProjectionAndOwnerInLockstep() = runBlocking {
        assertTrue(repository.admit(request("owner", claim("home", "project")), 4) is ResourceAdmissionDecision.Granted)

        listOf(
            ResourceClaimOwnerState.DISPATCH_INTENT,
            ResourceClaimOwnerState.DISPATCHED,
            ResourceClaimOwnerState.UNKNOWN
        ).forEachIndexed { index, state ->
            clock += 1_000L
            assertTrue(repository.updateState("owner", state))
            val restored = repository.loadOwners().single()
            assertEquals(state, restored.state)
            assertEquals(listOf(claim("home", "project")), restored.claims)
            val projection = database.resourceClaimDao().getExecutionProjection("owner")!!
            assertEquals(state.name, projection.state)
            assertEquals(1_000L, projection.createdAtEpochMs)
            assertEquals(clock, projection.updatedAtEpochMs)
        }

        val blocked = repository.admit(
            request("blocked", claim("home", "project", mode = ResourceAccessMode.SHARED_READ)),
            4
        )
        assertEquals(
            ResourceAdmissionReason.RESOURCE_CONFLICT,
            (blocked as ResourceAdmissionDecision.NotAdmitted).reason
        )
        assertTrue(
            repository.admit(request("unrelated", claim("home", "other")), 4) is ResourceAdmissionDecision.Granted
        )
        assertFalse(repository.updateState("owner", ResourceClaimOwnerState.DISPATCHED))
        assertEquals(ResourceClaimOwnerState.UNKNOWN, repository.loadOwners().first { it.executionId == "owner" }.state)
    }

    @Test
    fun wallClockAdjustmentDoesNotInvalidateAnActiveExecutionProjection() = runBlocking {
        assertTrue(repository.admit(request("clock-shift", claim("home", "project")), 4) is ResourceAdmissionDecision.Granted)

        clock = 900L
        assertTrue(repository.updateState("clock-shift", ResourceClaimOwnerState.DISPATCH_INTENT))

        val owner = repository.loadOwners().single()
        val projection = database.resourceClaimDao().getExecutionProjection("clock-shift")!!
        assertEquals(ResourceClaimOwnerState.DISPATCH_INTENT, owner.state)
        assertEquals(1_000L, projection.createdAtEpochMs)
        assertEquals(900L, projection.updatedAtEpochMs)
    }

    @Test
    fun rejectedMultiClaimRequestDoesNotPersistAnyPartOfTheRequest() = runBlocking {
        repository.admit(request("owner", claim("home", "occupied")), 4)

        val decision = repository.admit(
            request("multi", claim("home", "free"), claim("home", "occupied")),
            4
        )

        assertEquals(
            ResourceAdmissionReason.RESOURCE_CONFLICT,
            (decision as ResourceAdmissionDecision.NotAdmitted).reason
        )
        assertEquals(listOf("owner"), repository.loadOwners().map { it.executionId })
        assertNull(database.resourceClaimDao().getExecutionProjection("multi"))
    }

    @Test
    fun concurrentConflictingAdmissionsHaveExactlyOneWinner() = runBlocking {
        val results = coroutineScope {
            listOf("first", "second").map { id ->
                async(Dispatchers.IO) {
                    repository.admit(request(id, claim("home", "shared")), 4)
                }
            }.map { it.await() }
        }

        assertEquals(1, results.count { it is ResourceAdmissionDecision.Granted })
        assertEquals(1, results.count {
            it is ResourceAdmissionDecision.NotAdmitted &&
                it.reason == ResourceAdmissionReason.RESOURCE_CONFLICT
        })
        assertEquals(1, repository.loadOwners().size)
        assertEquals(1, database.resourceClaimDao().getExecutionProjections().size)
    }

    @Test
    fun failedClaimBatchRollsBackExecutionProjectionOwnerAndAllClaimRows() = runBlocking {
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER reject_second_claim
            BEFORE INSERT ON experiment5_resource_claims
            WHEN NEW.claimIndex = 1
            BEGIN
                SELECT RAISE(ABORT, 'test-only claim insertion failure');
            END
            """.trimIndent()
        )

        try {
            repository.admit(
                request("rollback", claim("home", "first"), claim("home", "second")),
                4
            )
            fail("Expected the test trigger to abort the second claim insert")
        } catch (_: RuntimeException) {
            // Expected: the enclosing Room transaction must roll back projection + owner + claims.
        }

        assertTrue(repository.loadOwners().isEmpty())
        assertNull(database.resourceClaimDao().getExecutionProjection("rollback"))
    }

    @Test
    fun malformedPersistedOwnerSnapshotFailsClosed() = runBlocking {
        insertProjection("malformed", ResourceClaimOwnerState.DISPATCHED)
        database.resourceClaimDao().insertOwner(
            ResourceClaimOwnerEntity("malformed", "NOT_A_REAL_STATE", claimCount = 1)
        )
        database.resourceClaimDao().insertClaims(
            listOf(
                ResourceClaimEntity(
                    executionId = "malformed",
                    claimIndex = 0,
                    namespace = "termux.fs",
                    encodedSegments = "home",
                    accessMode = ResourceAccessMode.EXCLUSIVE_WRITE.name
                )
            )
        )

        val decision = repository.admit(request("new", claim("elsewhere")), 4)
        assertEquals(
            ResourceAdmissionReason.INVALID_ACTIVE_OWNERS,
            (decision as ResourceAdmissionDecision.NotAdmitted).reason
        )
    }

    @Test
    fun incompletePersistedClaimSetFailsClosed() = runBlocking {
        insertProjection("incomplete", ResourceClaimOwnerState.UNKNOWN)
        database.resourceClaimDao().insertOwner(
            ResourceClaimOwnerEntity("incomplete", ResourceClaimOwnerState.UNKNOWN.name, claimCount = 2)
        )
        database.resourceClaimDao().insertClaims(
            listOf(
                ResourceClaimEntity(
                    executionId = "incomplete",
                    claimIndex = 0,
                    namespace = "termux.fs",
                    encodedSegments = "home",
                    accessMode = ResourceAccessMode.EXCLUSIVE_WRITE.name
                )
            )
        )

        val decision = repository.admit(request("new", claim("elsewhere")), 4)
        assertEquals(
            ResourceAdmissionReason.INVALID_ACTIVE_OWNERS,
            (decision as ResourceAdmissionDecision.NotAdmitted).reason
        )
    }

    @Test
    fun missingExecutionProjectionFailsClosed() = runBlocking {
        database.resourceClaimDao().insertOwner(
            ResourceClaimOwnerEntity("orphan-owner", ResourceClaimOwnerState.UNKNOWN.name, claimCount = 1)
        )
        database.resourceClaimDao().insertClaims(
            listOf(
                ResourceClaimEntity(
                    executionId = "orphan-owner",
                    claimIndex = 0,
                    namespace = "termux.fs",
                    encodedSegments = "home",
                    accessMode = ResourceAccessMode.EXCLUSIVE_WRITE.name
                )
            )
        )

        val decision = repository.admit(request("new", claim("elsewhere")), 4)
        assertEquals(
            ResourceAdmissionReason.INVALID_ACTIVE_OWNERS,
            (decision as ResourceAdmissionDecision.NotAdmitted).reason
        )
    }

    @Test
    fun mismatchedExecutionAndOwnerStatesFailClosed() = runBlocking {
        insertProjection("mismatch", ResourceClaimOwnerState.PREPARING)
        database.resourceClaimDao().insertOwner(
            ResourceClaimOwnerEntity("mismatch", ResourceClaimOwnerState.UNKNOWN.name, claimCount = 1)
        )
        database.resourceClaimDao().insertClaims(
            listOf(
                ResourceClaimEntity(
                    executionId = "mismatch",
                    claimIndex = 0,
                    namespace = "termux.fs",
                    encodedSegments = "home",
                    accessMode = ResourceAccessMode.EXCLUSIVE_WRITE.name
                )
            )
        )

        val decision = repository.admit(request("new", claim("elsewhere")), 4)
        assertEquals(
            ResourceAdmissionReason.INVALID_ACTIVE_OWNERS,
            (decision as ResourceAdmissionDecision.NotAdmitted).reason
        )
    }

    @Test
    fun orphanExecutionProjectionFailsClosed() = runBlocking {
        insertProjection("orphan-projection", ResourceClaimOwnerState.UNKNOWN)

        val decision = repository.admit(request("new", claim("elsewhere")), 4)
        assertEquals(
            ResourceAdmissionReason.INVALID_ACTIVE_OWNERS,
            (decision as ResourceAdmissionDecision.NotAdmitted).reason
        )
    }

    private fun evidence(
        id: String,
        state: ResourceClaimOwnerState,
        source: TerminalEvidenceSource = TerminalEvidenceSource.CALLBACK,
        evidenceId: String = "$id-terminal",
        verifiedAt: Long = clock
    ) = VerifiedTerminalEvidence(
        executionId = id,
        terminalState = state,
        source = source,
        evidenceId = evidenceId,
        verifiedAtEpochMs = verifiedAt
    )

    @Test
    fun verifiedSuccessReleasesAllClaimsAndPreservesTerminalHistory() = runBlocking {
        val originalClaims = listOf(claim("home", "project"), claim("home", "cache"))
        assertTrue(
            repository.admit(request("success", *originalClaims.toTypedArray()), 2)
                is ResourceAdmissionDecision.Granted
        )
        assertTrue(repository.updateState("success", ResourceClaimOwnerState.DISPATCH_INTENT))
        assertTrue(repository.updateState("success", ResourceClaimOwnerState.DISPATCHED))

        assertTrue(repository.complete(evidence("success", ResourceClaimOwnerState.SUCCEEDED)))

        assertTrue(repository.loadOwners().isEmpty())
        val owner = database.resourceClaimDao().getOwner("success")!!
        val projection = database.resourceClaimDao().getExecutionProjection("success")!!
        assertEquals(ResourceClaimOwnerState.SUCCEEDED.name, owner.state)
        assertEquals(0, owner.claimCount)
        assertTrue(database.resourceClaimDao().getClaims("success").isEmpty())
        assertEquals(ResourceClaimOwnerState.SUCCEEDED.name, projection.state)
        assertEquals(clock, projection.updatedAtEpochMs)

        val replacement = repository.admit(
            request("replacement", claim("home", "project")),
            1
        )
        assertTrue(replacement is ResourceAdmissionDecision.Granted)
        assertEquals(listOf("replacement"), repository.loadOwners().map { it.executionId })
        assertEquals(ResourceClaimOwnerState.SUCCEEDED.name,
            database.resourceClaimDao().getExecutionProjection("success")!!.state)
    }

    @Test
    fun verifiedFailureAlsoReleasesTheCompleteClaimSet() = runBlocking {
        assertTrue(repository.admit(request("failed", claim("home", "project")), 2)
            is ResourceAdmissionDecision.Granted)
        assertTrue(repository.updateState("failed", ResourceClaimOwnerState.DISPATCH_INTENT))

        assertTrue(
            repository.complete(
                evidence(
                    "failed",
                    ResourceClaimOwnerState.FAILED,
                    source = TerminalEvidenceSource.RESULT_FILE
                )
            )
        )

        assertTrue(repository.loadOwners().isEmpty())
        assertEquals(
            ResourceClaimOwnerState.FAILED.name,
            database.resourceClaimDao().getExecutionProjection("failed")!!.state
        )
        assertEquals(0, database.resourceClaimDao().getOwner("failed")!!.claimCount)
    }

    @Test
    fun unknownRetainsClaimsUntilVerifiedEvidenceResolvesIt() = runBlocking {
        assertTrue(repository.admit(request("uncertain", claim("home", "project")), 3)
            is ResourceAdmissionDecision.Granted)
        assertTrue(repository.updateState("uncertain", ResourceClaimOwnerState.DISPATCH_INTENT))
        assertTrue(repository.updateState("uncertain", ResourceClaimOwnerState.UNKNOWN))

        val conflict = repository.admit(
            request("blocked", claim("home", "project")),
            3
        )
        assertEquals(
            ResourceAdmissionReason.RESOURCE_CONFLICT,
            (conflict as ResourceAdmissionDecision.NotAdmitted).reason
        )
        assertTrue(repository.admit(request("unrelated", claim("home", "other")), 3)
            is ResourceAdmissionDecision.Granted)

        assertTrue(
            repository.complete(
                evidence("uncertain", ResourceClaimOwnerState.SUCCEEDED,
                    source = TerminalEvidenceSource.RESULT_FILE)
            )
        )
        assertTrue(repository.admit(request("after-resolution", claim("home", "project")), 3)
            is ResourceAdmissionDecision.Granted)
        assertEquals(
            setOf("unrelated", "after-resolution"),
            repository.loadOwners().map { it.executionId }.toSet()
        )
    }

    @Test
    fun genericStateUpdateCannotCreateTerminalOutcomeOrReleaseClaims() = runBlocking {
        assertTrue(repository.admit(request("guarded", claim("home", "project")), 2)
            is ResourceAdmissionDecision.Granted)
        assertTrue(repository.updateState("guarded", ResourceClaimOwnerState.DISPATCH_INTENT))
        assertTrue(repository.updateState("guarded", ResourceClaimOwnerState.DISPATCHED))

        assertFalse(repository.updateState("guarded", ResourceClaimOwnerState.SUCCEEDED))
        assertFalse(repository.updateState("guarded", ResourceClaimOwnerState.FAILED))
        assertEquals(ResourceClaimOwnerState.DISPATCHED, repository.loadOwners().single().state)
        assertEquals(1, database.resourceClaimDao().getClaims("guarded").size)
    }

    @Test
    fun preparingExecutionCanBeRejectedBeforeDispatchAndReleaseAllClaimsAtomically() = runBlocking {
        val originalClaims = listOf(claim("home", "project"), claim("home", "cache"))
        assertTrue(
            repository.admit(request("not-started", *originalClaims.toTypedArray()), 2)
                is ResourceAdmissionDecision.Granted
        )

        assertTrue(repository.rejectBeforeDispatch("not-started"))
        assertTrue(repository.rejectBeforeDispatch("not-started"))

        val owner = database.resourceClaimDao().getOwner("not-started")!!
        val projection = database.resourceClaimDao().getExecutionProjection("not-started")!!
        assertEquals(ResourceClaimOwnerState.NOT_STARTED.name, owner.state)
        assertEquals(0, owner.claimCount)
        assertEquals(ResourceClaimOwnerState.NOT_STARTED.name, projection.state)
        assertEquals(clock, projection.updatedAtEpochMs)
        assertTrue(database.resourceClaimDao().getClaims("not-started").isEmpty())
        assertTrue(repository.loadOwners().isEmpty())

        assertFalse(repository.updateState("not-started", ResourceClaimOwnerState.DISPATCH_INTENT))
        assertFalse(repository.complete(evidence("not-started", ResourceClaimOwnerState.SUCCEEDED)))
        assertFalse(repository.complete(evidence("not-started", ResourceClaimOwnerState.NOT_STARTED)))

        val replacement = repository.admit(
            request("replacement-after-not-started", claim("home", "project")),
            1
        )
        assertTrue(replacement is ResourceAdmissionDecision.Granted)
        assertEquals(
            ResourceClaimOwnerState.NOT_STARTED.name,
            database.resourceClaimDao().getExecutionProjection("not-started")!!.state
        )
    }

    @Test
    fun preDispatchRejectionCannotReleaseClaimsAfterDispatchIntent() = runBlocking {
        val statesAfterDispatchIntent = listOf(
            ResourceClaimOwnerState.DISPATCH_INTENT,
            ResourceClaimOwnerState.DISPATCHED,
            ResourceClaimOwnerState.UNKNOWN
        )

        statesAfterDispatchIntent.forEachIndexed { index, expectedState ->
            val id = "post-dispatch-$index"
            assertTrue(repository.admit(request(id, claim("home", "resource-$index")), 4)
                is ResourceAdmissionDecision.Granted)
            assertTrue(repository.updateState(id, ResourceClaimOwnerState.DISPATCH_INTENT))
            if (expectedState == ResourceClaimOwnerState.DISPATCHED) {
                assertTrue(repository.updateState(id, ResourceClaimOwnerState.DISPATCHED))
            } else if (expectedState == ResourceClaimOwnerState.UNKNOWN) {
                assertTrue(repository.updateState(id, ResourceClaimOwnerState.UNKNOWN))
            }

            assertFalse(repository.rejectBeforeDispatch(id))
            val owner = repository.loadOwners().single { it.executionId == id }
            val projection = database.resourceClaimDao().getExecutionProjection(id)!!
            assertEquals(expectedState, owner.state)
            assertEquals(expectedState.name, projection.state)
            assertEquals(1, owner.claims.size)
            assertEquals(1, database.resourceClaimDao().getOwner(id)!!.claimCount)
            assertEquals(1, database.resourceClaimDao().getClaims(id).size)
        }
    }

    @Test
    fun failedPreDispatchProjectionUpdateRollsBackOwnerAndClaimRelease() = runBlocking {
        assertTrue(repository.admit(request("rollback-not-started", claim("home", "project")), 2)
            is ResourceAdmissionDecision.Granted)
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER reject_not_started_projection
            BEFORE UPDATE OF state ON experiment5_execution_projections
            WHEN NEW.state = 'NOT_STARTED'
            BEGIN
                SELECT RAISE(ABORT, 'test-only pre-dispatch projection failure');
            END
            """.trimIndent()
        )

        try {
            repository.rejectBeforeDispatch("rollback-not-started")
            fail("Expected the test trigger to abort the NOT_STARTED projection update")
        } catch (_: RuntimeException) {
            // Owner transition and claim deletion must roll back with the projection update.
        }

        val owner = repository.loadOwners().single()
        val projection = database.resourceClaimDao()
            .getExecutionProjection("rollback-not-started")!!
        assertEquals(ResourceClaimOwnerState.PREPARING, owner.state)
        assertEquals(ResourceClaimOwnerState.PREPARING.name, projection.state)
        assertEquals(1, database.resourceClaimDao().getOwner("rollback-not-started")!!.claimCount)
        assertEquals(1, database.resourceClaimDao().getClaims("rollback-not-started").size)
    }

    @Test
    fun preparingExecutionCannotBeCompletedByTerminalEvidence() = runBlocking {
        assertTrue(repository.admit(request("preparing", claim("home", "project")), 2)
            is ResourceAdmissionDecision.Granted)

        assertFalse(repository.complete(evidence("preparing", ResourceClaimOwnerState.SUCCEEDED)))

        assertEquals(ResourceClaimOwnerState.PREPARING, repository.loadOwners().single().state)
        assertEquals(1, database.resourceClaimDao().getClaims("preparing").size)
    }

    @Test
    fun malformedOrMismatchedTerminalEvidenceCannotReleaseClaims() = runBlocking {
        assertTrue(repository.admit(request("evidence-owner", claim("home", "project")), 2)
            is ResourceAdmissionDecision.Granted)
        assertTrue(repository.updateState("evidence-owner", ResourceClaimOwnerState.DISPATCH_INTENT))

        assertFalse(repository.complete(evidence("different-id", ResourceClaimOwnerState.SUCCEEDED)))
        assertFalse(repository.complete(evidence(
            "evidence-owner", ResourceClaimOwnerState.SUCCEEDED, evidenceId = "  "
        )))
        assertFalse(repository.complete(evidence(
            "evidence-owner", ResourceClaimOwnerState.SUCCEEDED, verifiedAt = 0L
        )))
        assertFalse(repository.complete(evidence(
            "evidence-owner", ResourceClaimOwnerState.UNKNOWN
        )))
        assertFalse(repository.complete(evidence(
            "evidence-owner", ResourceClaimOwnerState.SUCCEEDED, evidenceId = "bad\u0001id"
        )))

        assertEquals(ResourceClaimOwnerState.DISPATCH_INTENT, repository.loadOwners().single().state)
        assertEquals(1, database.resourceClaimDao().getClaims("evidence-owner").size)
    }

    @Test
    fun repeatedSameOutcomeIsIdempotentButConflictingOutcomeCannotOverwriteIt() = runBlocking {
        assertTrue(repository.admit(request("duplicate", claim("home", "project")), 2)
            is ResourceAdmissionDecision.Granted)
        assertTrue(repository.updateState("duplicate", ResourceClaimOwnerState.DISPATCH_INTENT))
        assertTrue(repository.updateState("duplicate", ResourceClaimOwnerState.DISPATCHED))

        assertTrue(repository.complete(evidence("duplicate", ResourceClaimOwnerState.SUCCEEDED)))
        assertTrue(repository.complete(evidence(
            "duplicate",
            ResourceClaimOwnerState.SUCCEEDED,
            source = TerminalEvidenceSource.RESULT_FILE,
            evidenceId = "second-authoritative-record"
        )))
        assertFalse(repository.complete(evidence("duplicate", ResourceClaimOwnerState.FAILED)))

        assertEquals(ResourceClaimOwnerState.SUCCEEDED.name,
            database.resourceClaimDao().getExecutionProjection("duplicate")!!.state)
        assertEquals(0, database.resourceClaimDao().getOwner("duplicate")!!.claimCount)
        assertTrue(database.resourceClaimDao().getClaims("duplicate").isEmpty())
    }

    @Test
    fun terminalUpdateFailureRollsBackOwnerAndClaimRelease() = runBlocking {
        assertTrue(repository.admit(request("rollback-terminal", claim("home", "project")), 2)
            is ResourceAdmissionDecision.Granted)
        assertTrue(repository.updateState("rollback-terminal", ResourceClaimOwnerState.DISPATCH_INTENT))
        assertTrue(repository.updateState("rollback-terminal", ResourceClaimOwnerState.DISPATCHED))
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER reject_terminal_projection
            BEFORE UPDATE OF state ON experiment5_execution_projections
            WHEN NEW.state = 'SUCCEEDED'
            BEGIN
                SELECT RAISE(ABORT, 'test-only terminal projection failure');
            END
            """.trimIndent()
        )

        try {
            repository.complete(evidence("rollback-terminal", ResourceClaimOwnerState.SUCCEEDED))
            fail("Expected the test trigger to abort the terminal projection update")
        } catch (_: RuntimeException) {
            // The owner update and claim deletion must roll back with the projection update.
        }

        assertEquals(ResourceClaimOwnerState.DISPATCHED, repository.loadOwners().single().state)
        assertEquals(1, database.resourceClaimDao().getOwner("rollback-terminal")!!.claimCount)
        assertEquals(1, database.resourceClaimDao().getClaims("rollback-terminal").size)
        assertEquals(ResourceClaimOwnerState.DISPATCHED.name,
            database.resourceClaimDao().getExecutionProjection("rollback-terminal")!!.state)
    }

    @Test
    fun malformedTerminalOwnerWithClaimsFailsClosed() = runBlocking {
        insertProjection("bad-terminal", ResourceClaimOwnerState.SUCCEEDED)
        database.resourceClaimDao().insertOwner(
            ResourceClaimOwnerEntity("bad-terminal", ResourceClaimOwnerState.SUCCEEDED.name, claimCount = 1)
        )
        database.resourceClaimDao().insertClaims(
            listOf(
                ResourceClaimEntity(
                    executionId = "bad-terminal",
                    claimIndex = 0,
                    namespace = "termux.fs",
                    encodedSegments = "home",
                    accessMode = ResourceAccessMode.EXCLUSIVE_WRITE.name
                )
            )
        )

        val decision = repository.admit(request("new-owner", claim("elsewhere")), 3)
        assertEquals(
            ResourceAdmissionReason.INVALID_ACTIVE_OWNERS,
            (decision as ResourceAdmissionDecision.NotAdmitted).reason
        )
    }

    @Test
    fun terminalExecutionIdCannotBeReusedAndEraseItsHistory() = runBlocking {
        assertTrue(repository.admit(request("reused-id", claim("home", "first")), 2)
            is ResourceAdmissionDecision.Granted)
        assertTrue(repository.updateState("reused-id", ResourceClaimOwnerState.DISPATCH_INTENT))
        assertTrue(repository.updateState("reused-id", ResourceClaimOwnerState.DISPATCHED))
        assertTrue(repository.complete(evidence("reused-id", ResourceClaimOwnerState.SUCCEEDED)))

        val duplicateId = repository.admit(
            request("reused-id", claim("home", "second")),
            2
        )

        assertEquals(
            ResourceAdmissionReason.EXECUTION_ALREADY_OWNED,
            (duplicateId as ResourceAdmissionDecision.NotAdmitted).reason
        )
        assertEquals(ResourceClaimOwnerState.SUCCEEDED.name,
            database.resourceClaimDao().getExecutionProjection("reused-id")!!.state)
        assertTrue(database.resourceClaimDao().getClaims("reused-id").isEmpty())
    }

}
