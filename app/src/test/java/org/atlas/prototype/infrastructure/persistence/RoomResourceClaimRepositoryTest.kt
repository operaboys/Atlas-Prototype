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

    private fun open(name: String = ":memory:") {
        database = Room.databaseBuilder(
            context,
            Experiment5ResourceClaimDatabase::class.java,
            name
        ).allowMainThreadQueries().build()
        repository = RoomResourceClaimRepository(database)
    }

    private fun claim(
        vararg segments: String,
        namespace: String = "termux.fs",
        mode: ResourceAccessMode = ResourceAccessMode.EXCLUSIVE_WRITE
    ) = ResourceClaim(ResourceKey(namespace, segments.toList()), mode)

    private fun request(id: String, vararg claims: ResourceClaim) =
        ResourceAdmissionRequest(id, claims.toList())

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
    fun admissionPersistsTheWholeClaimSetAndSurvivesDatabaseReopen() = runBlocking {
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

        database.close()
        open(name)

        val restored = repository.loadOwners()
        assertEquals(1, restored.size)
        assertEquals(
            ResourceClaimOwner("execution-1", ResourceClaimOwnerState.PREPARING, beforeRestart.claims),
            restored.single()
        )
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
    fun stateUpdatesPreserveClaimsIncludingUnknownOwnership() = runBlocking {
        assertTrue(repository.admit(request("owner", claim("home", "project")), 4) is ResourceAdmissionDecision.Granted)

        listOf(
            ResourceClaimOwnerState.DISPATCH_INTENT,
            ResourceClaimOwnerState.DISPATCHED,
            ResourceClaimOwnerState.UNKNOWN
        ).forEach { state ->
            assertTrue(repository.updateState("owner", state))
            val restored = repository.loadOwners().single()
            assertEquals(state, restored.state)
            assertEquals(listOf(claim("home", "project")), restored.claims)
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
    }

    @Test
    fun failedClaimBatchRollsBackOwnerAndAllEarlierClaimRows() = runBlocking {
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
            // Expected: the enclosing Room transaction must roll back owner + first claim.
        }

        assertTrue(repository.loadOwners().isEmpty())
    }

    @Test
    fun malformedPersistedOwnerSnapshotFailsClosed() = runBlocking {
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
}
