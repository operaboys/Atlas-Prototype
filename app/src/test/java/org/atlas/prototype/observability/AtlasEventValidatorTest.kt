package org.atlas.prototype.observability

import org.atlas.prototype.observability.model.*
import org.atlas.prototype.observability.taxonomy.DiagnosticCode
import org.atlas.prototype.observability.validation.AtlasEventValidator
import org.atlas.prototype.observability.validation.EventValidationError
import org.atlas.prototype.observability.validation.EventValidationResult
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class AtlasEventValidatorTest {
    private fun event(
        scope: EventScope = EventScope.EXECUTION,
        actionId: UUID? = null,
        executionId: UUID? = UUID.randomUUID(),
        payload: EventPayload = ExecutionAttributes(AdapterCode.TERMUX_RUN_COMMAND, ExecutionPhase.RUNNING, DispatchState.DISPATCHED, 1)
    ) = AtlasEvent(
        eventId = UUID.randomUUID(),
        occurredAtEpochMs = 1_700_000_000_000,
        scope = scope,
        eventType = EventType.EXECUTION_PHASE_CHANGED,
        source = ComponentCode.TERMUX_ADAPTER,
        actionId = actionId,
        executionId = executionId,
        severity = EventSeverity.INFO,
        recordingClass = RecordingClass.DIAGNOSTIC,
        phase = EventPhase.EXECUTING,
        payload = payload
    )

    @Test fun acceptsValidExecutionEvent() {
        assertEquals(EventValidationResult.Valid, AtlasEventValidator.validate(event()))
    }

    @Test fun enforcesScopeIdentifiers() {
        val appInvalid = event(scope = EventScope.APPLICATION, executionId = UUID.randomUUID())
        assertEquals(EventValidationError.APPLICATION_SCOPE_IDS, (AtlasEventValidator.validate(appInvalid) as EventValidationResult.Invalid).reason)

        val actionInvalid = event(scope = EventScope.ACTION, actionId = null, executionId = null)
        assertEquals(EventValidationError.ACTION_SCOPE_IDS, (AtlasEventValidator.validate(actionInvalid) as EventValidationResult.Invalid).reason)

        val executionInvalid = event(scope = EventScope.EXECUTION, executionId = null)
        assertEquals(EventValidationError.EXECUTION_SCOPE_ID_MISSING, (AtlasEventValidator.validate(executionInvalid) as EventValidationResult.Invalid).reason)
    }

    @Test fun rejectsPayloadMismatchAndSelfParent() {
        val mismatch = event(payload = LifecycleAttributes(LifecycleKind.PROCESS_STARTED, ProcessState.CREATED))
        assertEquals(EventValidationError.PAYLOAD_TYPE_MISMATCH, (AtlasEventValidator.validate(mismatch) as EventValidationResult.Invalid).reason)

        val id = UUID.randomUUID()
        val selfParent = event().copy(eventId = id, parentEventId = id)
        assertEquals(EventValidationError.SELF_PARENT, (AtlasEventValidator.validate(selfParent) as EventValidationResult.Invalid).reason)
    }

    @Test fun keepsSeverityAndRecordingClassIndependentAndUnknownDistinct() {
        val e = event().copy(severity = EventSeverity.ERROR, recordingClass = RecordingClass.USER_VISIBLE, outcome = EventOutcome.UNKNOWN)
        assertEquals(EventValidationResult.Valid, AtlasEventValidator.validate(e))
        assertNotEquals(EventOutcome.FAILURE, e.outcome)
        assertEquals(DiagnosticCode.NONE, DiagnosticCode.NONE)
    }

    @Test fun rejectsContradictoryTerminalSemantics() {
        val rejected = event(
            scope = EventScope.ACTION,
            actionId = UUID.randomUUID(),
            executionId = null,
            payload = ActionAttributes(ActionKind.CREATE_DIRECTORY, ValidationResult.ACCEPTED)
        ).copy(eventType = EventType.ACTION_REJECTED)
        assertEquals(EventValidationError.INVALID_EVENT_SEMANTICS, (AtlasEventValidator.validate(rejected) as EventValidationResult.Invalid).reason)

        val falseSuccess = event().copy(eventType = EventType.EXECUTION_COMPLETED, outcome = EventOutcome.FAILURE)
        assertEquals(EventValidationError.INVALID_EVENT_SEMANTICS, (AtlasEventValidator.validate(falseSuccess) as EventValidationResult.Invalid).reason)
    }

    @Test fun rejectsCredentialShapedDiagnosticMethodTokens() {
        val invalid = event(
            payload = DiagnosticErrorAttributes(
                ExceptionKind.ILLEGAL_STATE, emptyList(),
                listOf(SanitizedStackFrame(ComponentCode.ACTION_ENGINE, "sk_live_private", 42)),
                DiagnosticCode.EXECUTION_FAILED, retryable = false
            )
        ).copy(eventType = EventType.DIAGNOSTIC_ERROR, diagnosticCode = DiagnosticCode.EXECUTION_FAILED)

        val result = AtlasEventValidator.validate(invalid)
        assertEquals(
            EventValidationError.INVALID_METHOD_TOKEN,
            (result as EventValidationResult.Invalid).reason
        )
    }

    @Test fun rejectsInvalidNumericMetadata() {
        val invalid = event(payload = ExecutionAttributes(AdapterCode.FAKE, ExecutionPhase.RUNNING, DispatchState.DISPATCHED, -1))
        assertEquals(EventValidationError.INVALID_NUMERIC_VALUE, (AtlasEventValidator.validate(invalid) as EventValidationResult.Invalid).reason)
    }
    @Test fun validatesOptionalProcessIdentityAsAnAtomicPair() {
        val identity = UUID.randomUUID()
        val valid = event(
            scope = EventScope.APPLICATION,
            actionId = null,
            executionId = null,
            payload = LifecycleAttributes(
                LifecycleKind.PROCESS_STARTED,
                ProcessState.CREATED,
                processId = 1234,
                processInstanceId = identity
            )
        ).copy(eventType = EventType.APP_LIFECYCLE, outcome = EventOutcome.NOT_APPLICABLE, phase = null)
        assertEquals(EventValidationResult.Valid, AtlasEventValidator.validate(valid))

        val missingInstance = valid.copy(
            payload = (valid.payload as LifecycleAttributes).copy(processInstanceId = null)
        )
        assertEquals(
            EventValidationError.INVALID_PROCESS_IDENTITY,
            (AtlasEventValidator.validate(missingInstance) as EventValidationResult.Invalid).reason
        )
        val invalidPid = valid.copy(
            payload = (valid.payload as LifecycleAttributes).copy(processId = 0)
        )
        assertEquals(
            EventValidationError.INVALID_PROCESS_IDENTITY,
            (AtlasEventValidator.validate(invalidPid) as EventValidationResult.Invalid).reason
        )
    }

}
