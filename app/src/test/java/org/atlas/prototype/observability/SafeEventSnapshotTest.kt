package org.atlas.prototype.observability

import org.atlas.prototype.observability.codec.SafeEventSnapshot
import org.atlas.prototype.observability.codec.SnapshotRejection
import org.atlas.prototype.observability.codec.SnapshotResult
import org.atlas.prototype.observability.model.*
import org.atlas.prototype.observability.taxonomy.DiagnosticCode
import org.junit.Assert.*
import org.junit.Test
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

    @Test fun recordingChannelsAreIndependentFromPrivacyClassification() {
        RecordingClass.values().forEach { channel ->
            assertTrue("Safe P0/P1 event rejected for $channel", SafeEventSnapshot.capture(event(channel)) is SnapshotResult.Accepted)
        }
    }

    @Test fun rejectsUnapprovedStructuredFrameMetadata() {
        val invalidFrameEvent = event(RecordingClass.DIAGNOSTIC).copy(
            payload = DiagnosticErrorAttributes(
                ExceptionKind.ILLEGAL_STATE,
                emptyList(),
                listOf(SanitizedStackFrame(ComponentCode.UNKNOWN, "dispatch", 42)),
                DiagnosticCode.EXECUTION_FAILED,
                retryable = false
            )
        )
        val result = SafeEventSnapshot.capture(invalidFrameEvent)
        assertEquals(SnapshotRejection.PRIVACY_POLICY_REJECTED, (result as SnapshotResult.Rejected).reason)
    }

    @Test fun snapshotDefensivelyCopiesDiagnosticLists() {
        val causes = mutableListOf(ExceptionKind.IO)
        val original = event(RecordingClass.DIAGNOSTIC).copy(
            payload = DiagnosticErrorAttributes(ExceptionKind.ILLEGAL_STATE, causes, emptyList(), DiagnosticCode.EXECUTION_FAILED, false)
        )
        val snapshot = (SafeEventSnapshot.capture(original) as SnapshotResult.Accepted).snapshot
        causes.add(ExceptionKind.SECURITY)
        val captured = snapshot.event.payload as DiagnosticErrorAttributes
        assertEquals(listOf(ExceptionKind.IO), captured.causeKinds)
    }
}
