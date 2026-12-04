package org.atlas.prototype.observability.producer

import kotlinx.coroutines.runBlocking
import org.atlas.prototype.infrastructure.persistence.*
import org.atlas.prototype.observability.model.AtlasEvent
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class Experiment5DurableDispatchGateTest {
    private class RecordingPersistence : Experiment5ExecutionPersistence {
        val operations = mutableListOf<String>()
        val executions = mutableMapOf<String, Experiment5ExecutionEntity>()
        var failCreate = false
        var failTransitionCall: Int? = null
        private var transitionCalls = 0

        override suspend fun get(executionId: String): Experiment5ExecutionReadResult =
            executions[executionId]?.let { Experiment5ExecutionReadResult.Found(it) }
                ?: Experiment5ExecutionReadResult.Missing

        override suspend fun getNonTerminal(): List<Experiment5ExecutionEntity> =
            executions.values.filter {
                it.state in setOf(
                    Experiment5ExecutionState.PREPARING.name,
                    Experiment5ExecutionState.DISPATCH_INTENT.name,
                    Experiment5ExecutionState.DISPATCHED.name,
                    Experiment5ExecutionState.UNKNOWN.name
                )
            }

        override suspend fun create(
            execution: Experiment5ExecutionEntity,
            event: AtlasEvent
        ): Experiment5ExecutionCommitResult {
            operations += "create:" + execution.state
            if (failCreate) return Experiment5ExecutionCommitResult.Failed
            if (executions.containsKey(execution.executionId)) return Experiment5ExecutionCommitResult.Conflict
            executions[execution.executionId] = execution
            return committed(execution, event)
        }

        override suspend fun transition(
            expectedRevision: Long,
            nextExecution: Experiment5ExecutionEntity,
            event: AtlasEvent
        ): Experiment5ExecutionCommitResult {
            transitionCalls++
            operations += "transition:" + nextExecution.state
            if (failTransitionCall == transitionCalls) return Experiment5ExecutionCommitResult.Failed
            val current = executions[nextExecution.executionId]
            if (current == null || current.revision != expectedRevision) return Experiment5ExecutionCommitResult.Conflict
            executions[nextExecution.executionId] = nextExecution
            return committed(nextExecution, event)
        }

        private fun committed(
            execution: Experiment5ExecutionEntity,
            event: AtlasEvent
        ) = Experiment5ExecutionCommitResult.Committed(
            execution,
            ExecutionOutboxEntity(
                eventId = event.eventId.toString(),
                executionId = execution.executionId,
                sequence = execution.revision,
                occurredAtEpochMs = event.occurredAtEpochMs,
                createdAtEpochMs = execution.updatedAtEpochMs,
                encodedEvent = "fixture"
            )
        )
    }

    private fun gate(persistence: RecordingPersistence) = Experiment5DurableDispatchGate(
        persistence,
        Experiment5ExecutionTransitionReducer(nowEpochMs = { 20_000L })
    )

    @Test
    fun bothProjectionAndOutboxCommitsCompleteBeforeDispatchIsInvoked() = runBlocking {
        val persistence = RecordingPersistence()
        val id = UUID.randomUUID()
        val coordinator = gate(persistence)
        assertTrue(coordinator.beginPreparing(id) is Experiment5ExecutionCommitResult.Committed)
        val result = coordinator.dispatch(id) {
            persistence.operations += "dispatch"
            Experiment5DispatchResult.Accepted
        }

        assertTrue(result is Experiment5DurableDispatchResult.Completed)
        assertEquals(
            listOf(
                "create:PREPARING",
                "transition:DISPATCH_INTENT",
                "dispatch",
                "transition:DISPATCHED"
            ),
            persistence.operations
        )
        assertEquals(Experiment5ExecutionState.DISPATCHED.name, persistence.executions[id.toString()]?.state)
    }

    @Test
    fun outboxDeliveryIsScheduledOnlyAfterDispatchOutcomeIsCommitted() = runBlocking {
        val persistence = RecordingPersistence()
        val operations = mutableListOf<String>()
        val coordinator = Experiment5DurableDispatchGate(
            persistence,
            Experiment5ExecutionTransitionReducer(nowEpochMs = { 20_000L }),
            onOutboxChanged = { operations += "schedule" }
        )

        val id = UUID.randomUUID()
        assertTrue(coordinator.beginPreparing(id) is Experiment5ExecutionCommitResult.Committed)
        val result = coordinator.dispatch(id) {
            assertTrue("Worker must not race the in-flight dispatch transaction", operations.isEmpty())
            Experiment5DispatchResult.Accepted
        }

        assertTrue(result is Experiment5DurableDispatchResult.Completed)
        assertEquals(listOf("schedule"), operations)
    }

    @Test
    fun initialPersistenceFailurePreventsPreflightAndDispatch() = runBlocking {
        val persistence = RecordingPersistence().apply { failCreate = true }
        val coordinator = gate(persistence)
        val id = UUID.randomUUID()
        var dispatchCount = 0
        val preparing = coordinator.beginPreparing(id)
        val result = coordinator.dispatch(id) {
            dispatchCount++
            Experiment5DispatchResult.Accepted
        }
        assertEquals(Experiment5ExecutionCommitResult.Failed, preparing)
        assertTrue(result is Experiment5DurableDispatchResult.BlockedBeforeDispatch)
        assertEquals(Experiment5DurableDispatchResult.Stage.PREPARING,
            (result as Experiment5DurableDispatchResult.BlockedBeforeDispatch).stage)
        assertEquals(0, dispatchCount)
        assertEquals(listOf("create:PREPARING"), persistence.operations)
    }

    @Test
    fun dispatchIntentPersistenceFailurePreventsDispatch() = runBlocking {
        val persistence = RecordingPersistence().apply { failTransitionCall = 1 }
        var dispatchCount = 0
        val coordinator = gate(persistence)
        val id = UUID.randomUUID()
        assertTrue(coordinator.beginPreparing(id) is Experiment5ExecutionCommitResult.Committed)
        val result = coordinator.dispatch(id) {
            dispatchCount++
            Experiment5DispatchResult.Accepted
        }

        assertTrue(result is Experiment5DurableDispatchResult.BlockedBeforeDispatch)
        assertEquals(Experiment5DurableDispatchResult.Stage.DISPATCH_INTENT,
            (result as Experiment5DurableDispatchResult.BlockedBeforeDispatch).stage)
        assertEquals(0, dispatchCount)
        assertEquals(listOf("create:PREPARING", "transition:DISPATCH_INTENT"), persistence.operations)
    }

    @Test
    fun persistenceFailureAfterDispatchNeverAutomaticallyReplaysCommand() = runBlocking {
        val persistence = RecordingPersistence().apply { failTransitionCall = 2 }
        val coordinator = gate(persistence)
        val id = UUID.randomUUID()
        var dispatchCount = 0

        assertTrue(coordinator.beginPreparing(id) is Experiment5ExecutionCommitResult.Committed)
        val first = coordinator.dispatch(id) {
            dispatchCount++
            Experiment5DispatchResult.Accepted
        }
        assertTrue(first is Experiment5DurableDispatchResult.InvokedButNotRecorded)

        val second = coordinator.dispatch(id) {
            dispatchCount++
            Experiment5DispatchResult.Accepted
        }
        assertTrue(second is Experiment5DurableDispatchResult.BlockedBeforeDispatch)
        assertEquals(1, dispatchCount)
    }

    @Test
    fun dispatchRejectionIsPersistedAsRejectedWithoutRetryingDispatch() = runBlocking {
        val persistence = RecordingPersistence()
        val id = UUID.randomUUID()
        var dispatchCount = 0
        val coordinator = gate(persistence)
        assertTrue(coordinator.beginPreparing(id) is Experiment5ExecutionCommitResult.Committed)
        val result = coordinator.dispatch(id) {
            dispatchCount++
            Experiment5DispatchResult.Rejected(securityRejection = true)
        }

        assertTrue(result is Experiment5DurableDispatchResult.Completed)
        assertEquals(1, dispatchCount)
        assertEquals(Experiment5ExecutionState.REJECTED.name, persistence.executions[id.toString()]?.state)
        assertEquals(Experiment5DispatchState.REJECTED.name, persistence.executions[id.toString()]?.dispatchState)
    }

    @Test
    fun callbackAndTimeoutObservationsAreSerializedAndDuplicateReceiptsDoNotCreateRevisions() = runBlocking {
        val persistence = RecordingPersistence()
        val coordinator = gate(persistence)
        val id = UUID.randomUUID()
        assertTrue(coordinator.beginPreparing(id) is Experiment5ExecutionCommitResult.Committed)
        coordinator.dispatch(id) { Experiment5DispatchResult.Accepted }

        val timeout = coordinator.timedOut(id, 30_000L)
        assertTrue(timeout is Experiment5DurableObservationResult.Committed)
        assertEquals(
            Experiment5ExecutionState.UNKNOWN.name,
            persistence.executions[id.toString()]?.state
        )
        assertEquals(Experiment5DispatchState.TIMED_OUT.name,
            persistence.executions[id.toString()]?.dispatchState)

        val callback = coordinator.callbackReceived(id, exitCode = null)
        assertTrue(callback is Experiment5DurableObservationResult.Committed)
        assertEquals(Experiment5DispatchState.ACKNOWLEDGED.name,
            persistence.executions[id.toString()]?.dispatchState)

        val duplicate = coordinator.callbackReceived(id, exitCode = null)
        assertTrue(duplicate is Experiment5DurableObservationResult.NoChange)
        assertEquals(5L, persistence.executions[id.toString()]?.revision)
        val acknowledgedRevision = persistence.executions[id.toString()]!!.revision
        val lateTimeout = coordinator.timedOut(id, 30_000L)
        assertTrue(lateTimeout is Experiment5DurableObservationResult.NoChange)
        assertEquals(acknowledgedRevision, persistence.executions[id.toString()]?.revision)
        assertEquals(Experiment5DispatchState.ACKNOWLEDGED.name, persistence.executions[id.toString()]?.dispatchState)
    }

    @Test
    fun startupRecoveryMarksUnresolvedDispatchUnknownAndNeverReplaysCommand() = runBlocking {
        val persistence = RecordingPersistence()
        val coordinator = gate(persistence)
        val id = UUID.randomUUID()
        var dispatchCount = 0
        assertTrue(coordinator.beginPreparing(id) is Experiment5ExecutionCommitResult.Committed)
        coordinator.dispatch(id) {
            dispatchCount++
            Experiment5DispatchResult.Accepted
        }

        val recovered = coordinator.recoverUnfinished()
        assertEquals(1, recovered)
        assertEquals(1, dispatchCount)
        assertEquals(Experiment5ExecutionState.UNKNOWN.name, persistence.executions[id.toString()]?.state)
        assertEquals(Experiment5DispatchState.DISPATCHED.name, persistence.executions[id.toString()]?.dispatchState)
        assertEquals("RECOVERY_UNKNOWN", persistence.executions[id.toString()]?.diagnosticCode)

        assertEquals(0, coordinator.recoverUnfinished())
        assertEquals(1, dispatchCount)
        assertEquals(4L, persistence.executions[id.toString()]?.revision)
    }

    @Test
    fun startupRecoveryMarksPreparingAsFailedWithoutDispatch() = runBlocking {
        val persistence = RecordingPersistence()
        val reducer = Experiment5ExecutionTransitionReducer(nowEpochMs = { 20_000L })
        val initial = reducer.initial(UUID.randomUUID())
        persistence.create(initial.execution, initial.event)

        val recoveryTransition = reducer.recoveredAfterProcessRestart(initial.execution)!!
        assertNull(
            Experiment5ExecutionTransitionValidator.validate(
                initial.execution,
                recoveryTransition.execution,
                recoveryTransition.event
            )
        )
        val coordinator = Experiment5DurableDispatchGate(persistence, reducer)
        assertEquals(1, coordinator.recoverUnfinished())
        assertEquals(Experiment5ExecutionState.FAILED.name,
            persistence.executions[initial.execution.executionId]?.state)
        assertEquals(Experiment5DispatchState.NOT_STARTED.name,
            persistence.executions[initial.execution.executionId]?.dispatchState)
    }

    @Test
    fun startupRecoveryInspectsEveryUnresolvedExecutionAndOnlyAuthoritativeEvidenceResolves() = runBlocking {
        val persistence = RecordingPersistence()
        val reducer = Experiment5ExecutionTransitionReducer(nowEpochMs = { 20_000L })
        val coordinator = Experiment5DurableDispatchGate(persistence, reducer)
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        val third = UUID.randomUUID()
        val fourth = UUID.randomUUID()
        val fifth = UUID.randomUUID()
        var dispatchCount = 0

        listOf(first, second, third).forEach { id ->
            assertTrue(coordinator.beginPreparing(id) is Experiment5ExecutionCommitResult.Committed)
            coordinator.dispatch(id) {
                dispatchCount++
                Experiment5DispatchResult.Accepted
            }
        }
        coordinator.callbackReceived(second, exitCode = null)

        val preparing = reducer.initial(fourth)
        assertTrue(persistence.create(preparing.execution, preparing.event) is Experiment5ExecutionCommitResult.Committed)
        val intentInitial = reducer.initial(fifth)
        assertTrue(persistence.create(intentInitial.execution, intentInitial.event) is Experiment5ExecutionCommitResult.Committed)
        val intent = reducer.dispatchIntent(intentInitial.execution)!!
        assertTrue(persistence.transition(intentInitial.execution.revision, intent.execution, intent.event) is Experiment5ExecutionCommitResult.Committed)

        val valid = org.atlas.prototype.TermuxResultFileInspectionParser.inspect(
            completionMarkerPresent = true, stdout = "ok", stderr = null, errmsg = null, exitCodeText = "0"
        )
        val malformed = org.atlas.prototype.TermuxResultFileInspectionParser.inspect(
            completionMarkerPresent = true, stdout = "restored", stderr = null, errmsg = null, exitCodeText = "not-an-int"
        )
        val inspections = mapOf(first.toString() to valid, second.toString() to malformed)
        val inspected = mutableListOf<String>()

        assertEquals(4, coordinator.recoverUnfinished { executionId ->
            inspected += executionId
            inspections[executionId]
        })
        assertEquals(
            setOf(first.toString(), second.toString(), third.toString(), fourth.toString(), fifth.toString()),
            inspected.toSet()
        )
        assertEquals(5, inspected.size)
        assertEquals(3, dispatchCount)
        assertEquals(Experiment5ExecutionState.SUCCEEDED.name, persistence.executions[first.toString()]?.state)
        assertEquals(Experiment5ExecutionState.UNKNOWN.name, persistence.executions[second.toString()]?.state)
        assertEquals(Experiment5DispatchState.ACKNOWLEDGED.name, persistence.executions[second.toString()]?.dispatchState)
        assertEquals(Experiment5ExecutionState.UNKNOWN.name, persistence.executions[third.toString()]?.state)
        assertEquals(Experiment5DispatchState.DISPATCHED.name, persistence.executions[third.toString()]?.dispatchState)
        assertEquals(Experiment5ExecutionState.FAILED.name, persistence.executions[fourth.toString()]?.state)
        assertEquals(Experiment5DispatchState.NOT_STARTED.name, persistence.executions[fourth.toString()]?.dispatchState)
        assertEquals(Experiment5ExecutionState.UNKNOWN.name, persistence.executions[fifth.toString()]?.state)
        assertEquals(Experiment5DispatchState.NOT_STARTED.name, persistence.executions[fifth.toString()]?.dispatchState)
    }

    @Test
    fun invalidResultFileEvidenceDoesNotResolveUnknownProjection() = runBlocking {
        val persistence = RecordingPersistence()
        val coordinator = gate(persistence)
        val id = UUID.randomUUID()
        assertTrue(coordinator.beginPreparing(id) is Experiment5ExecutionCommitResult.Committed)
        coordinator.dispatch(id) { Experiment5DispatchResult.Accepted }
        coordinator.timedOut(id, 30_000L)

        val invalid = org.atlas.prototype.TermuxResultFileInspectionParser.inspect(
            completionMarkerPresent = true,
            stdout = "restored output",
            stderr = null,
            errmsg = null,
            exitCodeText = "not-an-integer"
        )
        val result = coordinator.resultFileRecovered(id, invalid)

        assertTrue(result is Experiment5DurableObservationResult.NoChange)
        assertEquals(Experiment5ExecutionState.UNKNOWN.name, persistence.executions[id.toString()]?.state)
        assertEquals(4L, persistence.executions[id.toString()]?.revision)
    }

    @Test
    fun validResultFileExitCodeCanResolveUnknownProjection() = runBlocking {
        val persistence = RecordingPersistence()
        val coordinator = gate(persistence)
        val id = UUID.randomUUID()
        assertTrue(coordinator.beginPreparing(id) is Experiment5ExecutionCommitResult.Committed)
        coordinator.dispatch(id) { Experiment5DispatchResult.Accepted }
        coordinator.timedOut(id, 30_000L)

        val valid = org.atlas.prototype.TermuxResultFileInspectionParser.inspect(
            completionMarkerPresent = true,
            stdout = "restored output",
            stderr = null,
            errmsg = null,
            exitCodeText = "7"
        )
        val result = coordinator.resultFileRecovered(id, valid)

        assertTrue(result is Experiment5DurableObservationResult.Committed)
        assertEquals(Experiment5ExecutionState.FAILED.name, persistence.executions[id.toString()]?.state)
        assertEquals(7, persistence.executions[id.toString()]?.exitCode)
    }

}
