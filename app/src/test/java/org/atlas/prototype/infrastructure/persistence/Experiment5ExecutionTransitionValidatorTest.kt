package org.atlas.prototype.infrastructure.persistence

import org.atlas.prototype.observability.model.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.UUID

class Experiment5ExecutionTransitionValidatorTest {

    @Test
    fun acceptsInitialPreparingAndDispatchIntentWithNotStartedProjectionState() {
        val id = UUID.randomUUID()
        val preparing = projection(id, Experiment5ExecutionState.PREPARING, DispatchState.NOT_STARTED, 1L)
        assertNull(
            Experiment5ExecutionTransitionValidator.validate(
                current = null,
                next = preparing,
                event = event(
                    id, EventType.EXECUTION_PHASE_CHANGED, EventPhase.REQUESTED,
                    EventOutcome.UNKNOWN, ExecutionPhase.PREPARING, DispatchState.NOT_STARTED
                )
            )
        )

        val intent = projection(id, Experiment5ExecutionState.DISPATCH_INTENT, DispatchState.NOT_STARTED, 2L)
        assertNull(
            Experiment5ExecutionTransitionValidator.validate(
                preparing,
                intent,
                event(
                    id, EventType.EXECUTION_PHASE_CHANGED, EventPhase.DISPATCHING,
                    EventOutcome.UNKNOWN, ExecutionPhase.DISPATCHING, DispatchState.NOT_STARTED
                )
            )
        )
    }

    @Test
    fun dispatchAcceptanceIsDistinctFromExecutionCompletion() {
        val id = UUID.randomUUID()
        val intent = projection(id, Experiment5ExecutionState.DISPATCH_INTENT, DispatchState.NOT_STARTED, 2L)
        val dispatched = projection(id, Experiment5ExecutionState.DISPATCHED, DispatchState.DISPATCHED, 3L)

        assertNull(
            Experiment5ExecutionTransitionValidator.validate(
                intent,
                dispatched,
                event(
                    id, EventType.EXECUTION_DISPATCHED, EventPhase.ACCEPTED,
                    EventOutcome.UNKNOWN, ExecutionPhase.DISPATCHING, DispatchState.DISPATCHED
                )
            )
        )
    }

    @Test
    fun acceptsIncompleteCallbackAsUnknownAcknowledgedWithoutExitCode() {
        val id = UUID.randomUUID()
        val dispatched = projection(id, Experiment5ExecutionState.DISPATCHED, DispatchState.DISPATCHED, 3L)
        val acknowledged = projection(id, Experiment5ExecutionState.UNKNOWN, DispatchState.ACKNOWLEDGED, 4L)

        assertNull(
            Experiment5ExecutionTransitionValidator.validate(
                dispatched,
                acknowledged,
                event(
                    id, EventType.EXECUTION_PHASE_CHANGED, EventPhase.CALLBACK_RECEIVED,
                    EventOutcome.UNKNOWN, ExecutionPhase.WAITING_CALLBACK, DispatchState.ACKNOWLEDGED
                )
            )
        )

        val dispatchIntent = projection(
            id, Experiment5ExecutionState.DISPATCH_INTENT, DispatchState.NOT_STARTED, 2L
        )
        assertNull(
            Experiment5ExecutionTransitionValidator.validate(
                dispatchIntent,
                acknowledged,
                event(
                    id, EventType.EXECUTION_PHASE_CHANGED, EventPhase.CALLBACK_RECEIVED,
                    EventOutcome.UNKNOWN, ExecutionPhase.WAITING_CALLBACK, DispatchState.ACKNOWLEDGED
                )
            )
        )
    }

    @Test
    fun preservesDistinctTimeoutAndProcessRestartDispatchStates() {
        val id = UUID.randomUUID()
        val dispatched = projection(id, Experiment5ExecutionState.DISPATCHED, DispatchState.DISPATCHED, 3L)
        val timedOut = projection(id, Experiment5ExecutionState.UNKNOWN, DispatchState.TIMED_OUT, 4L)
        val restarted = projection(id, Experiment5ExecutionState.UNKNOWN, DispatchState.DISPATCHED, 4L)
        val intent = projection(id, Experiment5ExecutionState.DISPATCH_INTENT, DispatchState.NOT_STARTED, 2L)
        val intentRestarted = projection(id, Experiment5ExecutionState.UNKNOWN, DispatchState.NOT_STARTED, 3L)

        assertNull(
            Experiment5ExecutionTransitionValidator.validate(
                dispatched, timedOut,
                event(
                    id, EventType.EXECUTION_PHASE_CHANGED, EventPhase.UNKNOWN,
                    EventOutcome.UNKNOWN, ExecutionPhase.WAITING_CALLBACK, DispatchState.TIMED_OUT
                )
            )
        )
        assertNull(
            Experiment5ExecutionTransitionValidator.validate(
                dispatched, restarted,
                event(
                    id, EventType.EXECUTION_PHASE_CHANGED, EventPhase.UNKNOWN,
                    EventOutcome.UNKNOWN, ExecutionPhase.WAITING_CALLBACK, DispatchState.DISPATCHED
                )
            )
        )
        assertNull(
            Experiment5ExecutionTransitionValidator.validate(
                intent, intentRestarted,
                event(
                    id, EventType.EXECUTION_PHASE_CHANGED, EventPhase.UNKNOWN,
                    EventOutcome.UNKNOWN, ExecutionPhase.DISPATCHING, DispatchState.NOT_STARTED
                )
            )
        )
    }

    @Test
    fun onlyMatchingAuthoritativeExitCodeCanProduceTerminalOutcome() {
        val id = UUID.randomUUID()
        val dispatched = projection(id, Experiment5ExecutionState.DISPATCHED, DispatchState.DISPATCHED, 3L)
        val succeeded = projection(id, Experiment5ExecutionState.SUCCEEDED, DispatchState.ACKNOWLEDGED, 4L, exitCode = 0)
        val unknown = projection(id, Experiment5ExecutionState.UNKNOWN, DispatchState.TIMED_OUT, 4L)
        val failed = projection(id, Experiment5ExecutionState.FAILED, DispatchState.ACKNOWLEDGED, 5L, exitCode = 23)

        assertNull(
            Experiment5ExecutionTransitionValidator.validate(
                dispatched, succeeded,
                event(
                    id, EventType.EXECUTION_COMPLETED, EventPhase.COMPLETED,
                    EventOutcome.SUCCESS, ExecutionPhase.TERMINAL, DispatchState.ACKNOWLEDGED, exitCode = 0
                )
            )
        )
        assertNull(
            Experiment5ExecutionTransitionValidator.validate(
                unknown, failed,
                event(
                    id, EventType.EXECUTION_FAILED, EventPhase.FAILED,
                    EventOutcome.FAILURE, ExecutionPhase.TERMINAL, DispatchState.ACKNOWLEDGED, exitCode = 23
                )
            )
        )
    }

    @Test
    fun acceptsOnlyDefinedRejectionAndInterruptionTransitions() {
        val id = UUID.randomUUID()
        val preparing = projection(id, Experiment5ExecutionState.PREPARING, DispatchState.NOT_STARTED, 1L)
        val rejectedBeforeDispatch = projection(id, Experiment5ExecutionState.REJECTED, DispatchState.NOT_STARTED, 2L)
        val failedOnRestart = projection(id, Experiment5ExecutionState.FAILED, DispatchState.NOT_STARTED, 2L)
        val intent = projection(id, Experiment5ExecutionState.DISPATCH_INTENT, DispatchState.NOT_STARTED, 2L)
        val rejectedAtDispatch = projection(id, Experiment5ExecutionState.REJECTED, DispatchState.REJECTED, 3L)

        assertNull(
            Experiment5ExecutionTransitionValidator.validate(
                preparing, rejectedBeforeDispatch,
                event(
                    id, EventType.EXECUTION_PHASE_CHANGED, EventPhase.FAILED,
                    EventOutcome.REJECTED, ExecutionPhase.TERMINAL, DispatchState.NOT_STARTED
                )
            )
        )
        assertNull(
            Experiment5ExecutionTransitionValidator.validate(
                preparing, failedOnRestart,
                event(
                    id, EventType.EXECUTION_FAILED, EventPhase.FAILED,
                    EventOutcome.FAILURE, ExecutionPhase.TERMINAL, DispatchState.NOT_STARTED
                )
            )
        )
        assertNull(
            Experiment5ExecutionTransitionValidator.validate(
                intent, rejectedAtDispatch,
                event(
                    id, EventType.EXECUTION_PHASE_CHANGED, EventPhase.FAILED,
                    EventOutcome.REJECTED, ExecutionPhase.TERMINAL, DispatchState.REJECTED
                )
            )
        )
    }

    @Test
    fun rejectsIllegalTransitionsAndTerminalRegressions() {
        val id = UUID.randomUUID()
        val preparing = projection(id, Experiment5ExecutionState.PREPARING, DispatchState.NOT_STARTED, 1L)
        val dispatched = projection(id, Experiment5ExecutionState.DISPATCHED, DispatchState.DISPATCHED, 2L)
        val succeeded = projection(id, Experiment5ExecutionState.SUCCEEDED, DispatchState.ACKNOWLEDGED, 3L, exitCode = 0)
        val regressed = projection(id, Experiment5ExecutionState.UNKNOWN, DispatchState.TIMED_OUT, 4L)

        assertEquals(
            Experiment5ExecutionTransitionValidationError.ILLEGAL_TRANSITION,
            Experiment5ExecutionTransitionValidator.validate(
                preparing, dispatched,
                event(
                    id, EventType.EXECUTION_DISPATCHED, EventPhase.ACCEPTED,
                    EventOutcome.UNKNOWN, ExecutionPhase.DISPATCHING, DispatchState.DISPATCHED
                )
            )
        )
        assertEquals(
            Experiment5ExecutionTransitionValidationError.ILLEGAL_TRANSITION,
            Experiment5ExecutionTransitionValidator.validate(
                succeeded, regressed,
                event(
                    id, EventType.EXECUTION_PHASE_CHANGED, EventPhase.UNKNOWN,
                    EventOutcome.UNKNOWN, ExecutionPhase.WAITING_CALLBACK, DispatchState.TIMED_OUT
                )
            )
        )
    }

    @Test
    fun rejectsCanonicalEventSemanticMismatch() {
        val id = UUID.randomUUID()
        val preparing = projection(id, Experiment5ExecutionState.PREPARING, DispatchState.NOT_STARTED, 1L)
        val intent = projection(id, Experiment5ExecutionState.DISPATCH_INTENT, DispatchState.NOT_STARTED, 2L)

        assertEquals(
            Experiment5ExecutionTransitionValidationError.EVENT_TRANSITION_MISMATCH,
            Experiment5ExecutionTransitionValidator.validate(
                preparing, intent,
                event(
                    id, EventType.EXECUTION_PHASE_CHANGED, EventPhase.ACCEPTED,
                    EventOutcome.UNKNOWN, ExecutionPhase.DISPATCHING, DispatchState.NOT_STARTED
                )
            )
        )
    }

    @Test
    fun rejectsDeprecatedOrInconsistentPersistedProjectionDispatchState() {
        val id = UUID.randomUUID()
        val invalidCurrent = projection(
            id, Experiment5ExecutionState.DISPATCH_INTENT, DispatchState.NOT_STARTED, 1L
        ).copy(dispatchState = Experiment5DispatchState.DISPATCHING.name)
        val next = projection(
            id, Experiment5ExecutionState.DISPATCHED, DispatchState.DISPATCHED, 2L
        )

        assertEquals(
            Experiment5ExecutionTransitionValidationError.ILLEGAL_TRANSITION,
            Experiment5ExecutionTransitionValidator.validate(
                invalidCurrent,
                next,
                event(
                    id, EventType.EXECUTION_DISPATCHED, EventPhase.ACCEPTED,
                    EventOutcome.UNKNOWN, ExecutionPhase.DISPATCHING, DispatchState.DISPATCHED
                )
            )
        )
    }

    private fun projection(
        id: UUID,
        state: Experiment5ExecutionState,
        dispatchState: DispatchState,
        revision: Long,
        exitCode: Int? = null
    ) = Experiment5ExecutionEntity(
        executionId = id.toString(),
        state = state.name,
        dispatchState = dispatchState.name,
        createdAtEpochMs = 1_000L,
        updatedAtEpochMs = revision * 1_000L,
        revision = revision,
        exitCode = exitCode
    )

    private fun event(
        id: UUID,
        type: EventType,
        phase: EventPhase,
        outcome: EventOutcome,
        executionPhase: ExecutionPhase,
        dispatchState: DispatchState,
        exitCode: Int? = null
    ) = AtlasEvent(
        eventId = UUID.randomUUID(),
        occurredAtEpochMs = 2_000L,
        scope = EventScope.EXECUTION,
        eventType = type,
        source = ComponentCode.TERMUX_ADAPTER,
        executionId = id,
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
}
