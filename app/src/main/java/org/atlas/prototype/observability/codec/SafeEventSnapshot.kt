package org.atlas.prototype.observability.codec

import org.atlas.prototype.observability.model.AtlasEvent
import org.atlas.prototype.observability.model.DiagnosticErrorAttributes
import org.atlas.prototype.observability.model.RecordingClass
import org.atlas.prototype.observability.validation.AtlasEventValidator
import org.atlas.prototype.observability.validation.EventValidationError
import org.atlas.prototype.observability.validation.EventValidationResult
import java.util.Collections

sealed interface SnapshotResult {
    data class Accepted(val snapshot: SafeEventSnapshot) : SnapshotResult
    data class Rejected(val reason: SnapshotRejection) : SnapshotResult
}

enum class SnapshotRejection { INVALID_EVENT, NON_DIAGNOSTIC_RECORDING_CLASS }

class SafeEventSnapshot private constructor(val event: AtlasEvent) {
    companion object {
        fun capture(event: AtlasEvent): SnapshotResult {
            if (event.recordingClass == RecordingClass.P2 || event.recordingClass == RecordingClass.P3) {
                return SnapshotResult.Rejected(SnapshotRejection.NON_DIAGNOSTIC_RECORDING_CLASS)
            }
            if (AtlasEventValidator.validate(event) !is EventValidationResult.Valid) {
                return SnapshotResult.Rejected(SnapshotRejection.INVALID_EVENT)
            }
            val payload = event.payload
            val safePayload = if (payload is DiagnosticErrorAttributes) {
                payload.copy(
                    causeKinds = Collections.unmodifiableList(ArrayList(payload.causeKinds)),
                    sanitizedFrames = Collections.unmodifiableList(ArrayList(payload.sanitizedFrames))
                )
            } else payload
            return SnapshotResult.Accepted(SafeEventSnapshot(event.copy(payload = safePayload)))
        }
    }
}
