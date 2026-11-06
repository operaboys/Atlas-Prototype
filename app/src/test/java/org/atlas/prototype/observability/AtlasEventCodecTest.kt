package org.atlas.prototype.observability

import org.atlas.prototype.observability.codec.*
import org.atlas.prototype.observability.model.*
import org.atlas.prototype.observability.taxonomy.DiagnosticCode
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class AtlasEventCodecTest {
    private fun snapshot(): SafeEventSnapshot {
        val event = AtlasEvent(
            eventId = UUID.fromString("00000000-0000-0000-0000-000000000001"),
            occurredAtEpochMs = 1_700_000_000_000,
            scope = EventScope.EXECUTION,
            eventType = EventType.DIAGNOSTIC_ERROR,
            source = ComponentCode.LOGGER,
            executionId = UUID.fromString("00000000-0000-0000-0000-000000000002"),
            severity = EventSeverity.ERROR,
            recordingClass = RecordingClass.P1,
            phase = EventPhase.FAILED,
            outcome = EventOutcome.FAILURE,
            diagnosticCode = DiagnosticCode.EXECUTION_FAILED,
            payload = DiagnosticErrorAttributes(
                ExceptionKind.ILLEGAL_STATE,
                listOf(ExceptionKind.IO),
                listOf(SanitizedStackFrame(ComponentCode.ACTION_ENGINE, "dispatch", 42)),
                DiagnosticCode.EXECUTION_FAILED,
                retryable = false
            )
        )
        return (SafeEventSnapshot.capture(event) as SnapshotResult.Accepted).snapshot
    }

    @Test fun deterministicRoundTripPreservesUsefulFields() {
        val first = AtlasEventCodec.encode(snapshot())
        val second = AtlasEventCodec.encode(snapshot())
        assertEquals(first, second)
        val decoded = AtlasEventCodec.decode(first) as DecodeResult.Accepted
        assertEquals(snapshot().event, decoded.snapshot.event)
    }

    @Test fun rejectsUnknownVersionAndUnknownFields() {
        val encoded = AtlasEventCodec.encode(snapshot())
        assertTrue(AtlasEventCodec.decode(encoded.replace("contractVersion=1", "contractVersion=99")) is DecodeResult.Invalid)
        assertTrue(AtlasEventCodec.decode(encoded + "\nprivateField=not-allowed") is DecodeResult.Invalid)
    }

    @Test fun rejectsMalformedFrameAndP2Payload() {
        val encoded = AtlasEventCodec.encode(snapshot())
        assertTrue(AtlasEventCodec.decode(encoded.replace("ACTION_ENGINE~dispatch~42", "ACTION_ENGINE~bad-token!~42")) is DecodeResult.Invalid)
        val p2 = snapshot().event.copy(recordingClass = RecordingClass.P2)
        assertTrue(SafeEventSnapshot.capture(p2) is SnapshotResult.Rejected)
    }
}
