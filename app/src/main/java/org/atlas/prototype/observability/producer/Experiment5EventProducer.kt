package org.atlas.prototype.observability.producer

import org.atlas.prototype.observability.model.*
import org.atlas.prototype.observability.diagnostics.ThrowableSanitizer
import org.atlas.prototype.observability.taxonomy.DiagnosticCode
import java.util.UUID

fun interface AtlasEventEmitter {
    fun emit(event: AtlasEvent)
}

object NoOpAtlasEventEmitter : AtlasEventEmitter {
    override fun emit(event: AtlasEvent) = Unit
}

/**
 * Typed, best-effort event producer for the prototype's Experiment 5 direct
 * Termux RUN_COMMAND path. It has no storage dependency and defaults to no-op.
 *
 * Inputs are deliberately restricted to UUIDs, enums, booleans and numeric
 * metadata. Command text, output, paths, URIs and exception messages cannot
 * enter this API.
 */
class Experiment5EventProducer(
    private val emitter: AtlasEventEmitter = NoOpAtlasEventEmitter,
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
    private val newEventId: () -> UUID = UUID::randomUUID,
    private val processId: Int? = null,
    private val processInstanceId: UUID? = null
) {
    /** Previous foreground process ended without an observed background transition. */
    fun previousTerminationUnobserved() =
        emitLifecycle(LifecycleKind.PROCESS_RECREATED, ProcessState.CREATED)

    fun processStarted() {
        emitLifecycle(LifecycleKind.PROCESS_STARTED, ProcessState.CREATED)
    }

    fun foregroundObserved() {
        emitLifecycle(LifecycleKind.FOREGROUND, ProcessState.ACTIVE)
    }

    fun backgroundObserved() {
        emitLifecycle(LifecycleKind.BACKGROUND, ProcessState.ACTIVE)
    }

    fun diagnosticError(
        executionId: UUID,
        source: ComponentCode,
        throwable: Throwable,
        diagnosticCode: DiagnosticCode,
        retryable: Boolean
    ) = emit(
        AtlasEvent(
            eventId = newEventId(),
            occurredAtEpochMs = nowEpochMs(),
            scope = EventScope.EXECUTION,
            eventType = EventType.DIAGNOSTIC_ERROR,
            source = source,
            executionId = executionId,
            severity = EventSeverity.ERROR,
            recordingClass = RecordingClass.DIAGNOSTIC,
            phase = EventPhase.FAILED,
            outcome = EventOutcome.FAILURE,
            diagnosticCode = diagnosticCode,
            payload = ThrowableSanitizer.sanitize(throwable, diagnosticCode, retryable)
        )
    )

    fun applicationDiagnosticError(
        source: ComponentCode,
        throwable: Throwable,
        diagnosticCode: DiagnosticCode,
        retryable: Boolean
    ) = emit(
        AtlasEvent(
            eventId = newEventId(),
            occurredAtEpochMs = nowEpochMs(),
            scope = EventScope.APPLICATION,
            eventType = EventType.DIAGNOSTIC_ERROR,
            source = source,
            severity = EventSeverity.ERROR,
            recordingClass = RecordingClass.DIAGNOSTIC,
            phase = EventPhase.FAILED,
            outcome = EventOutcome.FAILURE,
            diagnosticCode = diagnosticCode,
            payload = ThrowableSanitizer.sanitize(throwable, diagnosticCode, retryable)
        )
    )
    fun requestStarted(executionId: UUID) = emitExecution(
        executionId = executionId,
        eventType = EventType.EXECUTION_PHASE_CHANGED,
        phase = EventPhase.REQUESTED,
        executionPhase = ExecutionPhase.PREPARING,
        dispatchState = DispatchState.NOT_STARTED,
        outcome = EventOutcome.UNKNOWN
    )

    fun termuxInstalled(executionId: UUID, available: Boolean) = emitIntegrationCheck(
        executionId,
        IntegrationCheckCode.TERMUX_INSTALLED,
        if (available) CheckOutcome.AVAILABLE else CheckOutcome.UNAVAILABLE,
        CapabilityCode.RUN_COMMAND
    )

    fun runCommandServiceAvailable(executionId: UUID, available: Boolean) = emitIntegrationCheck(
        executionId,
        IntegrationCheckCode.RUN_COMMAND_CAPABILITY,
        if (available) CheckOutcome.AVAILABLE else CheckOutcome.UNAVAILABLE,
        CapabilityCode.RUN_COMMAND
    )

    fun runCommandPermissionGranted(executionId: UUID, granted: Boolean) = emitIntegrationCheck(
        executionId,
        IntegrationCheckCode.PERMISSION_STATE,
        if (granted) CheckOutcome.GRANTED else CheckOutcome.DENIED,
        CapabilityCode.RUN_COMMAND
    )

    /** A second RUN_COMMAND action is rejected before an Execution is admitted or dispatched. */
    fun alreadyRunningRejected(actionId: UUID) = emit(
        AtlasEvent(
            eventId = newEventId(),
            occurredAtEpochMs = nowEpochMs(),
            scope = EventScope.ACTION,
            eventType = EventType.ACTION_REJECTED,
            source = ComponentCode.UI,
            actionId = actionId,
            severity = EventSeverity.WARNING,
            recordingClass = RecordingClass.DIAGNOSTIC,
            outcome = EventOutcome.REJECTED,
            diagnosticCode = DiagnosticCode.EXECUTION_ALREADY_RUNNING,
            payload = ActionAttributes(
                actionKind = ActionKind.RUN_COMMAND,
                validationResult = ValidationResult.REJECTED,
                rejectionCode = DiagnosticCode.EXECUTION_ALREADY_RUNNING
            )
        )
    )

    /** A preparation/preflight failure before Android was asked to dispatch anything. */
    fun preparationRejected(executionId: UUID, diagnosticCode: DiagnosticCode) = emitExecution(
        executionId = executionId,
        eventType = EventType.EXECUTION_PHASE_CHANGED,
        phase = EventPhase.FAILED,
        executionPhase = ExecutionPhase.TERMINAL,
        dispatchState = DispatchState.NOT_STARTED,
        outcome = EventOutcome.REJECTED,
        severity = EventSeverity.WARNING,
        diagnosticCode = diagnosticCode
    )

    fun dispatchAttempted(executionId: UUID) = emitExecution(
        executionId = executionId,
        eventType = EventType.EXECUTION_PHASE_CHANGED,
        phase = EventPhase.DISPATCHING,
        executionPhase = ExecutionPhase.DISPATCHING,
        dispatchState = DispatchState.NOT_STARTED,
        outcome = EventOutcome.UNKNOWN
    )

    /** Android accepted the service-start request; this is not proof Termux executed it. */
    fun dispatchAccepted(executionId: UUID) = emitExecution(
        executionId = executionId,
        eventType = EventType.EXECUTION_DISPATCHED,
        phase = EventPhase.ACCEPTED,
        executionPhase = ExecutionPhase.DISPATCHING,
        dispatchState = DispatchState.DISPATCHED,
        outcome = EventOutcome.UNKNOWN
    )

    fun dispatchRejected(executionId: UUID, securityRejection: Boolean) = emitExecution(
        executionId = executionId,
        eventType = EventType.EXECUTION_PHASE_CHANGED,
        phase = EventPhase.FAILED,
        executionPhase = ExecutionPhase.TERMINAL,
        dispatchState = DispatchState.REJECTED,
        outcome = EventOutcome.REJECTED,
        severity = EventSeverity.WARNING,
        diagnosticCode = if (securityRejection) DiagnosticCode.PERMISSION_DENIED else DiagnosticCode.DISPATCH_REJECTED
    )

    /** Records callback receipt only; terminal execution success/failure is emitted separately. */
    fun callbackReceived(executionId: UUID, resultRecognized: Boolean, exitCode: Int?) = emitExecution(
        executionId = executionId,
        eventType = EventType.EXECUTION_PHASE_CHANGED,
        phase = EventPhase.CALLBACK_RECEIVED,
        executionPhase = ExecutionPhase.WAITING_CALLBACK,
        dispatchState = DispatchState.ACKNOWLEDGED,
        // Receipt is non-terminal even when an exit code is present; executionFinished owns the outcome.
        outcome = EventOutcome.UNKNOWN,
        exitCode = exitCode,
        diagnosticCode = if (resultRecognized) null else DiagnosticCode.CODEC_INVALID_EVENT
    )

    /** A terminal execution result is emitted only when Termux supplied an exit code. */
    fun executionFinished(executionId: UUID, exitCode: Int?) {
        if (exitCode == null) return
        if (exitCode == 0) {
            emitExecution(
                executionId = executionId,
                eventType = EventType.EXECUTION_COMPLETED,
                phase = EventPhase.COMPLETED,
                executionPhase = ExecutionPhase.TERMINAL,
                dispatchState = DispatchState.ACKNOWLEDGED,
                outcome = EventOutcome.SUCCESS,
                exitCode = exitCode
            )
        } else {
            emitExecution(
                executionId = executionId,
                eventType = EventType.EXECUTION_FAILED,
                phase = EventPhase.FAILED,
                executionPhase = ExecutionPhase.TERMINAL,
                dispatchState = DispatchState.ACKNOWLEDGED,
                outcome = EventOutcome.FAILURE,
                severity = EventSeverity.WARNING,
                diagnosticCode = DiagnosticCode.EXECUTION_FAILED,
                exitCode = exitCode
            )
        }
    }

    fun timedOut(executionId: UUID, timeoutMs: Long) = emitExecution(
        executionId = executionId,
        eventType = EventType.EXECUTION_PHASE_CHANGED,
        phase = EventPhase.UNKNOWN,
        executionPhase = ExecutionPhase.WAITING_CALLBACK,
        dispatchState = DispatchState.TIMED_OUT,
        outcome = EventOutcome.UNKNOWN,
        severity = EventSeverity.WARNING,
        diagnosticCode = DiagnosticCode.CALLBACK_TIMEOUT,
        timeoutMs = timeoutMs
    )

    /** Supplementary File-Sink observation; it does not change the ACKNOWLEDGED Projection. */
    fun acknowledgedCallbackTimedOut(executionId: UUID, timeoutMs: Long) = emitExecution(
        executionId = executionId,
        eventType = EventType.EXECUTION_PHASE_CHANGED,
        phase = EventPhase.UNKNOWN,
        executionPhase = ExecutionPhase.WAITING_CALLBACK,
        dispatchState = DispatchState.ACKNOWLEDGED,
        outcome = EventOutcome.UNKNOWN,
        severity = EventSeverity.WARNING,
        diagnosticCode = DiagnosticCode.CALLBACK_TIMEOUT,
        timeoutMs = timeoutMs
    )

    fun resultRecovery(executionId: UUID, recovered: Boolean) {
        emit(
            AtlasEvent(
                eventId = newEventId(),
                occurredAtEpochMs = nowEpochMs(),
                scope = EventScope.EXECUTION,
                eventType = EventType.RECOVERY_PERFORMED,
                source = ComponentCode.RECOVERY,
                executionId = executionId,
                severity = EventSeverity.INFO,
                recordingClass = RecordingClass.DIAGNOSTIC,
                phase = if (recovered) EventPhase.RECOVERED else EventPhase.RECOVERING,
                outcome = if (recovered) EventOutcome.SUCCESS else EventOutcome.UNKNOWN,
                diagnosticCode = if (recovered) null else DiagnosticCode.RECOVERY_UNKNOWN,
                payload = RecoveryAttributes(
                    recoveryStage = RecoveryStage.RESULT_RECOVERY,
                    recoveryDecision = if (recovered) RecoveryDecision.RESTORED else RecoveryDecision.SKIPPED,
                    inspectedCount = 1,
                    // File/display restoration is not a Projection transition.
                    reconciledCount = 0
                )
            )
        )
    }

    private fun emitIntegrationCheck(
        executionId: UUID,
        checkCode: IntegrationCheckCode,
        checkOutcome: CheckOutcome,
        capabilityCode: CapabilityCode
    ) = emit(
        AtlasEvent(
            eventId = newEventId(),
            occurredAtEpochMs = nowEpochMs(),
            scope = EventScope.EXECUTION,
            eventType = EventType.INTEGRATION_CHECKED,
            source = ComponentCode.TERMUX_IPC,
            executionId = executionId,
            severity = if (checkOutcome == CheckOutcome.DENIED || checkOutcome == CheckOutcome.UNAVAILABLE) EventSeverity.WARNING else EventSeverity.INFO,
            recordingClass = RecordingClass.DIAGNOSTIC,
            phase = EventPhase.VALIDATING,
            outcome = when (checkOutcome) {
                CheckOutcome.AVAILABLE, CheckOutcome.GRANTED -> EventOutcome.SUCCESS
                CheckOutcome.UNAVAILABLE, CheckOutcome.DENIED -> EventOutcome.REJECTED
                CheckOutcome.UNKNOWN -> EventOutcome.UNKNOWN
            },
            diagnosticCode = if (checkOutcome == CheckOutcome.DENIED || checkOutcome == CheckOutcome.UNAVAILABLE) {
                DiagnosticCode.INTEGRATION_CHECK_FAILED
            } else null,
            payload = IntegrationCheckAttributes(checkCode, checkOutcome, capabilityCode)
        )
    )

    private fun emitLifecycle(kind: LifecycleKind, state: ProcessState) = emit(
        AtlasEvent(
            eventId = newEventId(),
            occurredAtEpochMs = nowEpochMs(),
            scope = EventScope.APPLICATION,
            eventType = EventType.APP_LIFECYCLE,
            source = ComponentCode.APPLICATION,
            severity = EventSeverity.INFO,
            recordingClass = RecordingClass.DIAGNOSTIC,
            phase = null,
            outcome = EventOutcome.NOT_APPLICABLE,
            payload = LifecycleAttributes(kind, state, processId, processInstanceId)
        )
    )

    private fun emitExecution(
        executionId: UUID,
        eventType: EventType,
        phase: EventPhase,
        executionPhase: ExecutionPhase,
        dispatchState: DispatchState,
        outcome: EventOutcome? = null,
        severity: EventSeverity = EventSeverity.INFO,
        diagnosticCode: DiagnosticCode? = null,
        timeoutMs: Long? = null,
        exitCode: Int? = null
    ) = emit(
        AtlasEvent(
            eventId = newEventId(),
            occurredAtEpochMs = nowEpochMs(),
            scope = EventScope.EXECUTION,
            eventType = eventType,
            source = ComponentCode.TERMUX_IPC,
            executionId = executionId,
            severity = severity,
            recordingClass = RecordingClass.DIAGNOSTIC,
            phase = phase,
            outcome = outcome,
            diagnosticCode = diagnosticCode,
            payload = ExecutionAttributes(
                adapterCode = AdapterCode.TERMUX_RUN_COMMAND,
                executionPhase = executionPhase,
                dispatchState = dispatchState,
                attempt = 1,
                timeoutMs = timeoutMs,
                exitCode = exitCode
            )
        )
    )

    private fun emit(event: AtlasEvent) {
        // Telemetry must never change the Termux action's result or control flow.
        try {
            emitter.emit(event)
        } catch (_: Exception) {
            // Best effort only. The initial runtime emitter is deliberately no-op.
        }
    }
}

/** Shared runtime entry point; persistence and sink composition are intentionally absent. */
object Experiment5Telemetry {
    /** Runtime remains no-op by default; internal replacement exists for isolated wiring tests. */
    @Volatile
    var producer: Experiment5EventProducer = Experiment5EventProducer()
        internal set
}
