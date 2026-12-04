package org.atlas.prototype.observability.producer

import org.atlas.prototype.TermuxResultFileInspectionParser
import org.atlas.prototype.infrastructure.persistence.Experiment5ExecutionState
import org.atlas.prototype.infrastructure.persistence.Experiment5ExecutionTransitionValidator
import org.atlas.prototype.observability.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class Experiment5ExecutionTransitionReducerTest {
    private var now = 10_000L
    private val reducer = Experiment5ExecutionTransitionReducer(nowEpochMs = { now++ })

    @Test
    fun initialIntentAndDispatchTransitionsMatchTheCanonicalValidator() {
        val id = UUID.randomUUID()
        val initial = reducer.initial(id)
        assertNull(Experiment5ExecutionTransitionValidator.validate(null, initial.execution, initial.event))

        val intent = reducer.dispatchIntent(initial.execution)!!
        assertNull(Experiment5ExecutionTransitionValidator.validate(initial.execution, intent.execution, intent.event))

        val dispatched = reducer.dispatchAccepted(intent.execution)!!
        assertNull(Experiment5ExecutionTransitionValidator.validate(intent.execution, dispatched.execution, dispatched.event))
        assertEquals(Experiment5ExecutionState.DISPATCHED.name, dispatched.execution.state)
    }

    @Test
    fun preflightRejectionIsCanonicalAndPreservesNotStartedDispatchState() {
        val initial = reducer.initial(UUID.randomUUID())
        val rejected = reducer.preflightRejected(
            initial.execution,
            org.atlas.prototype.observability.taxonomy.DiagnosticCode.DISPATCH_REJECTED
        )!!
        assertNull(Experiment5ExecutionTransitionValidator.validate(initial.execution, rejected.execution, rejected.event))
        assertEquals(Experiment5ExecutionState.REJECTED.name, rejected.execution.state)
        assertEquals("NOT_STARTED", rejected.execution.dispatchState)
        assertEquals(EventOutcome.REJECTED, rejected.event.outcome)
        assertEquals(ExecutionPhase.TERMINAL, (rejected.event.payload as ExecutionAttributes).executionPhase)
    }

    @Test
    fun processRestartDistinguishesPreparingFromDispatchIntent() {
        val initial = reducer.initial(UUID.randomUUID())
        val preparingRecovery = reducer.recoveredAfterProcessRestart(initial.execution)!!
        assertNull(Experiment5ExecutionTransitionValidator.validate(initial.execution, preparingRecovery.execution, preparingRecovery.event))
        assertEquals(Experiment5ExecutionState.FAILED.name, preparingRecovery.execution.state)
        assertEquals("NOT_STARTED", preparingRecovery.execution.dispatchState)
        val intent = reducer.dispatchIntent(initial.execution)!!
        val intentRecovery = reducer.recoveredAfterProcessRestart(intent.execution)!!
        assertNull(Experiment5ExecutionTransitionValidator.validate(intent.execution, intentRecovery.execution, intentRecovery.event))
        assertEquals(Experiment5ExecutionState.UNKNOWN.name, intentRecovery.execution.state)
        assertEquals("NOT_STARTED", intentRecovery.execution.dispatchState)
    }

    @Test
    fun callbackWithoutExitCodeAcknowledgesButDoesNotCompleteExecution() {
        val initial = reducer.initial(UUID.randomUUID())
        val intent = reducer.dispatchIntent(initial.execution)!!
        val dispatched = reducer.dispatchAccepted(intent.execution)!!
        val callback = reducer.callbackReceived(dispatched.execution, exitCode = null)!!

        assertNull(Experiment5ExecutionTransitionValidator.validate(dispatched.execution, callback.execution, callback.event))
        assertEquals(Experiment5ExecutionState.UNKNOWN.name, callback.execution.state)
        assertEquals("ACKNOWLEDGED", callback.execution.dispatchState)
        assertEquals(EventOutcome.UNKNOWN, callback.event.outcome)
        assertEquals(ExecutionPhase.WAITING_CALLBACK, (callback.event.payload as ExecutionAttributes).executionPhase)
        assertNull(reducer.callbackReceived(callback.execution, exitCode = null))
    }

    @Test
    fun documentedAllowExternalAppsRejectionIsTerminalButOtherErrorsRemainUnknown() {
        val initial = reducer.initial(UUID.randomUUID())
        val intent = reducer.dispatchIntent(initial.execution)!!
        val dispatched = reducer.dispatchAccepted(intent.execution)!!

        val rejected = reducer.callbackReceived(
            dispatched.execution,
            exitCode = null,
            termuxErrorCode = 2,
            termuxErrorMessage = "Termux requires allow-external-apps to be true"
        )!!
        assertNull(Experiment5ExecutionTransitionValidator.validate(
            dispatched.execution, rejected.execution, rejected.event
        ))
        assertEquals(Experiment5ExecutionState.REJECTED.name, rejected.execution.state)
        assertEquals("REJECTED", rejected.execution.dispatchState)
        assertEquals(EventOutcome.REJECTED, rejected.event.outcome)
        assertEquals(org.atlas.prototype.observability.taxonomy.DiagnosticCode.DISPATCH_REJECTED,
            rejected.event.diagnosticCode)

        val ambiguous = reducer.callbackReceived(
            dispatched.execution,
            exitCode = null,
            termuxErrorCode = 2,
            termuxErrorMessage = "An unrelated Termux error"
        )!!
        assertNull(Experiment5ExecutionTransitionValidator.validate(
            dispatched.execution, ambiguous.execution, ambiguous.event
        ))
        assertEquals(Experiment5ExecutionState.UNKNOWN.name, ambiguous.execution.state)
        assertEquals("ACKNOWLEDGED", ambiguous.execution.dispatchState)

        val timedOut = reducer.timedOut(dispatched.execution, timeoutMs = 30_000L)!!
        val lateRejection = reducer.callbackReceived(
            timedOut.execution,
            exitCode = null,
            termuxErrorCode = 2,
            termuxErrorMessage = "allow-external-apps must be true"
        )!!
        assertNull(Experiment5ExecutionTransitionValidator.validate(
            timedOut.execution, lateRejection.execution, lateRejection.event
        ))
        assertEquals(Experiment5ExecutionState.REJECTED.name, lateRejection.execution.state)
    }

    @Test
    fun callbackBeforeTimeoutMakesLaterTimeoutACompleteNoOp() {
        val initial = reducer.initial(UUID.randomUUID())
        val intent = reducer.dispatchIntent(initial.execution)!!
        val dispatched = reducer.dispatchAccepted(intent.execution)!!
        val callback = reducer.callbackReceived(dispatched.execution, exitCode = null)!!

        assertNull(Experiment5ExecutionTransitionValidator.validate(dispatched.execution, callback.execution, callback.event))
        assertEquals("ACKNOWLEDGED", callback.execution.dispatchState)
        assertNull(reducer.timedOut(callback.execution, timeoutMs = 30_000L))
    }

    @Test
    fun callbackWithAuthoritativeExitCodeCompletesImmediately() {
        val initial = reducer.initial(UUID.randomUUID())
        val intent = reducer.dispatchIntent(initial.execution)!!
        val dispatched = reducer.dispatchAccepted(intent.execution)!!
        val callback = reducer.callbackReceived(dispatched.execution, exitCode = 0)!!

        assertNull(Experiment5ExecutionTransitionValidator.validate(dispatched.execution, callback.execution, callback.event))
        assertEquals(Experiment5ExecutionState.SUCCEEDED.name, callback.execution.state)
        assertEquals(0, callback.execution.exitCode)
        assertNull(reducer.timedOut(callback.execution, timeoutMs = 30_000L))
    }

    @Test
    fun callbackAfterTimeoutAcknowledgesWithoutRegressingUnknown() {
        val initial = reducer.initial(UUID.randomUUID())
        val intent = reducer.dispatchIntent(initial.execution)!!
        val dispatched = reducer.dispatchAccepted(intent.execution)!!
        val timeout = reducer.timedOut(dispatched.execution, timeoutMs = 30_000L)!!
        assertNull(Experiment5ExecutionTransitionValidator.validate(dispatched.execution, timeout.execution, timeout.event))

        val callback = reducer.callbackReceived(timeout.execution, exitCode = null)!!
        assertNull(Experiment5ExecutionTransitionValidator.validate(timeout.execution, callback.execution, callback.event))
        assertEquals(Experiment5ExecutionState.UNKNOWN.name, callback.execution.state)
        assertEquals("ACKNOWLEDGED", callback.execution.dispatchState)
    }

    @Test
    fun lateDispatchAcceptanceCannotRegressCallbackAcknowledgement() {
        val initial = reducer.initial(UUID.randomUUID())
        val intent = reducer.dispatchIntent(initial.execution)!!
        val callback = reducer.callbackReceived(intent.execution, exitCode = null)!!
        assertNull(reducer.dispatchAccepted(callback.execution))
    }

    @Test
    fun authoritativeExitCodeResolvesUnknownAndFirstTerminalStateIsImmutable() {
        val initial = reducer.initial(UUID.randomUUID())
        val intent = reducer.dispatchIntent(initial.execution)!!
        val dispatched = reducer.dispatchAccepted(intent.execution)!!
        val unknown = reducer.timedOut(dispatched.execution, 30_000L)!!
        val inspection = TermuxResultFileInspectionParser.inspect(
            completionMarkerPresent = true,
            stdout = "done",
            stderr = null,
            errmsg = null,
            exitCodeText = "0"
        )
        val terminal = reducer.resultFileRecovered(unknown.execution, inspection)!!
        assertNull(Experiment5ExecutionTransitionValidator.validate(unknown.execution, terminal.execution, terminal.event))
        assertEquals(Experiment5ExecutionState.SUCCEEDED.name, terminal.execution.state)
        assertEquals(0, terminal.execution.exitCode)
        assertNull(reducer.callbackReceived(terminal.execution, exitCode = 9))
    }

    @Test
    fun resultFileWithoutMarkerOrStrictIntegerExitCodeCannotResolveUnknown() {
        val initial = reducer.initial(UUID.randomUUID())
        val intent = reducer.dispatchIntent(initial.execution)!!
        val dispatched = reducer.dispatchAccepted(intent.execution)!!
        val unknown = reducer.timedOut(dispatched.execution, 30_000L)!!

        val noMarker = TermuxResultFileInspectionParser.inspect(true.not(), "out", null, null, "0")
        val malformed = TermuxResultFileInspectionParser.inspect(true, "out", null, null, "0x")
        assertNull(reducer.resultFileRecovered(unknown.execution, noMarker))
        assertNull(reducer.resultFileRecovered(unknown.execution, malformed))
        assertEquals(Experiment5ExecutionState.UNKNOWN.name, unknown.execution.state)
    }
}
