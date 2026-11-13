package org.atlas.prototype.observability.validation

import org.atlas.prototype.observability.model.*
import org.atlas.prototype.observability.privacy.SafeMethodTokenPolicy
import java.util.UUID

enum class EventValidationError {
    UNSUPPORTED_VERSION, INVALID_TIMESTAMP, SELF_PARENT, APPLICATION_SCOPE_IDS,
    ACTION_SCOPE_IDS, EXECUTION_SCOPE_ID_MISSING, PAYLOAD_TYPE_MISMATCH,
    INVALID_NUMERIC_VALUE, INVALID_PROCESS_IDENTITY, INVALID_DIAGNOSTIC_METADATA, INVALID_METHOD_TOKEN, INVALID_EVENT_SEMANTICS, DIAGNOSTIC_CODE_MISMATCH
}

sealed interface EventValidationResult {
    data object Valid : EventValidationResult
    data class Invalid(val reason: EventValidationError) : EventValidationResult
}

object AtlasEventValidator {
    fun validate(event: AtlasEvent): EventValidationResult {
        if (event.contractVersion != AtlasEvent.CURRENT_CONTRACT_VERSION) return invalid(EventValidationError.UNSUPPORTED_VERSION)
        if (event.occurredAtEpochMs <= 0L) return invalid(EventValidationError.INVALID_TIMESTAMP)
        if (event.parentEventId == event.eventId) return invalid(EventValidationError.SELF_PARENT)

        when (event.scope) {
            EventScope.APPLICATION -> if (event.actionId != null || event.executionId != null) {
                return invalid(EventValidationError.APPLICATION_SCOPE_IDS)
            }
            EventScope.ACTION -> if (event.actionId == null || event.executionId != null) {
                return invalid(EventValidationError.ACTION_SCOPE_IDS)
            }
            EventScope.EXECUTION -> if (event.executionId == null) {
                return invalid(EventValidationError.EXECUTION_SCOPE_ID_MISSING)
            }
        }

        if (event.eventType.payloadKind != event.payload.kind) return invalid(EventValidationError.PAYLOAD_TYPE_MISMATCH)
        when (event.eventType) {
            EventType.ACTION_REJECTED -> {
                val action = event.payload as? ActionAttributes ?: return invalid(EventValidationError.INVALID_EVENT_SEMANTICS)
                if (action.validationResult != ValidationResult.REJECTED || action.rejectionCode == null) {
                    return invalid(EventValidationError.INVALID_EVENT_SEMANTICS)
                }
            }
            EventType.EXECUTION_COMPLETED -> if (event.outcome != EventOutcome.SUCCESS) {
                return invalid(EventValidationError.INVALID_EVENT_SEMANTICS)
            }
            EventType.EXECUTION_FAILED -> if (event.outcome != EventOutcome.FAILURE) {
                return invalid(EventValidationError.INVALID_EVENT_SEMANTICS)
            }
            else -> Unit
        }

        when (val payload = event.payload) {
            is LifecycleAttributes -> if ((payload.processId == null) != (payload.processInstanceId == null) ||
                (payload.processId != null && payload.processId <= 0)
            ) return invalid(EventValidationError.INVALID_PROCESS_IDENTITY)
            is ExecutionAttributes -> if (payload.attempt < 0 || (payload.timeoutMs != null && payload.timeoutMs < 0L)) {
                return invalid(EventValidationError.INVALID_NUMERIC_VALUE)
            }
            is RecoveryAttributes -> if (payload.inspectedCount < 0 || payload.reconciledCount < 0 ||
                payload.reconciledCount > payload.inspectedCount) {
                return invalid(EventValidationError.INVALID_NUMERIC_VALUE)
            }
            is DiagnosticErrorAttributes -> {
                if (event.diagnosticCode != payload.diagnosticCode) return invalid(EventValidationError.DIAGNOSTIC_CODE_MISMATCH)
                if (payload.causeKinds.size > 16 || payload.sanitizedFrames.size > 32) {
                    return invalid(EventValidationError.INVALID_DIAGNOSTIC_METADATA)
                }
                if (payload.sanitizedFrames.any {
                    it.lineNumber < 0 || !SafeMethodTokenPolicy.allows(it.methodToken)
                }) return invalid(EventValidationError.INVALID_METHOD_TOKEN)
            }
            is StorageOperationAttributes -> if (payload.durationMs < 0L) return invalid(EventValidationError.INVALID_NUMERIC_VALUE)
            is QueueHealthAttributes -> if (payload.droppedCount < 0L) return invalid(EventValidationError.INVALID_NUMERIC_VALUE)
            is PerformanceAttributes -> if (payload.durationMs < 0L) return invalid(EventValidationError.INVALID_NUMERIC_VALUE)
            else -> Unit
        }
        return EventValidationResult.Valid
    }

    private fun invalid(reason: EventValidationError) = EventValidationResult.Invalid(reason)
}
