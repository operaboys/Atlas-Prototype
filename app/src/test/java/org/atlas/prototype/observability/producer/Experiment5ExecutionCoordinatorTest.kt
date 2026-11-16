package org.atlas.prototype.observability.producer

import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.atlas.prototype.infrastructure.persistence.*
import org.atlas.prototype.observability.model.AtlasEvent
import org.atlas.prototype.observability.model.DispatchState
import org.atlas.prototype.observability.model.EventOutcome
import org.atlas.prototype.observability.model.EventPhase
import org.atlas.prototype.observability.model.EventType
import org.atlas.prototype.observability.model.ExecutionAttributes
import org.atlas.prototype.observability.codec.SafeEventSnapshot
import org.atlas.prototype.observability.codec.SnapshotResult
import org.atlas.prototype.observability.validation.AtlasEventValidator
import org.atlas.prototype.observability.validation.EventValidationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Experiment5ExecutionCoordinatorTest {
    private class Recorder : AtlasEventEmitter {
        val events = mutableListOf<AtlasEvent>()
        override fun emit(event: AtlasEvent) { events += event }
    }

    private class Steps(
        var folder: Boolean = true,
        var termux: Boolean = true,
        var directory: Boolean = true,
        var service: Boolean = true,
        var permission: Boolean = true,
        var dispatchResult: Experiment5DispatchResult = Experiment5DispatchResult.Accepted,
        var throwsAt: String? = null,
        private val onDispatch: () -> Unit = {}
    ) : Experiment5ExecutionSteps {
        val calls = mutableListOf<String>()
        private fun check(name: String, value: Boolean): Boolean {
            calls += name
            if (throwsAt == name) throw IllegalStateException("synthetic $name failure")
            return value
        }
        override fun resultFolderConfigured(): Boolean = check("folder", folder)
        override fun termuxInstalled(): Boolean = check("termux", termux)
        override fun prepareResultDirectory(): Boolean = check("directory", directory)
        override fun runCommandServiceAvailable(): Boolean = check("service", service)
        override fun runCommandPermissionGranted(): Boolean = check("permission", permission)
        override fun dispatch(): Experiment5DispatchResult {
            calls += "dispatch"
            onDispatch()
            if (throwsAt == "dispatch") throw SecurityException("synthetic dispatch failure")
            return dispatchResult
        }
    }

    private fun producer(recorder: Recorder) = Experiment5EventProducer(
        emitter = recorder,
        nowEpochMs = { 1_800_000_000_000L }
    )

    private fun assertTerminalRejection(recorder: Recorder, id: UUID, expectedDispatchState: DispatchState = DispatchState.NOT_STARTED) {
        val terminal = recorder.events.last()
        assertEquals(id, terminal.executionId)
        assertEquals(EventType.EXECUTION_PHASE_CHANGED, terminal.eventType)
        assertEquals(EventPhase.FAILED, terminal.phase)
        assertEquals(EventOutcome.REJECTED, terminal.outcome)
        val attributes = terminal.payload as ExecutionAttributes
        assertEquals(expectedDispatchState, attributes.dispatchState)
        assertEquals(EventValidationResult.Valid, AtlasEventValidator.validate(terminal))
        assertTrue(SafeEventSnapshot.capture(terminal) is SnapshotResult.Accepted)
    }

    private class RecordingPersistence : Experiment5ExecutionPersistence {
        val operations = mutableListOf<String>()
        private val executions = mutableMapOf<String, Experiment5ExecutionEntity>()

        override suspend fun get(executionId: String): Experiment5ExecutionReadResult =
            executions[executionId]?.let { Experiment5ExecutionReadResult.Found(it) }
                ?: Experiment5ExecutionReadResult.Missing

        override suspend fun create(
            execution: Experiment5ExecutionEntity,
            event: AtlasEvent
        ): Experiment5ExecutionCommitResult {
            operations += "create"
            if (executions.containsKey(execution.executionId)) return Experiment5ExecutionCommitResult.Conflict
            executions[execution.executionId] = execution
            return committed(execution, event)
        }

        override suspend fun transition(
            expectedRevision: Long,
            nextExecution: Experiment5ExecutionEntity,
            event: AtlasEvent
        ): Experiment5ExecutionCommitResult {
            operations += "transition"
            val current = executions[nextExecution.executionId]
                ?: return Experiment5ExecutionCommitResult.Conflict
            if (current.revision != expectedRevision) return Experiment5ExecutionCommitResult.Conflict
            executions[nextExecution.executionId] = nextExecution
            return committed(nextExecution, event)
        }

        private fun committed(execution: Experiment5ExecutionEntity, event: AtlasEvent) =
            Experiment5ExecutionCommitResult.Committed(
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

    @Test
    fun durableCoordinatorCommitsIntentBeforeCallingDispatch() = runBlocking {
        val recorder = Recorder()
        val persistence = RecordingPersistence()
        val id = UUID.randomUUID()
        val steps = Steps(onDispatch = { persistence.operations += "dispatch" })
        val gate = Experiment5DurableDispatchGate(
            persistence,
            Experiment5ExecutionTransitionReducer(nowEpochMs = { 1_800_000_000_000L })
        )

        val result = Experiment5ExecutionCoordinator(producer(recorder))
            .executeDurably(id, steps, gate)

        assertEquals(Experiment5ExecutionResult.Accepted, result)
        assertEquals(
            listOf("create", "transition", "dispatch", "transition"),
            persistence.operations
        )
        assertEquals(
            listOf("folder", "termux", "directory", "service", "permission", "dispatch"),
            steps.calls
        )
    }

    @Test
    fun durableCoordinatorDoesNotCreateExecutionWhenPreflightFails() = runBlocking {
        val recorder = Recorder()
        val persistence = RecordingPersistence()
        val steps = Steps(folder = false)
        val gate = Experiment5DurableDispatchGate(
            persistence,
            Experiment5ExecutionTransitionReducer(nowEpochMs = { 1_800_000_000_000L })
        )

        val result = Experiment5ExecutionCoordinator(producer(recorder))
            .executeDurably(UUID.randomUUID(), steps, gate)

        assertEquals(
            Experiment5ExecutionResult.Rejected(Experiment5PreflightFailure.RESULT_FOLDER_NOT_CONFIGURED),
            result
        )
        assertTrue(persistence.operations.isEmpty())
        assertEquals(listOf("folder"), steps.calls)
    }

    @Test
    fun missingResultFolderClosesRequestedAttemptWithoutCheckingTermux() {
        val recorder = Recorder()
        val steps = Steps(folder = false)
        val id = UUID.randomUUID()

        val result = Experiment5ExecutionCoordinator(producer(recorder)).execute(id, steps)

        assertEquals(
            Experiment5ExecutionResult.Rejected(Experiment5PreflightFailure.RESULT_FOLDER_NOT_CONFIGURED),
            result
        )
        assertEquals(listOf("folder"), steps.calls)
        assertTerminalRejection(recorder, id)
    }

    @Test
    fun missingTermuxClosesAttemptAfterRecordingIntegrationCheck() {
        val recorder = Recorder()
        val steps = Steps(termux = false)
        val id = UUID.randomUUID()

        val result = Experiment5ExecutionCoordinator(producer(recorder)).execute(id, steps)

        assertEquals(
            Experiment5ExecutionResult.Rejected(Experiment5PreflightFailure.TERMUX_NOT_INSTALLED),
            result
        )
        assertEquals(listOf("folder", "termux"), steps.calls)
        assertTerminalRejection(recorder, id)
    }

    @Test
    fun resultDirectoryFailureClosesAttemptBeforeServiceChecks() {
        val recorder = Recorder()
        val steps = Steps(directory = false)
        val id = UUID.randomUUID()

        val result = Experiment5ExecutionCoordinator(producer(recorder)).execute(id, steps)

        assertEquals(
            Experiment5ExecutionResult.Rejected(Experiment5PreflightFailure.RESULT_DIRECTORY_PREPARATION_FAILED),
            result
        )
        assertEquals(listOf("folder", "termux", "directory"), steps.calls)
        assertTerminalRejection(recorder, id)
    }

    @Test
    fun unavailableRunCommandServiceClosesAttempt() {
        val recorder = Recorder()
        val steps = Steps(service = false)
        val id = UUID.randomUUID()

        val result = Experiment5ExecutionCoordinator(producer(recorder)).execute(id, steps)

        assertEquals(
            Experiment5ExecutionResult.Rejected(Experiment5PreflightFailure.RUN_COMMAND_SERVICE_UNAVAILABLE),
            result
        )
        assertEquals(listOf("folder", "termux", "directory", "service"), steps.calls)
        assertTerminalRejection(recorder, id)
    }

    @Test
    fun deniedRunCommandPermissionClosesAttemptWithoutDispatch() {
        val recorder = Recorder()
        val steps = Steps(permission = false)
        val id = UUID.randomUUID()

        val result = Experiment5ExecutionCoordinator(producer(recorder)).execute(id, steps)

        assertEquals(
            Experiment5ExecutionResult.Rejected(Experiment5PreflightFailure.RUN_COMMAND_PERMISSION_DENIED),
            result
        )
        assertEquals(listOf("folder", "termux", "directory", "service", "permission"), steps.calls)
        assertTerminalRejection(recorder, id)
    }

    @Test
    fun throwingServicePreflightIsClassifiedAsRejectedAndClosesAttempt() {
        val recorder = Recorder()
        val steps = Steps(throwsAt = "service")
        val id = UUID.randomUUID()

        val result = Experiment5ExecutionCoordinator(producer(recorder)).execute(id, steps)

        assertEquals(
            Experiment5ExecutionResult.Rejected(Experiment5PreflightFailure.RUN_COMMAND_SERVICE_UNAVAILABLE),
            result
        )
        assertTerminalRejection(recorder, id)
    }

    @Test
    fun thrownSecurityExceptionDuringDispatchBecomesExplicitDispatchRejection() {
        val recorder = Recorder()
        val steps = Steps(throwsAt = "dispatch")
        val id = UUID.randomUUID()

        val result = Experiment5ExecutionCoordinator(producer(recorder)).execute(id, steps)

        assertEquals(
            Experiment5ExecutionResult.Rejected(Experiment5PreflightFailure.DISPATCH_SECURITY_REJECTED),
            result
        )
        assertTerminalRejection(recorder, id, DispatchState.REJECTED)
    }

    @Test
    fun acceptedDispatchIsRecordedSeparatelyFromExecutionCompletion() {
        val recorder = Recorder()
        val steps = Steps()
        val id = UUID.randomUUID()

        val result = Experiment5ExecutionCoordinator(producer(recorder)).execute(id, steps)

        assertEquals(Experiment5ExecutionResult.Accepted, result)
        assertEquals(listOf("folder", "termux", "directory", "service", "permission", "dispatch"), steps.calls)
        assertEquals(EventType.EXECUTION_DISPATCHED, recorder.events.last().eventType)
        assertEquals(EventOutcome.UNKNOWN, recorder.events.last().outcome)
        assertTrue(recorder.events.all { it.executionId == id })
    }

    @Test
    fun synchronousDispatchRejectionIsTerminalAndCorrelated() {
        val recorder = Recorder()
        val steps = Steps(dispatchResult = Experiment5DispatchResult.Rejected(securityRejection = true))
        val id = UUID.randomUUID()

        val result = Experiment5ExecutionCoordinator(producer(recorder)).execute(id, steps)

        assertEquals(
            Experiment5ExecutionResult.Rejected(Experiment5PreflightFailure.DISPATCH_SECURITY_REJECTED),
            result
        )
        assertTerminalRejection(recorder, id, DispatchState.REJECTED)
    }
}
