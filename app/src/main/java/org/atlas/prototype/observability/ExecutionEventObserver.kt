package org.atlas.prototype.observability

import org.atlas.prototype.observability.model.*
import org.atlas.prototype.observability.validation.AtlasEventValidator
import org.atlas.prototype.observability.validation.EventValidationResult
import java.util.UUID

/** In-memory observation boundary. Runtime composition defaults to the no-op implementation. */
fun interface ExecutionEventObserver {
    fun onEvent(event: AtlasEvent)
}

object NoOpExecutionEventObserver : ExecutionEventObserver {
    override fun onEvent(event: AtlasEvent) = Unit
}

/** Maps only categorical and numeric lifecycle metadata onto the existing v1 event contract. */
class SafeExecutionEventEmitter(private val observer: ExecutionEventObserver) {
    fun emit(
        executionId: String,
        eventType: EventType,
        source: ComponentCode,
        phase: EventPhase,
        outcome: EventOutcome? = null,
        executionPhase: ExecutionPhase,
        dispatchState: DispatchState,
        severity: EventSeverity = EventSeverity.INFO,
        timeoutMs: Long? = null,
        exitCode: Int? = null
    ) {
        val parsedId = runCatching { UUID.fromString(executionId) }.getOrNull() ?: return
        val event = AtlasEvent(
            eventId = UUID.randomUUID(),
            occurredAtEpochMs = System.currentTimeMillis().coerceAtLeast(1L),
            scope = EventScope.EXECUTION,
            eventType = eventType,
            source = source,
            executionId = parsedId,
            severity = severity,
            recordingClass = RecordingClass.P1,
            phase = phase,
            outcome = outcome,
            payload = ExecutionAttributes(
                adapterCode = AdapterCode.TERMUX_RUN_COMMAND,
                executionPhase = executionPhase,
                dispatchState = dispatchState,
                attempt = 0,
                timeoutMs = timeoutMs,
                exitCode = exitCode
            )
        )
        if (AtlasEventValidator.validate(event) != EventValidationResult.Valid) return
        runCatching { observer.onEvent(event) }
    }
}
