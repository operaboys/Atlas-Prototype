package org.atlas.prototype.infrastructure

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import org.atlas.prototype.domain.files.*
import org.atlas.prototype.infrastructure.persistence.*
import org.atlas.prototype.infrastructure.termux.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class G2RuntimeTestApplication : Application()

@RunWith(RobolectricTestRunner::class)
@Config(application = G2RuntimeTestApplication::class, sdk = [35])
class G2RuntimeGraphTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private var database: AtlasG2ExecutionDatabase? = null
    private var graph: G2RuntimeGraph? = null
    private val resultDirectories = FakeResultDirectories()
    private val transport = RecordingTransport()

    @After
    fun tearDown() {
        graph?.close()
        G2AndroidCallbackReceiverRegistry.dispatcherFactory = null
    }

    @Test
    fun startupCompletesIsolatedRecoveryBeforePublishingCallbackDispatcher() {
        val prepared = DirectoryExecution(
            executionId = ExecutionId("g2-runtime-not-started-001"),
            request = DirectoryExecutionRequestSnapshot(
                parentReferenceId = G2TermuxProtocol.FIXTURE_REFERENCE_ID,
                parentKind = LocationKind.TERMUX_PATH,
                parentProvenance = ContextProvenance.EXPLICIT_SELECTION,
                directoryName = "startup-child",
                conflictPolicy = ConflictPolicy.CREATE_ONLY
            )
        )
        val runtime = createGraph(seed = prepared)
        awaitReady(runtime)

        assertEquals(G2RuntimePhase.READY, runtime.status.phase)
        assertEquals(1, runtime.status.recovery?.notStarted)
        assertNotNull(G2AndroidCallbackReceiverRegistry.dispatcherFactory)
        assertFalse("The active database must not be opened by G2 runtime.", context.getDatabasePath("atlas-executions.db").exists())
        assertEquals("atlas-g2-executions.db", AtlasG2ExecutionDatabase.DATABASE_NAME)
        assertEquals(0, transport.dispatchCount)
    }

    @Test
    fun callbackCannotAdvanceToAnotherTermuxPhaseDuringC2C() {
        val runtime = createGraph()
        awaitReady(runtime)
        val store = RoomG2DirectoryExecutionRepository(requireNotNull(database))
        val id = "g2-runtime-execution-0001"
        val parent = ParentLocationRef(
            G2TermuxProtocol.FIXTURE_REFERENCE_ID,
            LocationKind.TERMUX_PATH,
            ContextProvenance.EXPLICIT_SELECTION
        )
        assertTrue(store.insertIfAbsent(
            DirectoryExecution(
                executionId = ExecutionId(id),
                request = DirectoryExecutionRequestSnapshot(
                    parent.referenceId,
                    parent.kind,
                    parent.provenance,
                    "callback-child",
                    ConflictPolicy.CREATE_ONLY
                )
            )
        ))
        val intent = G2PhaseDispatchIntent(
            id,
            G2TermuxProtocol.PARENT_PREFLIGHT,
            "result-runtime-0001",
            G2TermuxProtocol.CALLBACK_ACTION,
            1_000L
        )
        assertEquals(G2PhaseIntentRegistration.REGISTERED, store.recordPhaseDispatchIntent(intent))
        resultDirectories.marker = marker(intent, "PARENT_READY", 0)

        val dispatcherFactory = requireNotNull(G2AndroidCallbackReceiverRegistry.dispatcherFactory)
        val disposition = dispatcherFactory(context).dispatch(
            G2TermuxCallbackEnvelope(
                G2TermuxProtocol.CALLBACK_ACTION,
                id,
                intent.phase,
                intent.resultDirectoryId
            )
        )

        assertEquals(G2CallbackDisposition.ADVANCEMENT_BLOCKED, disposition)
        assertEquals(DirectoryExecutionStatus.UNKNOWN, store.get(ExecutionId(id))?.status)
        assertEquals(
            G2PhaseResolution.ALREADY_RESOLVED,
            store.markPhaseResolved(id, intent.phase, intent.resultDirectoryId, 2_000L)
        )
        assertEquals(0, transport.dispatchCount)
    }

    @Test
    fun parentPreflightOnlyDispatchesExactlyOnePhaseAndNeverCreate() {
        val runtime = createGraph()
        awaitReady(runtime)
        val report = runtime.runParentPreflightOnly()

        assertEquals(G2ParentPreflightPhase.DISPATCHED, report.phase)
        assertEquals(1, report.parentPreflightDispatches)
        assertEquals(0, report.createDispatches)
        assertEquals(0, report.verifyDispatches)
        assertEquals(1, transport.dispatchCount)
        assertEquals(listOf(G2TermuxProtocol.PARENT_PREFLIGHT), transport.commands.map { it.phase })

        val store = RoomG2DirectoryExecutionRepository(requireNotNull(database))
        val id = requireNotNull(report.executionId)
        val intent = requireNotNull(store.getExpectedPhase(id))
        assertEquals(G2TermuxProtocol.PARENT_PREFLIGHT, intent.phase)
        val request = requireNotNull(store.get(ExecutionId(id))?.request)
        resultDirectories.marker = marker(intent, "PARENT_READY", 0, request.directoryName)

        val dispatcherFactory = requireNotNull(G2AndroidCallbackReceiverRegistry.dispatcherFactory)
        val disposition = dispatcherFactory(context).dispatch(
            G2TermuxCallbackEnvelope(
                G2TermuxProtocol.CALLBACK_ACTION, id, intent.phase, intent.resultDirectoryId
            )
        )

        assertEquals(G2CallbackDisposition.ADVANCEMENT_BLOCKED, disposition)
        assertEquals(G2ParentPreflightPhase.READY, runtime.parentPreflightStatus.phase)
        assertEquals(1, runtime.parentPreflightStatus.parentPreflightDispatches)
        assertEquals(0, runtime.parentPreflightStatus.createDispatches)
        assertEquals(DirectoryExecutionStatus.UNKNOWN, store.get(ExecutionId(id))?.status)
        assertEquals(
            G2PhaseResolution.ALREADY_RESOLVED,
            store.markPhaseResolved(id, intent.phase, intent.resultDirectoryId, 2_000L)
        )
        assertEquals(listOf(G2TermuxProtocol.PARENT_PREFLIGHT), transport.commands.map { it.phase })
    }
    private fun createGraph(seed: DirectoryExecution? = null): G2RuntimeGraph {
        val runtime = G2RuntimeGraph(
            context = context,
            databaseFactory = { appContext ->
                Room.inMemoryDatabaseBuilder(
                    appContext,
                    AtlasG2ExecutionDatabase::class.java
                ).allowMainThreadQueries().build().also { db ->
                    database = db
                    if (seed != null) {
                        assertTrue(RoomG2DirectoryExecutionRepository(db).insertIfAbsent(seed))
                    }
                }
            },
            resultDirectoriesFactory = { G2RuntimeResultDirectories(resultDirectories, resultDirectories) },
            transportFactory = { transport }
        )
        graph = runtime
        runtime.start()
        return runtime
    }

    private fun awaitReady(runtime: G2RuntimeGraph) {
        val latch = CountDownLatch(1)
        val subscription = runtime.observe { status ->
            if (status.phase == G2RuntimePhase.READY || status.phase == G2RuntimePhase.FAILED) {
                latch.countDown()
            }
        }
        try {
            assertTrue("G2 runtime did not finish initialization.", latch.await(5, TimeUnit.SECONDS))
            assertEquals(G2RuntimePhase.READY, runtime.status.phase)
        } finally {
            subscription.close()
        }
    }

    private fun marker(
        intent: G2PhaseDispatchIntent,
        status: String,
        exitCode: Int,
        targetName: String = "callback-child"
    ): String =
        listOf(
            G2TermuxProtocol.MARKER_VERSION,
            "executionId=${intent.executionId}",
            "phase=${intent.phase}",
            "resultDirectoryId=${intent.resultDirectoryId}",
            "actionType=${G2TermuxProtocol.ACTION_TYPE}",
            "exitCode=$exitCode",
            "status=$status",
            "parentPath=${G2TermuxProtocol.FIXTURE_PARENT_PATH}",
            "targetPath=${G2TermuxProtocol.FIXTURE_PARENT_PATH}/$targetName",
            "targetType="
        ).joinToString("\n")

    private class FakeResultDirectories : G2ResultDirectoryAllocator, G2ResultDirectoryAccess {
        @Volatile var marker: String? = null

        override fun allocate(executionId: String, phase: String): G2ResultDirectory? =
            G2ResultDirectory("result-runtime-0001", G2TermuxProtocol.RESULTS_ROOT_PATH + "/result-runtime-0001")

        override fun readExact(resultDirectoryId: String): Map<String, String>? =
            marker?.let { mapOf(G2TermuxProtocol.MARKER_FILE to it) }
    }

    private class RecordingTransport : G2TermuxCommandTransport {
        var dispatchCount = 0
        val commands = mutableListOf<G2TermuxCommand>()

        override fun prepare(command: G2TermuxCommand): G2TermuxTransportPreparation =
            G2TermuxTransportPreparation.Ready

        override fun dispatch(command: G2TermuxCommand): G2TermuxTransportReceipt {
            dispatchCount++
            commands += command
            return G2TermuxTransportReceipt.ACCEPTED
        }
    }
}
