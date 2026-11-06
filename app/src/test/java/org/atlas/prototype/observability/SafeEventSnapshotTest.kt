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

    @Test fun excludesP2AndP3() {
        assertEquals(SnapshotRejection.NON_DIAGNOSTIC_RECORDING_CLASS, (SafeEventSnapshot.capture(event(RecordingClass.P2)) as SnapshotResult.Rejected).reason)
        assertEquals(SnapshotRejection.NON_DIAGNOSTIC_RECORDING_CLASS, (SafeEventSnapshot.capture(event(RecordingClass.P3)) as SnapshotResult.Rejected).reason)
    }

    @Test fun acceptsP0AndP1WithUsefulMetadata() {
        assertTrue(SafeEventSnapshot.capture(event(RecordingClass.P0)) is SnapshotResult.Accepted)
        assertTrue(SafeEventSnapshot.capture(event(RecordingClass.P1)) is SnapshotResult.Accepted)
    }

    @Test fun snapshotDefensivelyCopiesDiagnosticLists() {
        val causes = mutableListOf(ExceptionKind.IO)
        val original = event(RecordingClass.P1).copy(
            payload = DiagnosticErrorAttributes(
                ExceptionKind.ILLEGAL_STATE, causes, emptyList(), DiagnosticCode.EXECUTION_FAILED, false
            )
        )
        val snapshot = (SafeEventSnapshot.capture(original) as SnapshotResult.Accepted).snapshot
        causes.add(ExceptionKind.SECURITY)
        val captured = snapshot.event.payload as DiagnosticErrorAttributes
        assertEquals(listOf(ExceptionKind.IO), captured.causeKinds)
    }
}
