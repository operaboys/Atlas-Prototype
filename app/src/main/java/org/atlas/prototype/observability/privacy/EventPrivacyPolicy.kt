package org.atlas.prototype.observability.privacy

import org.atlas.prototype.observability.model.*

/**
 * Enforces the v1 P0/P1 field boundary independently of RecordingClass.
 *
 * The closed payload taxonomy contains only enums, opaque IDs, booleans and
 * bounded numeric metadata (P0/P1). Sanitized frames are P1 only when their
 * component and method token satisfy the explicit technical allow-list.
 * P2/P3 values have no representation in this event payload model.
 */
object EventPrivacyPolicy {
    private val allowedFrameComponents = setOf(
        ComponentCode.APPLICATION, ComponentCode.UI, ComponentCode.ACTION_ENGINE,
        ComponentCode.INFRASTRUCTURE, ComponentCode.ROOM, ComponentCode.LOGGER
    )
    private val methodTokenPattern = Regex("[A-Za-z][A-Za-z0-9_]{0,63}")

    fun allowsP0P1Only(event: AtlasEvent): Boolean = when (val payload = event.payload) {
        is LifecycleAttributes -> true
        is ActionAttributes -> true
        is ExecutionAttributes -> true
        is IntegrationCheckAttributes -> true
        is RecoveryAttributes -> true
        is DiagnosticErrorAttributes -> payload.sanitizedFrames.all { frame ->
            frame.componentCode in allowedFrameComponents &&
                methodTokenPattern.matches(frame.methodToken) && frame.lineNumber >= 0
        }
        is StorageOperationAttributes -> true
        is QueueHealthAttributes -> true
        is PerformanceAttributes -> true
    }
}
