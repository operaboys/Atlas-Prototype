package org.atlas.prototype.observability.producer

import org.atlas.prototype.TermuxResultFileInspection
import org.atlas.prototype.TermuxResultOutcome
import org.atlas.prototype.infrastructure.persistence.Experiment5DispatchState
import org.atlas.prototype.infrastructure.persistence.Experiment5ExecutionEntity
import org.atlas.prototype.infrastructure.persistence.Experiment5ExecutionState
import org.atlas.prototype.observability.model.*
import org.atlas.prototype.observability.taxonomy.DiagnosticCode
import java.util.UUID

internal data class Experiment5ProjectionTransition(
    val execution: Experiment5ExecutionEntity,
    val event: AtlasEvent
)

/**
 * Pure mapping from authoritative Experiment 5 observations to canonical
 * Projection revisions. It performs no I/O, dispatch, or scheduling.
 */
internal class Experiment5ExecutionTransitionReducer(
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
    private val newEventId: () -> UUID = UUID::randomUUID
) {
    fun initial(executionId: UUID): Experiment5ProjectionTransition {
        val now = nowEpochMs()
        val execution = Experiment5ExecutionEntity(
            executionId = executionId.toString(),
            state = Experiment5ExecutionState.PREPARING.name,
            dispatchState = Experiment5DispatchState.NOT_STARTED.name,
            createdAtEpochMs = now,
            updatedAtEpochMs = now,
            revision = 1L
        )
        return transition(
            execution,
            eventType = EventType.EXECUTION_PHASE_CHANGED,
            phase = EventPhase.REQUESTED,
            outcome = EventOutcome.UNKNOWN,
            executionPhase = ExecutionPhase.PREPARING,
            dispatchState = DispatchState.NOT_STARTED
        )
    }

    fun dispatchIntent(current: Experiment5ExecutionEntity): Experiment5ProjectionTransition? {
        if (current.state != Experiment5ExecutionState.PREPARING.name ||
            current.dispatchState != Experiment5DispatchState.NOT_STARTED.name
        ) return null
        return next(
            current,
            Experiment5ExecutionState.DISPATCH_INTENT,
            Experiment5DispatchState.NOT_STARTED,
            EventType.EXECUTION_PHASE_CHANGED,
            EventPhase.DISPATCHING,
            EventOutcome.UNKNOWN,
            ExecutionPhase.DISPATCHING,
            DispatchState.NOT_STARTED
        )
    }

    fun preflightRejected(
        current: Experiment5ExecutionEntity,
        diagnosticCode: DiagnosticCode
    ): Experiment5ProjectionTransition? {
        if (current.state != Experiment5ExecutionState.PREPARING.name ||
            current.dispatchState != Experiment5DispatchState.NOT_STARTED.name
        ) return null
        return next(
            current,
            Experiment5ExecutionState.REJECTED,
            Experiment5DispatchState.NOT_STARTED,
            EventType.EXECUTION_PHASE_CHANGED,
            EventPhase.FAILED,
            EventOutcome.REJECTED,
            ExecutionPhase.TERMINAL,
            DispatchState.NOT_STARTED,
            severity = EventSeverity.WARNING,
            diagnosticCode = diagnosticCode
        )
    }

    fun dispatchAccepted(current: Experiment5ExecutionEntity): Experiment5ProjectionTransition? {
        if (current.state != Experiment5ExecutionState.DISPATCH_INTENT.name ||
            current.dispatchState != Experiment5DispatchState.NOT_STARTED.name
        ) return null
        return next(
            current,
            Experiment5ExecutionState.DISPATCHED,
            Experiment5DispatchState.DISPATCHED,
            EventType.EXECUTION_DISPATCHED,
            EventPhase.ACCEPTED,
            EventOutcome.UNKNOWN,
            ExecutionPhase.DISPATCHING,
            DispatchState.DISPATCHED
        )
    }

    fun dispatchRejected(
        current: Experiment5ExecutionEntity,
        securityRejection: Boolean
    ): Experiment5ProjectionTransition? {
        if (current.state != Experiment5ExecutionState.DISPATCH_INTENT.name) return null
        val code = if (securityRejection) DiagnosticCode.PERMISSION_DENIED else DiagnosticCode.DISPATCH_REJECTED
        return next(
            current,
            Experiment5ExecutionState.REJECTED,
            Experiment5DispatchState.REJECTED,
            EventType.EXECUTION_PHASE_CHANGED,
            EventPhase.FAILED,
            EventOutcome.REJECTED,
            ExecutionPhase.TERMINAL,
            DispatchState.REJECTED,
            severity = EventSeverity.WARNING,
            diagnosticCode = code
        )
    }

    /**
     * Process restart is an observation, never permission to replay a Termux command.
     * PREPARING proves DISPATCH_INTENT was not durably committed, so it is FAILED.
     * DISPATCH_INTENT is ambiguous and remains UNKNOWN. Neither path redispatches.
     */
    fun recoveredAfterProcessRestart(
        current: Experiment5ExecutionEntity
    ): Experiment5ProjectionTransition? = when (current.state) {
        Experiment5ExecutionState.PREPARING.name -> next(
            current,
            Experiment5ExecutionState.FAILED,
            Experiment5DispatchState.NOT_STARTED,
            EventType.EXECUTION_FAILED,
            EventPhase.FAILED,
            EventOutcome.FAILURE,
            ExecutionPhase.TERMINAL,
            DispatchState.NOT_STARTED,
            severity = EventSeverity.WARNING,
            diagnosticCode = DiagnosticCode.RECOVERY_UNKNOWN,
            source = ComponentCode.RECOVERY
        )
        Experiment5ExecutionState.DISPATCH_INTENT.name -> next(
            current,
            Experiment5ExecutionState.UNKNOWN,
            Experiment5DispatchState.NOT_STARTED,
            EventType.EXECUTION_PHASE_CHANGED,
            EventPhase.UNKNOWN,
            EventOutcome.UNKNOWN,
            ExecutionPhase.DISPATCHING,
            DispatchState.NOT_STARTED,
            severity = EventSeverity.WARNING,
            diagnosticCode = DiagnosticCode.RECOVERY_UNKNOWN,
            source = ComponentCode.RECOVERY
        )
        Experiment5ExecutionState.DISPATCHED.name -> next(
            current,
            Experiment5ExecutionState.UNKNOWN,
            Experiment5DispatchState.DISPATCHED,
            EventType.EXECUTION_PHASE_CHANGED,
            EventPhase.UNKNOWN,
            EventOutcome.UNKNOWN,
            ExecutionPhase.WAITING_CALLBACK,
            DispatchState.DISPATCHED,
            severity = EventSeverity.WARNING,
            diagnosticCode = DiagnosticCode.RECOVERY_UNKNOWN,
            source = ComponentCode.RECOVERY
        )
        else -> null
    }

    fun callbackReceived(
        current: Experiment5ExecutionEntity,
        exitCode: Int?,
        termuxErrorCode: Int? = null,
        termuxErrorMessage: String? = null
    ): Experiment5ProjectionTransition? {
        if (!current.isUnresolved()) return null
        if (exitCode == null &&
            isTermuxExternalAppsPolicyRejection(termuxErrorCode, termuxErrorMessage)
        ) {
            return next(
                current,
                Experiment5ExecutionState.REJECTED,
                Experiment5DispatchState.REJECTED,
                EventType.EXECUTION_PHASE_CHANGED,
                EventPhase.FAILED,
                EventOutcome.REJECTED,
                ExecutionPhase.TERMINAL,
                DispatchState.REJECTED,
                severity = EventSeverity.WARNING,
                diagnosticCode = DiagnosticCode.DISPATCH_REJECTED,
                source = ComponentCode.RESULT_RECEIVER
            )
        }
        if (exitCode == null) {
            if (current.dispatchState == Experiment5DispatchState.ACKNOWLEDGED.name) return null
            return next(
                current,
                Experiment5ExecutionState.UNKNOWN,
                Experiment5DispatchState.ACKNOWLEDGED,
                EventType.EXECUTION_PHASE_CHANGED,
                EventPhase.CALLBACK_RECEIVED,
                EventOutcome.UNKNOWN,
                ExecutionPhase.WAITING_CALLBACK,
                DispatchState.ACKNOWLEDGED
            )
        }
        return terminal(current, exitCode, ComponentCode.RESULT_RECEIVER)
    }

    fun timedOut(
        current: Experiment5ExecutionEntity,
        timeoutMs: Long
    ): Experiment5ProjectionTransition? {
        if (current.state != Experiment5ExecutionState.DISPATCHED.name ||
            current.dispatchState != Experiment5DispatchState.DISPATCHED.name ||
            timeoutMs <= 0L
        ) return null
        return next(
            current,
            Experiment5ExecutionState.UNKNOWN,
            Experiment5DispatchState.TIMED_OUT,
            EventType.EXECUTION_PHASE_CHANGED,
            EventPhase.UNKNOWN,
            EventOutcome.UNKNOWN,
            ExecutionPhase.WAITING_CALLBACK,
            DispatchState.TIMED_OUT,
            severity = EventSeverity.WARNING,
            diagnosticCode = DiagnosticCode.CALLBACK_TIMEOUT,
            timeoutMs = timeoutMs
        )
    }

    /** Display restoration alone is not reconciliation; only a valid exit code changes Projection. */
    fun resultFileRecovered(
        current: Experiment5ExecutionEntity,
        inspection: TermuxResultFileInspection
    ): Experiment5ProjectionTransition? {
        if (!inspection.completionMarkerPresent ||
            inspection.exitCode == null ||
            inspection.authoritativeOutcome == TermuxResultOutcome.UNKNOWN ||
            !current.isUnresolved()
        ) return null
        return terminal(current, inspection.exitCode, ComponentCode.RECOVERY)
    }

    private fun terminal(
        current: Experiment5ExecutionEntity,
        exitCode: Int,
        source: ComponentCode
    ): Experiment5ProjectionTransition {
        val success = exitCode == 0
        return next(
            current,
            if (success) Experiment5ExecutionState.SUCCEEDED else Experiment5ExecutionState.FAILED,
            Experiment5DispatchState.ACKNOWLEDGED,
            if (success) EventType.EXECUTION_COMPLETED else EventType.EXECUTION_FAILED,
            if (success) EventPhase.COMPLETED else EventPhase.FAILED,
            if (success) EventOutcome.SUCCESS else EventOutcome.FAILURE,
            ExecutionPhase.TERMINAL,
            DispatchState.ACKNOWLEDGED,
            severity = if (success) EventSeverity.INFO else EventSeverity.WARNING,
            diagnosticCode = if (success) null else DiagnosticCode.EXECUTION_FAILED,
            exitCode = exitCode,
            source = source
        )
    }

    private fun next(
        current: Experiment5ExecutionEntity,
        state: Experiment5ExecutionState,
        dispatchState: Experiment5DispatchState,
        eventType: EventType,
        phase: EventPhase,
        outcome: EventOutcome,
        executionPhase: ExecutionPhase,
        eventDispatchState: DispatchState,
        severity: EventSeverity = EventSeverity.INFO,
        diagnosticCode: DiagnosticCode? = null,
        timeoutMs: Long? = null,
        exitCode: Int? = null,
        source: ComponentCode = ComponentCode.TERMUX_IPC
    ): Experiment5ProjectionTransition {
        val updatedAt = maxOf(nowEpochMs(), current.updatedAtEpochMs)
        val execution = current.copy(
            state = state.name,
            dispatchState = dispatchState.name,
            updatedAtEpochMs = updatedAt,
            revision = current.revision + 1L,
            exitCode = exitCode,
            diagnosticCode = diagnosticCode?.name
        )
        return transition(
            execution, eventType, phase, outcome, executionPhase, eventDispatchState,
            severity, diagnosticCode, timeoutMs, exitCode, source
        )
    }

    private fun transition(
        execution: Experiment5ExecutionEntity,
        eventType: EventType,
        phase: EventPhase,
        outcome: EventOutcome,
        executionPhase: ExecutionPhase,
        dispatchState: DispatchState,
        severity: EventSeverity = EventSeverity.INFO,
        diagnosticCode: DiagnosticCode? = null,
        timeoutMs: Long? = null,
        exitCode: Int? = null,
        source: ComponentCode = ComponentCode.TERMUX_IPC
    ): Experiment5ProjectionTransition {
        val event = AtlasEvent(
            eventId = newEventId(),
            occurredAtEpochMs = nowEpochMs().coerceAtLeast(execution.createdAtEpochMs),
            scope = EventScope.EXECUTION,
            eventType = eventType,
            source = source,
            executionId = UUID.fromString(execution.executionId),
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
        return Experiment5ProjectionTransition(execution, event)
    }

    private fun Experiment5ExecutionEntity.isUnresolved(): Boolean =
        state == Experiment5ExecutionState.DISPATCH_INTENT.name ||
            state == Experiment5ExecutionState.DISPATCHED.name ||
            state == Experiment5ExecutionState.UNKNOWN.name
}


/**
 * Termux RUN_COMMAND error code 2 plus its explicit policy name identifies the
 * documented allow-external-apps rejection. The message is inspected, never persisted.
 */
internal fun isTermuxExternalAppsPolicyRejection(
    termuxErrorCode: Int?,
    termuxErrorMessage: String?
): Boolean =
    termuxErrorCode == 2 &&
        termuxErrorMessage?.contains("allow-external-apps", ignoreCase = true) == true
