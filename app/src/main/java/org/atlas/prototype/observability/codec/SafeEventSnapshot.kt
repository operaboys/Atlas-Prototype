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
            return try {
                // Copy caller-owned collections before validation. The validator must inspect
                // exactly the immutable values that the sinks will receive.
                val payload = event.payload
                val safePayload = if (payload is DiagnosticErrorAttributes) {
                    payload.copy(
                        causeKinds = Collections.unmodifiableList(ArrayList(payload.causeKinds)),
                        sanitizedFrames = Collections.unmodifiableList(ArrayList(payload.sanitizedFrames))
                    )
                } else {
                    payload
                }
                val snapshotEvent = event.copy(payload = safePayload)

                if (AtlasEventValidator.validate(snapshotEvent) !is EventValidationResult.Valid) {
                    SnapshotResult.Rejected(SnapshotRejection.INVALID_EVENT)
                } else if (!EventPrivacyPolicy.allowsP0P1Only(snapshotEvent)) {
                    SnapshotResult.Rejected(SnapshotRejection.PRIVACY_POLICY_REJECTED)
                } else {
                    SnapshotResult.Accepted(SafeEventSnapshot(snapshotEvent))
                }
            } catch (_: Exception) {
                // Copying or validating untrusted caller-owned metadata must fail closed.
                SnapshotResult.Rejected(SnapshotRejection.INVALID_EVENT)
            }
        }
    }
}
