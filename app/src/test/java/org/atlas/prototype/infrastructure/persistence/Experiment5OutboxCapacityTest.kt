package org.atlas.prototype.infrastructure.persistence

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.atlas.prototype.TermuxResultFileInspectionParser
import org.atlas.prototype.observability.codec.AtlasEventCodec
import org.atlas.prototype.observability.producer.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.charset.StandardCharsets
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Experiment5OutboxCapacityTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val databaseName = "experiment5-outbox-capacity-disposable.db"
    private lateinit var database: Experiment5ExecutionDatabase
    private lateinit var repository: RoomExperiment5ExecutionRepository

    @Before fun setUp() {
        context.deleteDatabase(databaseName)
        openDatabase()
    }

    private fun openDatabase() {
        database = Room.databaseBuilder(
            context,
            Experiment5ExecutionDatabase::class.java,
            databaseName
        ).allowMainThreadQueries().build()
        repository = RoomExperiment5ExecutionRepository(database)
    }

    @After fun tearDown() {
        if (::database.isInitialized && database.isOpen) database.close()
        context.deleteDatabase(databaseName)
    }

    private fun seedOutbox(count: Int, encodedEvent: String = "fixture") {
        val dao = database.executionOutboxDao()
        repeat(count) { index ->
            dao.insert(
                ExecutionOutboxEntity(
                    eventId = "seed-event-$index",
                    executionId = "seed-execution-$index",
                    sequence = 1L,
                    occurredAtEpochMs = 1L,
                    createdAtEpochMs = 1L,
                    encodedEvent = encodedEvent
                )
            )
        }
    }

    @Test fun deliveryQueryReturnsOnlyDueStreamHeadsAndBlockedHeadHoldsLaterRows() {
        val dao = database.executionOutboxDao()
        dao.insert(
            ExecutionOutboxEntity(
                eventId = "stream-a-1",
                executionId = "stream-a",
                sequence = 1L,
                occurredAtEpochMs = 1L,
                createdAtEpochMs = 1L,
                encodedEvent = "a1"
            )
        )
        dao.insert(
            ExecutionOutboxEntity(
                eventId = "stream-a-2",
                executionId = "stream-a",
                sequence = 2L,
                occurredAtEpochMs = 2L,
                createdAtEpochMs = 2L,
                encodedEvent = "a2"
            )
        )
        dao.insert(
            ExecutionOutboxEntity(
                eventId = "stream-b-1",
                executionId = "stream-b",
                sequence = 1L,
                occurredAtEpochMs = 1L,
                createdAtEpochMs = 1L,
                encodedEvent = "b1",
                nextAttemptAtEpochMs = 500L
            )
        )

        assertEquals(
            listOf("stream-a-1"),
            dao.getNextDeliverable(nowEpochMs = 100L, limit = 10).map { it.eventId }
        )
        assertEquals(
            1,
            dao.markBlocked("stream-a-1", "TEST_PERMANENT_FAILURE", 100L)
        )
        assertTrue(dao.getNextDeliverable(nowEpochMs = 100L, limit = 10).isEmpty())
        assertEquals(
            listOf("stream-b-1"),
            dao.getNextDeliverable(nowEpochMs = 500L, limit = 10).map { it.eventId }
        )
    }

    @Test fun exactReservedRowBoundaryAllowsNewExecution() = runBlocking {
        seedOutbox(RoomExperiment5ExecutionRepository.MAX_OUTBOX_ROWS -
            RoomExperiment5ExecutionRepository.RESERVED_ROWS)

        val id = UUID.randomUUID()
        val initial = Experiment5ExecutionTransitionReducer(nowEpochMs = { 5_000L }).initial(id)
        val result = repository.create(initial.execution, initial.event)

        assertTrue(result is Experiment5ExecutionCommitResult.Committed)
        assertEquals(251, database.executionOutboxDao().countAll())
        assertEquals(initial.execution, database.experiment5ExecutionDao().get(id.toString()))
    }

    @Test fun oneRowBeyondReservedBoundaryFailsBeforeDispatchAndWritesNothing() = runBlocking {
        seedOutbox(RoomExperiment5ExecutionRepository.MAX_OUTBOX_ROWS -
            RoomExperiment5ExecutionRepository.RESERVED_ROWS + 1)

        val gate = Experiment5DurableDispatchGate(
            repository,
            Experiment5ExecutionTransitionReducer(nowEpochMs = { 5_000L })
        )
        val id = UUID.randomUUID()
        var dispatchCalled = false
        val admission = gate.beginPreparing(id)
        assertEquals(
            Experiment5ExecutionCommitResult.Rejected(
                Experiment5ExecutionCommitRejection.OUTBOX_CAPACITY_EXHAUSTED
            ),
            admission
        )

        // The coordinator must stop at failed durable admission; no dispatch is attempted.
        val dispatch = if (admission is Experiment5ExecutionCommitResult.Committed) {
            gate.dispatch(id) {
                dispatchCalled = true
                Experiment5DispatchResult.Accepted
            }
        } else {
            null
        }

        assertNull(dispatch)
        assertFalse(dispatchCalled)
        assertNull(database.experiment5ExecutionDao().get(id.toString()))
        assertEquals(251, database.executionOutboxDao().countAll())
    }

    @Test fun exactReservedByteBoundaryAllowsNewExecution() = runBlocking {
        val seedBytes = (
            RoomExperiment5ExecutionRepository.MAX_OUTBOX_BYTES -
                RoomExperiment5ExecutionRepository.RESERVED_BYTES
            ).toInt()
        seedOutbox(1, "x".repeat(seedBytes))

        val id = UUID.randomUUID()
        val initial = Experiment5ExecutionTransitionReducer(nowEpochMs = { 5_000L }).initial(id)
        val result = repository.create(initial.execution, initial.event)

        assertTrue(result is Experiment5ExecutionCommitResult.Committed)
        assertTrue(database.executionOutboxDao().totalEncodedBytes() <=
            RoomExperiment5ExecutionRepository.MAX_OUTBOX_BYTES)
    }

    @Test fun oneByteBeyondReservedBudgetIsRejectedWithoutProjection() = runBlocking {
        val seedBytes = (
            RoomExperiment5ExecutionRepository.MAX_OUTBOX_BYTES -
                RoomExperiment5ExecutionRepository.RESERVED_BYTES
            ).toInt() + 1
        seedOutbox(1, "x".repeat(seedBytes))

        val id = UUID.randomUUID()
        val initial = Experiment5ExecutionTransitionReducer(nowEpochMs = { 5_000L }).initial(id)
        val result = repository.create(initial.execution, initial.event)

        assertEquals(
            Experiment5ExecutionCommitResult.Rejected(
                Experiment5ExecutionCommitRejection.OUTBOX_CAPACITY_EXHAUSTED
            ),
            result
        )
        assertNull(database.experiment5ExecutionDao().get(id.toString()))
    }

    @Test fun unresolvedExecutionAdmissionIsEnforcedInsideDedicatedDatabase() = runBlocking {
        val reducer = Experiment5ExecutionTransitionReducer(nowEpochMs = { 5_000L })
        val firstId = UUID.randomUUID()
        val first = reducer.initial(firstId)
        assertTrue(repository.create(first.execution, first.event) is Experiment5ExecutionCommitResult.Committed)

        val secondId = UUID.randomUUID()
        val second = reducer.initial(secondId)
        assertEquals(
            Experiment5ExecutionCommitResult.Rejected(
                Experiment5ExecutionCommitRejection.EXECUTION_ALREADY_ACTIVE
            ),
            repository.create(second.execution, second.event)
        )
        assertNull(database.experiment5ExecutionDao().get(secondId.toString()))
    }

    @Test fun daoCountsUtf8PayloadBytesRatherThanCharacterCount() {
        val text = "سلام"
        seedOutbox(1, text)
        assertEquals(
            text.toByteArray(StandardCharsets.UTF_8).size.toLong(),
            database.executionOutboxDao().totalEncodedBytes()
        )
        assertTrue(text.length < text.toByteArray(StandardCharsets.UTF_8).size)
    }

    @Test fun sixRevisionLifecycleSurvivesDatabaseReopenAndFitsReservation() = runBlocking {
        val id = UUID.randomUUID()
        val reducer = Experiment5ExecutionTransitionReducer(nowEpochMs = { 5_000L })
        val gate = Experiment5DurableDispatchGate(repository, reducer)
        val preparing = gate.beginPreparing(id)
        assertTrue(preparing is Experiment5ExecutionCommitResult.Committed)
        assertEquals(
            Experiment5ExecutionState.PREPARING.name,
            database.experiment5ExecutionDao().get(id.toString())?.state
        )
        assertEquals(
            listOf(1L),
            database.executionOutboxDao().getForExecution(id.toString()).map { it.sequence }
        )

        val dispatch = gate.dispatch(id) { Experiment5DispatchResult.Accepted }
        assertTrue(dispatch is Experiment5DurableDispatchResult.Completed)
        assertEquals(3L, (dispatch as Experiment5DurableDispatchResult.Completed).execution.revision)

        database.close()
        openDatabase()
        var current = (repository.get(id.toString()) as Experiment5ExecutionReadResult.Found).execution
        val timeout = reducer.timedOut(current, timeoutMs = 30_000L)!!
        assertTrue(repository.transition(current.revision, timeout.execution, timeout.event)
            is Experiment5ExecutionCommitResult.Committed)

        database.close()
        openDatabase()
        current = (repository.get(id.toString()) as Experiment5ExecutionReadResult.Found).execution
        val callback = reducer.callbackReceived(current, exitCode = null)!!
        assertTrue(repository.transition(current.revision, callback.execution, callback.event)
            is Experiment5ExecutionCommitResult.Committed)

        current = (repository.get(id.toString()) as Experiment5ExecutionReadResult.Found).execution
        val inspection = TermuxResultFileInspectionParser.inspect(
            completionMarkerPresent = true,
            stdout = "completed",
            stderr = null,
            errmsg = null,
            exitCodeText = "0"
        )
        val terminal = reducer.resultFileRecovered(current, inspection)!!
        assertTrue(repository.transition(current.revision, terminal.execution, terminal.event)
            is Experiment5ExecutionCommitResult.Committed)

        val rows = database.executionOutboxDao().getForExecution(id.toString())
        assertEquals((1L..6L).toList(), rows.map { it.sequence })
        assertEquals(Experiment5ExecutionState.SUCCEEDED.name,
            database.experiment5ExecutionDao().get(id.toString())?.state)
        assertTrue(rows.all {
            it.encodedEvent.toByteArray(StandardCharsets.UTF_8).size <=
                RoomExperiment5ExecutionRepository.MAX_ENCODED_EVENT_BYTES
        })
        rows.forEach { row ->
            assertTrue(row.encodedEvent.isNotBlank())
            assertTrue(AtlasEventCodec.decode(row.encodedEvent) is org.atlas.prototype.observability.codec.DecodeResult.Accepted)
        }
    }
}
