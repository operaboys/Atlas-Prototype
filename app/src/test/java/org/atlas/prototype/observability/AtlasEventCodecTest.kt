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
            recordingClass = RecordingClass.DIAGNOSTIC,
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

    @Test fun roundTripsEveryCanonicalSeverityRecordingChannelAndOutcome() {
        val base = snapshot().event
        RecordingClass.values().forEach { channel ->
            EventSeverity.values().forEach { severity ->
                EventOutcome.values().forEach { outcome ->
                    val event = base.copy(recordingClass = channel, severity = severity, outcome = outcome)
                    val captured = SafeEventSnapshot.capture(event)
                    assertTrue("Expected canonical enum combination to be accepted: $channel/$severity/$outcome",
                        captured is SnapshotResult.Accepted)
                    val safe = (captured as SnapshotResult.Accepted).snapshot
                    val decoded = AtlasEventCodec.decode(AtlasEventCodec.encode(safe))
                    assertTrue("Expected canonical enum combination to decode: $channel/$severity/$outcome",
                        decoded is DecodeResult.Accepted)
                    assertEquals(event, (decoded as DecodeResult.Accepted).snapshot.event)
                }
            }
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

    @Test fun rejectsUnknownOptionalAndLegacyEnumValues() {
        val encoded = AtlasEventCodec.encode(snapshot())
        assertTrue(AtlasEventCodec.decode(encoded.replace("phase=FAILED", "phase=NOT_A_PHASE")) is DecodeResult.Invalid)
        assertTrue(AtlasEventCodec.decode(encoded.replace("severity=ERROR", "severity=TRACE")) is DecodeResult.Invalid)
        listOf("P0", "P1", "P2", "P3").forEach { legacyValue ->
            assertTrue(
                "legacy recording value $legacyValue must be rejected",
                AtlasEventCodec.decode(encoded.replace("recordingClass=DIAGNOSTIC", "recordingClass=$legacyValue")) is DecodeResult.Invalid
            )
        }
        assertTrue(AtlasEventCodec.decode(encoded.replace("outcome=FAILURE", "outcome=NOT_AN_OUTCOME")) is DecodeResult.Invalid)
    }

    @Test fun rejectsMalformedFrameAndDisallowedPrivacyMetadata() {
        val encoded = AtlasEventCodec.encode(snapshot())
        assertTrue(AtlasEventCodec.decode(encoded.replace("ACTION_ENGINE~dispatch~42", "ACTION_ENGINE~bad-token!~42")) is DecodeResult.Invalid)
        assertTrue(AtlasEventCodec.decode(encoded.replace("ACTION_ENGINE~dispatch~42", "ACTION_ENGINE~sk_live_private~42")) is DecodeResult.Invalid)
        val unsafe = snapshot().event.copy(
            payload = DiagnosticErrorAttributes(
                ExceptionKind.ILLEGAL_STATE, emptyList(),
                listOf(SanitizedStackFrame(ComponentCode.TERMUX_ADAPTER, "dispatch", 42)),
                DiagnosticCode.EXECUTION_FAILED, retryable = false
            )
        )
        assertEquals(SnapshotResult.Rejected(SnapshotRejection.PRIVACY_POLICY_REJECTED), SafeEventSnapshot.capture(unsafe))
    }
    @Test fun lifecycleProcessIdentityRoundTripsAndLegacyRecordsRemainReadable() {
        val processInstanceId = UUID.fromString("11111111-2222-3333-4444-555555555555")
        val event = AtlasEvent(
            eventId = UUID.fromString("00000000-0000-0000-0000-000000000010"),
            occurredAtEpochMs = 1_800_000_000_000L,
            scope = EventScope.APPLICATION,
            eventType = EventType.APP_LIFECYCLE,
            source = ComponentCode.APPLICATION,
            severity = EventSeverity.INFO,
            recordingClass = RecordingClass.DIAGNOSTIC,
            outcome = EventOutcome.NOT_APPLICABLE,
            payload = LifecycleAttributes(
                LifecycleKind.PROCESS_STARTED,
                ProcessState.CREATED,
                processId = 4242,
                processInstanceId = processInstanceId
            )
        )
        val safe = SafeEventSnapshot.capture(event) as SnapshotResult.Accepted
        val encoded = AtlasEventCodec.encode(safe.snapshot)
        val decoded = AtlasEventCodec.decode(encoded) as DecodeResult.Accepted
        assertEquals(event, decoded.snapshot.event)
        assertTrue(encoded.contains("processId=4242"))
        assertTrue(encoded.contains("processInstanceId=$processInstanceId"))

        val legacy = encoded.lines()
            .filterNot { it.startsWith("processId=") || it.startsWith("processInstanceId=") }
            .joinToString("\n")
        val legacyDecoded = AtlasEventCodec.decode(legacy) as DecodeResult.Accepted
        val legacyPayload = legacyDecoded.snapshot.event.payload as LifecycleAttributes
        assertNull(legacyPayload.processId)
        assertNull(legacyPayload.processInstanceId)

        assertTrue(AtlasEventCodec.decode(encoded.replace("processId=4242", "processId=0")) is DecodeResult.Invalid)
        assertTrue(AtlasEventCodec.decode(encoded.replace("processInstanceId=$processInstanceId", "processInstanceId=not-a-uuid")) is DecodeResult.Invalid)
        val partialIdentity = encoded.lines()
            .filterNot { it.startsWith("processInstanceId=") }
            .joinToString("\n")
        assertTrue(AtlasEventCodec.decode(partialIdentity) is DecodeResult.Invalid)
    }

}
