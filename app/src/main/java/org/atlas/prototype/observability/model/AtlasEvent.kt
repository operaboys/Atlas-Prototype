package org.atlas.prototype.observability.model

import java.util.UUID

data class AtlasEvent(
    val contractVersion: Int = CURRENT_CONTRACT_VERSION,
    val eventId: UUID,
    val occurredAtEpochMs: Long,
    val scope: EventScope,
    val eventType: EventType,
    val source: ComponentCode,
    val parentEventId: UUID? = null,
    val actionId: UUID? = null,
    val executionId: UUID? = null,
    val severity: EventSeverity,
    val recordingClass: RecordingClass,
    val phase: EventPhase? = null,
    val outcome: EventOutcome? = null,
    val diagnosticCode: DiagnosticCode? = null,
    val payload: EventPayload
) {
    companion object { const val CURRENT_CONTRACT_VERSION = 1 }
}
