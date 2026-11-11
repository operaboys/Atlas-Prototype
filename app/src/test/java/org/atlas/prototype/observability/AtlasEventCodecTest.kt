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

    @Test fun roundTripsEveryTypedPayloadFamily() {
        val payloads = listOf(
            EventType.APP_LIFECYCLE to LifecycleAttributes(LifecycleKind.PROCESS_STARTED, ProcessState.CREATED),
            EventType.ACTION_REQUESTED to ActionAttributes(ActionKind.CREATE_DIRECTORY, ValidationResult.ACCEPTED),
            EventType.EXECUTION_PHASE_CHANGED to ExecutionAttributes(AdapterCode.FAKE, ExecutionPhase.RUNNING, DispatchState.DISPATCHED, 2, 5000L, 0),
            EventType.INTEGRATION_CHECKED to IntegrationCheckAttributes(IntegrationCheckCode.TERMUX_INSTALLED, CheckOutcome.AVAILABLE, CapabilityCode.RUN_COMMAND),
            EventType.RECOVERY_PERFORMED to RecoveryAttributes(RecoveryStage.STARTUP_SCAN, RecoveryDecision.NO_OP, 3, 0),
            EventType.STORAGE_OPERATION to StorageOperationAttributes(StoreKind.MEMORY, StorageOperationCode.READ, 3L, OperationResultCode.SUCCESS),
            EventType.QUEUE_HEALTH_CHANGED to QueueHealthAttributes(QueueCode.EVENT_INGRESS, QueueState.ACTIVE, QueueDepthBucket.ONE_TO_FOUR, 0L),
            EventType.PERFORMANCE_MEASURED to PerformanceAttributes(MetricCode.DISPATCH_LATENCY, 8L, CountBucket.ONE)
        )
        payloads.forEachIndexed { index, pair ->
            val (type, payload) = pair
            val scope = if (type == EventType.APP_LIFECYCLE) EventScope.APPLICATION else if (type == EventType.ACTION_REQUESTED) EventScope.ACTION else EventScope.EXECUTION
            val event = snapshot().event.copy(
                eventId = UUID.nameUUIDFromBytes(index.toString().toByteArray()),
                eventType = type,
                scope = scope,
                actionId = if (scope == EventScope.ACTION || scope == EventScope.EXECUTION) UUID.randomUUID() else null,
                executionId = if (scope == EventScope.EXECUTION) UUID.randomUUID() else null,
                payload = payload,
                diagnosticCode = null,
                phase = null,
                outcome = null
            )
            val safe = SafeEventSnapshot.capture(event) as SnapshotResult.Accepted
            val decoded = AtlasEventCodec.decode(AtlasEventCodec.encode(safe.snapshot))
            assertTrue("Failed payload kind ${payload.kind}", decoded is DecodeResult.Accepted)
            assertEquals(event, (decoded as DecodeResult.Accepted).snapshot.event)
        }
    }


    @Test fun rejectsMalformedOptionalExecutionNumbersButAcceptsAbsentValues() {
        val event = snapshot().event.copy(
            eventType = EventType.EXECUTION_PHASE_CHANGED,
            diagnosticCode = null,
            phase = null,
            outcome = null,
            payload = ExecutionAttributes(
                AdapterCode.FAKE,
                ExecutionPhase.RUNNING,
                DispatchState.DISPATCHED,
                attempt = 2,
                timeoutMs = 5_000L,
                exitCode = 0
            )
        )
        val safe = SafeEventSnapshot.capture(event) as SnapshotResult.Accepted
        val encoded = AtlasEventCodec.encode(safe.snapshot)

        assertTrue(
            AtlasEventCodec.decode(encoded.replace("timeoutMs=5000", "timeoutMs=abc")) is DecodeResult.Invalid
        )
        assertTrue(
            AtlasEventCodec.decode(encoded.replace("exitCode=0", "exitCode=abc")) is DecodeResult.Invalid
        )
        assertTrue(
            AtlasEventCodec.decode(encoded.replace("exitCode=0", "exitCode=2147483648")) is DecodeResult.Invalid
        )
        assertEquals(event, (AtlasEventCodec.decode(encoded) as DecodeResult.Accepted).snapshot.event)

        val absentEvent = event.copy(
            payload = (event.payload as ExecutionAttributes).copy(timeoutMs = null, exitCode = null)
        )
        val absentSafe = SafeEventSnapshot.capture(absentEvent) as SnapshotResult.Accepted
        val absentEncoded = AtlasEventCodec.encode(absentSafe.snapshot)
        assertEquals(
            absentEvent,
            (AtlasEventCodec.decode(absentEncoded) as DecodeResult.Accepted).snapshot.event
        )
    }

    @Test fun rejectsUnknownOptionalEnumValues() {
        val encoded = AtlasEventCodec.encode(snapshot())
        assertTrue(AtlasEventCodec.decode(encoded.replace("phase=FAILED", "phase=NOT_A_PHASE")) is DecodeResult.Invalid)
    }

    @Test fun rejectsMalformedFrameAndP2Payload() {
        val encoded = AtlasEventCodec.encode(snapshot())
        assertTrue(AtlasEventCodec.decode(encoded.replace("ACTION_ENGINE~dispatch~42", "ACTION_ENGINE~bad-token!~42")) is DecodeResult.Invalid)
        val p2 = snapshot().event.copy(recordingClass = RecordingClass.P2)
        assertTrue(SafeEventSnapshot.capture(p2) is SnapshotResult.Rejected)
    }
}
