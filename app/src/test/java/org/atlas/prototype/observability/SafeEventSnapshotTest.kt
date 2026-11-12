package org.atlas.prototype.observability

import org.atlas.prototype.observability.codec.SafeEventSnapshot
import org.atlas.prototype.observability.codec.SnapshotRejection
import org.atlas.prototype.observability.codec.SnapshotResult
import org.atlas.prototype.observability.model.*
import org.atlas.prototype.observability.taxonomy.DiagnosticCode
import org.junit.Assert.*
import org.junit.Test
import java.util.AbstractList
import java.util.UUID

class SafeEventSnapshotTest {
    private fun event(recordingClass: RecordingClass) = AtlasEvent(
        eventId = UUID.randomUUID(),
        occurredAtEpochMs = 1_700_000_000_000,
        scope = EventScope.EXECUTION,
        eventType = EventType.DIAGNOSTIC_ERROR,
        source = ComponentCode.LOGGER,
        executionId = UUID.randomUUID(),
        severity = EventSeverity.ERROR,
        recordingClass = recordingClass,
        diagnosticCode = DiagnosticCode.EXECUTION_FAILED,
        payload = DiagnosticErrorAttributes(
            ExceptionKind.ILLEGAL_STATE,
            listOf(ExceptionKind.IO),
            listOf(SanitizedStackFrame(ComponentCode.ACTION_ENGINE, "dispatch", 42)),
            DiagnosticCode.EXECUTION_FAILED,
            retryable = false
        )
    )

    @Test fun recordingChannelsAreIndependentOfPrivacyClassification() {
        listOf(RecordingClass.USER_VISIBLE, RecordingClass.DIAGNOSTIC, RecordingClass.DEVELOPER_DEBUG).forEach { channel ->
            assertTrue("channel $channel must not act as a privacy filter", SafeEventSnapshot.capture(event(channel)) is SnapshotResult.Accepted)
        }
    }

    @Test fun acceptsFramesForEveryVerifiedInternalComponent() {
        val allowed = listOf(
            ComponentCode.APPLICATION, ComponentCode.UI, ComponentCode.ACTION_ENGINE,
            ComponentCode.RESULT_RECEIVER, ComponentCode.INFRASTRUCTURE, ComponentCode.ROOM,
            ComponentCode.RECOVERY, ComponentCode.CODEC, ComponentCode.FILE_SINK,
            ComponentCode.JOURNAL, ComponentCode.VALIDATOR, ComponentCode.LOGGER
        )
        allowed.forEach { component ->
            val candidate = event(RecordingClass.DIAGNOSTIC).copy(
                payload = DiagnosticErrorAttributes(
                    ExceptionKind.ILLEGAL_STATE, emptyList(),
                    listOf(SanitizedStackFrame(component, "dispatch", 42)),
                    DiagnosticCode.EXECUTION_FAILED, retryable = false
                )
            )
            assertTrue("verified component $component should be admitted",
                SafeEventSnapshot.capture(candidate) is SnapshotResult.Accepted)
        }
    }

    @Test fun rejectsFramesOutsidePrivacyAllowListForEveryRecordingChannel() {
        val disallowed = listOf(
            ComponentCode.TERMUX_ADAPTER, ComponentCode.TERMUX_IPC,
            ComponentCode.QUEUE, ComponentCode.UNKNOWN
        )
        listOf(
            RecordingClass.USER_VISIBLE,
            RecordingClass.DIAGNOSTIC,
            RecordingClass.DEVELOPER_DEBUG
        ).forEach { channel ->
            disallowed.forEach { component ->
                val unsafe = event(channel).copy(
                    payload = DiagnosticErrorAttributes(
                        ExceptionKind.ILLEGAL_STATE, emptyList(),
                        listOf(SanitizedStackFrame(component, "dispatch", 42)),
                        DiagnosticCode.EXECUTION_FAILED, retryable = false
                    )
                )
                assertEquals(
                    "privacy policy must reject $component for $channel",
                    SnapshotResult.Rejected(SnapshotRejection.PRIVACY_POLICY_REJECTED),
                    SafeEventSnapshot.capture(unsafe)
                )
            }
        }
    }

    @Test fun rejectsCredentialShapedMethodTokens() {
        val unsafe = event(RecordingClass.DIAGNOSTIC).copy(
            payload = DiagnosticErrorAttributes(
                ExceptionKind.ILLEGAL_STATE, emptyList(),
                listOf(SanitizedStackFrame(ComponentCode.ACTION_ENGINE, "sk_live_private", 42)),
                DiagnosticCode.EXECUTION_FAILED, retryable = false
            )
        )
        assertEquals(
            SnapshotRejection.INVALID_EVENT,
            (SafeEventSnapshot.capture(unsafe) as SnapshotResult.Rejected).reason
        )
    }

    @Test fun snapshotDefensivelyCopiesDiagnosticLists() {
        val causes = mutableListOf(ExceptionKind.IO)
        val original = event(RecordingClass.DIAGNOSTIC).copy(
            payload = DiagnosticErrorAttributes(
                ExceptionKind.ILLEGAL_STATE, causes, emptyList(), DiagnosticCode.EXECUTION_FAILED, false
            )
        )
        val snapshot = (SafeEventSnapshot.capture(original) as SnapshotResult.Accepted).snapshot
        causes.add(ExceptionKind.SECURITY)
        val captured = snapshot.event.payload as DiagnosticErrorAttributes
        assertEquals(listOf(ExceptionKind.IO), captured.causeKinds)
    }

    @Test fun validatesTheDefensiveCopyNotTheMutableCallerList() {
        val valid = SanitizedStackFrame(ComponentCode.ACTION_ENGINE, "dispatch", 42)
        val invalid = SanitizedStackFrame(ComponentCode.ACTION_ENGINE, "dispatch!", 42)
        val backing = mutableListOf(valid)
        var mutationApplied = false
        val racingFrames = object : AbstractList<SanitizedStackFrame>() {
            override val size: Int get() = backing.size
            override fun get(index: Int): SanitizedStackFrame = backing[index]

            override fun iterator(): MutableIterator<SanitizedStackFrame> = object : MutableIterator<SanitizedStackFrame> {
                private var index = 0

                override fun hasNext(): Boolean {
                    val hasNext = index < backing.size
                    if (!hasNext && !mutationApplied) {
                        // Simulate a caller mutation immediately after a consumer has
                        // read the last valid element but before it finishes iterating.
                        backing[0] = invalid
                        mutationApplied = true
                    }
                    return hasNext
                }

                override fun next(): SanitizedStackFrame {
                    if (!hasNext()) throw NoSuchElementException()
                    return backing[index++]
                }

                override fun remove() {
                    throw UnsupportedOperationException("remove")
                }
            }
        }
        val original = event(RecordingClass.DIAGNOSTIC).copy(
            payload = DiagnosticErrorAttributes(
                ExceptionKind.ILLEGAL_STATE,
                emptyList(),
                racingFrames,
                DiagnosticCode.EXECUTION_FAILED,
                retryable = false
            )
        )

        val result = SafeEventSnapshot.capture(original)
        assertTrue(result is SnapshotResult.Accepted)
        val captured = (result as SnapshotResult.Accepted).snapshot.event.payload as DiagnosticErrorAttributes
        assertEquals("dispatch", captured.sanitizedFrames.single().methodToken)
        assertEquals("dispatch!", backing.single().methodToken)
    }

    @Test fun rejectsWhenDefensiveCopyThrows() {
        val throwingFrames = object : AbstractList<SanitizedStackFrame>() {
            override val size: Int get() = 1
            override fun get(index: Int): SanitizedStackFrame =
                throw IllegalStateException("untrusted collection failure")
        }
        val original = event(RecordingClass.DIAGNOSTIC).copy(
            payload = DiagnosticErrorAttributes(
                ExceptionKind.ILLEGAL_STATE,
                emptyList(),
                throwingFrames,
                DiagnosticCode.EXECUTION_FAILED,
                retryable = false
            )
        )

        assertEquals(
            SnapshotRejection.INVALID_EVENT,
            (SafeEventSnapshot.capture(original) as SnapshotResult.Rejected).reason
        )
    }
}
