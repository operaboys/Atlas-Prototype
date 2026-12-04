package org.atlas.prototype.infrastructure.persistence

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.atlas.prototype.observability.model.*
import org.atlas.prototype.observability.producer.Experiment5DispatchResult
import org.atlas.prototype.observability.producer.Experiment5DurableDispatchGate
import org.atlas.prototype.observability.producer.Experiment5DurableDispatchResult
import org.atlas.prototype.observability.producer.Experiment5DurableObservationResult
import org.atlas.prototype.observability.producer.Experiment5ExecutionTransitionReducer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

class Experiment5RepositoryTestApplication : Application()

@RunWith(RobolectricTestRunner::class)
@Config(application = Experiment5RepositoryTestApplication::class, sdk = [35])
class RoomExperiment5ExecutionRepositoryTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private val databaseName = "experiment5-transaction-repository-disposable.db"
    private lateinit var database: Experiment5ExecutionDatabase
    private lateinit var repository: RoomExperiment5ExecutionRepository

    @Before
    fun setUp() {
        context.deleteDatabase(databaseName)
        database = Room.databaseBuilder(
            context,
            Experiment5ExecutionDatabase::class.java,
            databaseName
        ).allowMainThreadQueries().build()
        repository = RoomExperiment5ExecutionRepository(database)
    }

    @After
    fun tearDown() {
        database.close()
        context.deleteDatabase(databaseName)
    }

    @Test
    fun createAndTransitionCommitProjectionAndMatchingImmutableOutboxRowsTogether() = runBlocking {
        val executionId = UUID.randomUUID()
        val firstEvent = event(executionId, UUID.randomUUID(), 1_000L, phase = EventPhase.REQUESTED, executionPhase = ExecutionPhase.PREPARING)
        val first = entity(executionId, revision = 1L, state = Experiment5ExecutionState.PREPARING)

        val created = repository.create(first, firstEvent)
        assertTrue(created is Experiment5ExecutionCommitResult.Committed)
        val firstOutbox = (created as Experiment5ExecutionCommitResult.Committed).outboxEvent
        assertEquals(first, database.experiment5ExecutionDao().get(executionId.toString()))
        assertEquals(firstEvent.eventId.toString(), firstOutbox.eventId)
        assertEquals(1L, firstOutbox.sequence)
        assertEquals(executionId.toString(), firstOutbox.executionId)
        assertEquals(firstEvent.eventId, decodeEventId(firstOutbox.encodedEvent))

        val secondEvent = event(executionId, UUID.randomUUID(), 2_000L, phase = EventPhase.DISPATCHING, executionPhase = ExecutionPhase.DISPATCHING)
        val second = entity(
            executionId,
            revision = 2L,
            state = Experiment5ExecutionState.DISPATCH_INTENT,
            updatedAt = 2_000L
        )
        val transitioned = repository.transition(1L, second, secondEvent)
        assertTrue(transitioned is Experiment5ExecutionCommitResult.Committed)
        val secondOutbox = (transitioned as Experiment5ExecutionCommitResult.Committed).outboxEvent
        assertEquals(second, database.experiment5ExecutionDao().get(executionId.toString()))
        assertEquals(2L, secondOutbox.sequence)
        assertEquals(secondEvent.eventId.toString(), secondOutbox.eventId)
        assertEquals(listOf(1L, 2L), database.executionOutboxDao()
            .getForExecution(executionId.toString()).map { it.sequence })
    }

    @Test
    fun outboxSequenceRemainsMonotonicAfterEarlierRowsAreAcknowledged() = runBlocking {
        val executionId = UUID.randomUUID()
        val first = repository.create(
            entity(executionId, 1L, Experiment5ExecutionState.PREPARING),
            event(executionId, UUID.randomUUID(), 1_000L, phase = EventPhase.REQUESTED, executionPhase = ExecutionPhase.PREPARING)
        ) as Experiment5ExecutionCommitResult.Committed

        assertEquals(1, database.executionOutboxDao().acknowledge(first.outboxEvent.eventId))
        assertTrue(database.executionOutboxDao().getForExecution(executionId.toString()).isEmpty())

        val second = repository.transition(
            expectedRevision = 1L,
            nextExecution = entity(
                executionId, 2L, Experiment5ExecutionState.DISPATCH_INTENT, updatedAt = 2_000L
            ),
            event = event(executionId, UUID.randomUUID(), 2_000L, phase = EventPhase.DISPATCHING, executionPhase = ExecutionPhase.DISPATCHING)
        ) as Experiment5ExecutionCommitResult.Committed

        assertEquals(2L, second.outboxEvent.sequence)
    }

    @Test
    fun outboxInsertConstraintFailureRollsBackProjectionUpdate() = runBlocking {
        val executionId = UUID.randomUUID()
        val current = entity(executionId, 1L, Experiment5ExecutionState.PREPARING)
        database.experiment5ExecutionDao().insert(current)

        // Occupy the unique (executionId, sequence=2) key with a different event ID.
        val conflictingOutbox = ExecutionOutboxEntity(
            eventId = UUID.randomUUID().toString(),
            executionId = executionId.toString(),
            sequence = 2L,
            occurredAtEpochMs = 1_500L,
            createdAtEpochMs = 1_500L,
            encodedEvent = "fixture-conflict"
        )
        database.executionOutboxDao().insert(conflictingOutbox)

        val next = entity(
            executionId,
            revision = 2L,
            state = Experiment5ExecutionState.DISPATCH_INTENT,
            updatedAt = 2_000L
        )
        val attemptedEvent = event(executionId, UUID.randomUUID(), 2_000L, phase = EventPhase.DISPATCHING, executionPhase = ExecutionPhase.DISPATCHING)
        val result = repository.transition(1L, next, attemptedEvent)

        assertEquals(Experiment5ExecutionCommitResult.Failed, result)
        assertEquals(current, database.experiment5ExecutionDao().get(executionId.toString()))
        assertNull(database.executionOutboxDao().get(attemptedEvent.eventId.toString()))
        assertEquals(conflictingOutbox, database.executionOutboxDao().get(conflictingOutbox.eventId))
    }

    @Test
    fun staleRevisionReturnsConflictWithoutChangingProjectionOrAppendingOutbox() = runBlocking {
        val executionId = UUID.randomUUID()
        val current = entity(executionId, 2L, Experiment5ExecutionState.DISPATCHED, updatedAt = 2_000L)
        database.experiment5ExecutionDao().insert(current)

        val attemptedEvent = event(executionId, UUID.randomUUID(), 3_000L, eventType = EventType.EXECUTION_COMPLETED, phase = EventPhase.COMPLETED, outcome = EventOutcome.SUCCESS, executionPhase = ExecutionPhase.TERMINAL, dispatchState = DispatchState.ACKNOWLEDGED, exitCode = 0)
        val result = repository.transition(
            expectedRevision = 1L,
            nextExecution = entity(
                executionId, 2L, Experiment5ExecutionState.SUCCEEDED, updatedAt = 3_000L
            ),
            event = attemptedEvent
        )

        assertEquals(Experiment5ExecutionCommitResult.Conflict, result)
        assertEquals(current, database.experiment5ExecutionDao().get(executionId.toString()))
        assertEquals(0, database.executionOutboxDao().countAll())
    }

    @Test
    fun eventForAnotherExecutionIsRejectedBeforeAnyDatabaseWrite() = runBlocking {
        val executionId = UUID.randomUUID()
        val otherExecutionId = UUID.randomUUID()
        val result = repository.create(
            entity(executionId, 1L, Experiment5ExecutionState.PREPARING),
            event(otherExecutionId, UUID.randomUUID(), 1_000L, phase = EventPhase.REQUESTED, executionPhase = ExecutionPhase.PREPARING)
        )

        assertEquals(
            Experiment5ExecutionCommitResult.Rejected(
                Experiment5ExecutionCommitRejection.EVENT_EXECUTION_MISMATCH
            ),
            result
        )
        assertNull(database.experiment5ExecutionDao().get(executionId.toString()))
        assertEquals(0, database.executionOutboxDao().countAll())
    }

    @Test
    fun invalidInitialRevisionIsRejectedWithoutDatabaseWrite() = runBlocking {
        val executionId = UUID.randomUUID()
        val result = repository.create(
            entity(executionId, 2L, Experiment5ExecutionState.PREPARING),
            event(executionId, UUID.randomUUID(), 1_000L, phase = EventPhase.REQUESTED, executionPhase = ExecutionPhase.PREPARING)
        )

        assertEquals(
            Experiment5ExecutionCommitResult.Rejected(
                Experiment5ExecutionCommitRejection.INVALID_REVISION
            ),
            result
        )
        assertNull(database.experiment5ExecutionDao().get(executionId.toString()))
        assertEquals(0, database.executionOutboxDao().countAll())
    }

    @Test
    fun illegalTransitionIsRejectedWithoutDatabaseWrites() = runBlocking {
        val executionId = UUID.randomUUID()
        val current = entity(executionId, 1L, Experiment5ExecutionState.PREPARING)
        database.experiment5ExecutionDao().insert(current)
        val next = entity(
            executionId, 2L, Experiment5ExecutionState.DISPATCHED, updatedAt = 2_000L
        )
        val result = repository.transition(
            1L,
            next,
            event(
                executionId, UUID.randomUUID(), 2_000L,
                eventType = EventType.EXECUTION_DISPATCHED,
                phase = EventPhase.ACCEPTED,
                executionPhase = ExecutionPhase.DISPATCHING,
                dispatchState = DispatchState.DISPATCHED
            )
        )

        assertEquals(
            Experiment5ExecutionCommitResult.Rejected(
                Experiment5ExecutionCommitRejection.ILLEGAL_TRANSITION
            ),
            result
        )
        assertEquals(current, database.experiment5ExecutionDao().get(executionId.toString()))
        assertEquals(0, database.executionOutboxDao().countAll())
    }

    @Test
    fun canonicalEventMismatchIsRejectedWithoutDatabaseWrites() = runBlocking {
        val executionId = UUID.randomUUID()
        val current = entity(executionId, 1L, Experiment5ExecutionState.PREPARING)
        database.experiment5ExecutionDao().insert(current)
        val next = entity(
            executionId, 2L, Experiment5ExecutionState.DISPATCH_INTENT, updatedAt = 2_000L
        )
        val result = repository.transition(
            1L,
            next,
            event(
                executionId, UUID.randomUUID(), 2_000L,
                phase = EventPhase.ACCEPTED,
                executionPhase = ExecutionPhase.DISPATCHING
            )
        )

        assertEquals(
            Experiment5ExecutionCommitResult.Rejected(
                Experiment5ExecutionCommitRejection.EVENT_TRANSITION_MISMATCH
            ),
            result
        )
        assertEquals(current, database.experiment5ExecutionDao().get(executionId.toString()))
        assertEquals(0, database.executionOutboxDao().countAll())
    }

    @Test
    fun blockedHeadPreventsLaterEventsInSameExecutionFromBeingDelivered() {
        val dao = database.executionOutboxDao()
        dao.insert(
            ExecutionOutboxEntity(
                eventId = "stream-a-event-1",
                executionId = "stream-a",
                sequence = 1L,
                occurredAtEpochMs = 1L,
                createdAtEpochMs = 1L,
                encodedEvent = "first",
                deliveryState = ExecutionOutboxDeliveryState.BLOCKED.name,
                lastFailureCode = "INVALID_EVENT",
                blockedAtEpochMs = 2L
            )
        )
        dao.insert(
            ExecutionOutboxEntity(
                eventId = "stream-a-event-2",
                executionId = "stream-a",
                sequence = 2L,
                occurredAtEpochMs = 2L,
                createdAtEpochMs = 2L,
                encodedEvent = "second"
            )
        )
        dao.insert(
            ExecutionOutboxEntity(
                eventId = "stream-b-event-1",
                executionId = "stream-b",
                sequence = 1L,
                occurredAtEpochMs = 3L,
                createdAtEpochMs = 3L,
                encodedEvent = "third"
            )
        )

        val ready = dao.getNextDeliverable(nowEpochMs = 10L, limit = 10)
        assertEquals(listOf("stream-b-event-1"), ready.map { it.eventId })
        assertEquals(3, dao.countAll())
        assertEquals(
            "first".length.toLong() + "second".length + "third".length,
            dao.totalEncodedBytes()
        )
        assertTrue(ready.none { it.executionId == "stream-a" })
    }

    @Test
    fun confirmedTermuxPolicyRejectionClosesUnknownExecutionAndReleasesSingleActiveGuard() = runBlocking {
        val reducer = Experiment5ExecutionTransitionReducer(nowEpochMs = { 20_000L })
        val gate = Experiment5DurableDispatchGate(repository, reducer)
        val executionId = UUID.randomUUID()
        var dispatchCount = 0

        assertTrue(gate.beginPreparing(executionId) is Experiment5ExecutionCommitResult.Committed)
        assertTrue(gate.dispatch(executionId) {
            dispatchCount++
            Experiment5DispatchResult.Accepted
        } is Experiment5DurableDispatchResult.Completed)

        val ambiguousCallback = gate.callbackReceived(executionId, exitCode = null)
        assertTrue(ambiguousCallback is Experiment5DurableObservationResult.Committed)
        assertEquals(Experiment5ExecutionState.UNKNOWN.name,
            database.experiment5ExecutionDao().get(executionId.toString())?.state)

        val nextId = UUID.randomUUID()
        val nextInitial = reducer.initial(nextId)
        assertEquals(
            Experiment5ExecutionCommitResult.Rejected(
                Experiment5ExecutionCommitRejection.EXECUTION_ALREADY_ACTIVE
            ),
            repository.create(nextInitial.execution, nextInitial.event)
        )

        val policyCallback = gate.callbackReceived(
            executionId,
            exitCode = null,
            termuxErrorCode = 2,
            termuxErrorMessage = "Termux requires allow-external-apps to be true"
        )
        assertTrue(policyCallback is Experiment5DurableObservationResult.Committed)
        val rejected = database.experiment5ExecutionDao().get(executionId.toString())!!
        assertEquals(Experiment5ExecutionState.REJECTED.name, rejected.state)
        assertEquals(Experiment5DispatchState.REJECTED.name, rejected.dispatchState)
        assertEquals("DISPATCH_REJECTED", rejected.diagnosticCode)
        assertEquals(1, dispatchCount)

        assertTrue(repository.create(nextInitial.execution, nextInitial.event) is
            Experiment5ExecutionCommitResult.Committed)
    }

    private fun entity(
        executionId: UUID,
        revision: Long,
        state: Experiment5ExecutionState,
        updatedAt: Long = 1_000L
    ) = Experiment5ExecutionEntity(
        executionId = executionId.toString(),
        state = state.name,
        dispatchState = when (state) {
            Experiment5ExecutionState.PREPARING -> Experiment5DispatchState.NOT_STARTED.name
            Experiment5ExecutionState.DISPATCH_INTENT -> Experiment5DispatchState.NOT_STARTED.name
            Experiment5ExecutionState.DISPATCHED -> Experiment5DispatchState.DISPATCHED.name
            Experiment5ExecutionState.UNKNOWN -> Experiment5DispatchState.TIMED_OUT.name
            Experiment5ExecutionState.SUCCEEDED -> Experiment5DispatchState.ACKNOWLEDGED.name
            Experiment5ExecutionState.FAILED -> Experiment5DispatchState.ACKNOWLEDGED.name
            Experiment5ExecutionState.REJECTED -> Experiment5DispatchState.REJECTED.name
        },
        createdAtEpochMs = 1_000L,
        updatedAtEpochMs = updatedAt,
        revision = revision
    )

    private fun event(
        executionId: UUID,
        eventId: UUID,
        occurredAt: Long,
        eventType: EventType = EventType.EXECUTION_PHASE_CHANGED,
        phase: EventPhase,
        outcome: EventOutcome = EventOutcome.UNKNOWN,
        executionPhase: ExecutionPhase,
        dispatchState: DispatchState = DispatchState.NOT_STARTED,
        exitCode: Int? = null
    ) = AtlasEvent(
        eventId = eventId,
        occurredAtEpochMs = occurredAt,
        scope = EventScope.EXECUTION,
        eventType = eventType,
        source = ComponentCode.TERMUX_ADAPTER,
        executionId = executionId,
        severity = EventSeverity.INFO,
        recordingClass = RecordingClass.DIAGNOSTIC,
        phase = phase,
        outcome = outcome,
        payload = ExecutionAttributes(
            adapterCode = AdapterCode.TERMUX_RUN_COMMAND,
            executionPhase = executionPhase,
            dispatchState = dispatchState,
            attempt = 0,
            exitCode = exitCode
        )
    )

    private fun decodeEventId(encoded: String): UUID {
        val line = encoded.lineSequence().first { it.startsWith("eventId=") }
        return UUID.fromString(line.removePrefix("eventId="))
    }

    @Test
    fun durableDispatchGateCommitsPreparingAndDispatchIntentBeforeExternalDispatch() = runBlocking {
        val executionId = UUID.randomUUID()
        val gate = Experiment5DurableDispatchGate(
            repository,
            Experiment5ExecutionTransitionReducer(nowEpochMs = { 3_000L })
        )

        val preparing = gate.beginPreparing(executionId)
        assertTrue(preparing is Experiment5ExecutionCommitResult.Committed)
        val preparingProjection = database.experiment5ExecutionDao().get(executionId.toString())
        assertEquals(Experiment5ExecutionState.PREPARING.name, preparingProjection?.state)
        assertEquals(1L, preparingProjection?.revision)
        assertEquals(
            listOf(1L),
            database.executionOutboxDao().getForExecution(executionId.toString()).map { it.sequence }
        )

        val result = gate.dispatch(executionId) {
            val persisted = database.experiment5ExecutionDao().get(executionId.toString())
            assertEquals(Experiment5ExecutionState.DISPATCH_INTENT.name, persisted?.state)
            assertEquals(Experiment5DispatchState.NOT_STARTED.name, persisted?.dispatchState)
            assertEquals(2L, persisted?.revision)
            assertEquals(
                listOf(1L, 2L),
                database.executionOutboxDao().getForExecution(executionId.toString()).map { it.sequence }
            )
            Experiment5DispatchResult.Accepted
        }

        assertTrue(result is Experiment5DurableDispatchResult.Completed)
        val final = database.experiment5ExecutionDao().get(executionId.toString())
        assertEquals(Experiment5ExecutionState.DISPATCHED.name, final?.state)
        assertEquals(3L, final?.revision)
        assertEquals(
            listOf(1L, 2L, 3L),
            database.executionOutboxDao().getForExecution(executionId.toString()).map { it.sequence }
        )
    }

}
