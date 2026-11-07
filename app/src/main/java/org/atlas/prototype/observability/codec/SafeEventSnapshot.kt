package org.atlas.prototype.observability.codec

import org.atlas.prototype.observability.model.AtlasEvent
import org.atlas.prototype.observability.model.DiagnosticErrorAttributes
import org.atlas.prototype.observability.privacy.EventPrivacyPolicy
import org.atlas.prototype.observability.validation.AtlasEventValidator
import org.atlas.prototype.observability.validation.EventValidationResult
import java.util.Collections

sealed interface SnapshotResult {
    data class Accepted(val snapshot: SafeEventSnapshot) : SnapshotResult
    data class Rejected(val reason: SnapshotRejection) : SnapshotResult
}

enum class SnapshotRejection { INVALID_EVENT, PRIVACY_POLICY_REJECTED }

class SafeEventSnapshot private constructor(val event: AtlasEvent) {
    companion object {
        fun capture(event: AtlasEvent): SnapshotResult {
            if (AtlasEventValidator.validate(event) !is EventValidationResult.Valid) {
                return SnapshotResult.Rejected(SnapshotRejection.INVALID_EVENT)
            }
            if (!EventPrivacyPolicy.allowsP0P1Only(event)) {
                return SnapshotResult.Rejected(SnapshotRejection.PRIVACY_POLICY_REJECTED)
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
