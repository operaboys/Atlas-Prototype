package org.atlas.prototype.observability.producer

import org.atlas.prototype.observability.codec.SafeEventSnapshot
import org.atlas.prototype.observability.codec.SnapshotResult
import org.atlas.prototype.observability.model.*
import org.atlas.prototype.observability.taxonomy.DiagnosticCode
import org.atlas.prototype.observability.validation.AtlasEventValidator
import org.atlas.prototype.observability.validation.EventValidationResult
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class Experiment5EventProducerTest {
    private class RecordingEmitter : AtlasEventEmitter {
        val events = mutableListOf<AtlasEvent>()
        override fun emit(event: AtlasEvent) {
            events += event
        }
    }

    private fun producer(emitter: AtlasEventEmitter) = Experiment5EventProducer(
        emitter = emitter,
        nowEpochMs = { 1_800_000_000_000L }
    )

    @Test fun emitsOnlyCanonicalValidTypedEventsForExperiment5Lifecycle() {
        val recorder = RecordingEmitter()
        val producer = producer(recorder)
        val id = UUID.randomUUID()

        producer.requestStarted(id)
        producer.termuxInstalled(id, available = true)
        producer.runCommandServiceAvailable(id, available = true)
        producer.runCommandPermissionGranted(id, granted = true)
        producer.dispatchAttempted(id)
        producer.dispatchAccepted(id)
        producer.callbackReceived(id, resultRecognized = true, exitCode = 0)
        producer.executionFinished(id, exitCode = 0)
        producer.resultRecovery(id, recovered = true)
        producer.processStarted()
        producer.foregroundObserved()
        producer.backgroundObserved()

        assertEquals(12, recorder.events.size)
        recorder.events.forEach { event ->
            assertEquals(EventValidationResult.Valid, AtlasEventValidator.validate(event))
        assertTrue(SafeEventSnapshot.capture(event) is SnapshotResult.Accepted)
            assertTrue(SafeEventSnapshot.capture(event) is SnapshotResult.Accepted)
        }
        assertTrue(recorder.events.all { it.recordingClass == RecordingClass.DIAGNOSTIC })
        assertTrue(recorder.events.filter { it.scope == EventScope.EXECUTION }.all { it.executionId == id })
        assertEquals(EventScope.APPLICATION, recorder.events.last().scope)
        val background = recorder.events.last().payload as LifecycleAttributes
        assertEquals(LifecycleKind.BACKGROUND, background.lifecycleKind)
        assertEquals(ProcessState.ACTIVE, background.processState)
    }

    @Test fun dispatchAcceptanceDoesNotClaimExecutionCompletion() {
        val recorder = RecordingEmitter()
        val id = UUID.randomUUID()

        producer(recorder).dispatchAccepted(id)

        val event = recorder.events.single()
        assertEquals(EventType.EXECUTION_DISPATCHED, event.eventType)
        assertEquals(EventOutcome.UNKNOWN, event.outcome)
        assertEquals(DispatchState.DISPATCHED, (event.payload as ExecutionAttributes).dispatchState)
        assertNotEquals(EventType.EXECUTION_COMPLETED, event.eventType)
    }

    @Test fun timeoutRemainsUnknownAndMissingExitCodeDoesNotCreateTerminalOutcome() {
        val recorder = RecordingEmitter()
        val id = UUID.randomUUID()
        val producer = producer(recorder)

        producer.timedOut(id, timeoutMs = 30_000)
        producer.executionFinished(id, exitCode = null)

        assertEquals(1, recorder.events.size)
        assertEquals(EventOutcome.UNKNOWN, recorder.events.single().outcome)
        assertEquals(DiagnosticCode.CALLBACK_TIMEOUT, recorder.events.single().diagnosticCode)
        assertEquals(DispatchState.TIMED_OUT, (recorder.events.single().payload as ExecutionAttributes).dispatchState)
    }

    @Test
    fun timeoutAfterIncompleteCallbackIsSupplementaryAndPreservesAcknowledgedState() {
        val recorder = RecordingEmitter()
        val id = UUID.randomUUID()
        producer(recorder).acknowledgedCallbackTimedOut(id, timeoutMs = 30_000L)
        val event = recorder.events.single()
        assertEquals(EventType.EXECUTION_PHASE_CHANGED, event.eventType)
        assertEquals(EventPhase.UNKNOWN, event.phase)
        assertEquals(EventOutcome.UNKNOWN, event.outcome)
        assertEquals(EventSeverity.WARNING, event.severity)
        assertEquals(DiagnosticCode.CALLBACK_TIMEOUT, event.diagnosticCode)
        val attributes = event.payload as ExecutionAttributes
        assertEquals(DispatchState.ACKNOWLEDGED, attributes.dispatchState)
        assertEquals(ExecutionPhase.WAITING_CALLBACK, attributes.executionPhase)
        assertEquals(30_000L, attributes.timeoutMs)
        assertEquals(EventValidationResult.Valid, AtlasEventValidator.validate(event))
        assertTrue(SafeEventSnapshot.capture(event) is SnapshotResult.Accepted)
    }

    @Test fun callbackMayBeObservedBeforeDispatchAcceptanceWithoutReorderingEvidence() {
        val recorder = RecordingEmitter()
        val id = UUID.randomUUID()
        val producer = producer(recorder)

        producer.callbackReceived(id, resultRecognized = true, exitCode = 0)
        producer.dispatchAccepted(id)

        assertEquals(EventPhase.CALLBACK_RECEIVED, recorder.events[0].phase)
        assertEquals(EventOutcome.UNKNOWN, recorder.events[0].outcome)
        assertEquals(EventType.EXECUTION_DISPATCHED, recorder.events[1].eventType)
        assertEquals(EventOutcome.UNKNOWN, recorder.events[1].outcome)
    }

    @Test fun unparseableCallbackRemainsUnknownAndUsesCodecDiagnostic() {
        val recorder = RecordingEmitter()
        producer(recorder).callbackReceived(UUID.randomUUID(), resultRecognized = false, exitCode = null)

        val event = recorder.events.single()
        assertEquals(EventOutcome.UNKNOWN, event.outcome)
        assertEquals(DiagnosticCode.CODEC_INVALID_EVENT, event.diagnosticCode)
        assertNull((event.payload as ExecutionAttributes).exitCode)
    }

    @Test fun duplicateCallbackReceiptsRemainVisibleAsDistinctObservations() {
        val recorder = RecordingEmitter()
        val id = UUID.randomUUID()
        val producer = producer(recorder)

        producer.callbackReceived(id, resultRecognized = true, exitCode = 0)
        producer.callbackReceived(id, resultRecognized = true, exitCode = 0)

        assertEquals(2, recorder.events.size)
        assertEquals(id, recorder.events[0].executionId)
        assertEquals(id, recorder.events[1].executionId)
        assertNotEquals(recorder.events[0].eventId, recorder.events[1].eventId)
    }

    @Test fun lateCallbackCanResolveAnEarlierUnknownTimeout() {
        val recorder = RecordingEmitter()
        val id = UUID.randomUUID()
        val producer = producer(recorder)

        producer.timedOut(id, timeoutMs = 30_000)
        producer.callbackReceived(id, resultRecognized = true, exitCode = 0)
        producer.executionFinished(id, exitCode = 0)

        assertEquals(EventOutcome.UNKNOWN, recorder.events[0].outcome)
        assertEquals(EventPhase.CALLBACK_RECEIVED, recorder.events[1].phase)
        assertEquals(EventType.EXECUTION_COMPLETED, recorder.events[2].eventType)
        assertEquals(EventOutcome.SUCCESS, recorder.events[2].outcome)
    }

    @Test fun nonzeroExitCodeIsAnAuthoritativeFailure() {
        val recorder = RecordingEmitter()
        producer(recorder).executionFinished(UUID.randomUUID(), exitCode = 23)

        val event = recorder.events.single()
        assertEquals(EventType.EXECUTION_FAILED, event.eventType)
        assertEquals(EventOutcome.FAILURE, event.outcome)
        assertEquals(23, (event.payload as ExecutionAttributes).exitCode)
    }

    @Test fun unsuccessfulRecoveryIsSkippedRatherThanClaimedAsReconciled() {
        val recorder = RecordingEmitter()
        producer(recorder).resultRecovery(UUID.randomUUID(), recovered = false)

        val payload = recorder.events.single().payload as RecoveryAttributes
        assertEquals(RecoveryDecision.SKIPPED, payload.recoveryDecision)
        assertEquals(0, payload.reconciledCount)
        assertEquals(EventOutcome.UNKNOWN, recorder.events.single().outcome)
    }

    @Test fun alreadyRunningRequestEmitsOneCanonicalActionRejection() {
        val recorder = RecordingEmitter()
        val actionId = UUID.randomUUID()

        producer(recorder).alreadyRunningRejected(actionId)

        val event = recorder.events.single()
        assertEquals(EventScope.ACTION, event.scope)
        assertEquals(actionId, event.actionId)
        assertNull(event.executionId)
        assertEquals(EventType.ACTION_REJECTED, event.eventType)
        assertEquals(ComponentCode.UI, event.source)
        assertEquals(EventSeverity.WARNING, event.severity)
        assertEquals(RecordingClass.DIAGNOSTIC, event.recordingClass)
        assertNull(event.phase)
        assertEquals(EventOutcome.REJECTED, event.outcome)
        assertEquals(DiagnosticCode.EXECUTION_ALREADY_RUNNING, event.diagnosticCode)
        val payload = event.payload as ActionAttributes
        assertEquals(ActionKind.RUN_COMMAND, payload.actionKind)
        assertEquals(ValidationResult.REJECTED, payload.validationResult)
        assertEquals(DiagnosticCode.EXECUTION_ALREADY_RUNNING, payload.rejectionCode)
        assertEquals(EventValidationResult.Valid, AtlasEventValidator.validate(event))
        assertTrue(SafeEventSnapshot.capture(event) is SnapshotResult.Accepted)
    }

    @Test fun repeatedAlreadyRunningRequestsUseDistinctActionIdsAndEvents() {
        val recorder = RecordingEmitter()
        val firstActionId = UUID.randomUUID()
        val secondActionId = UUID.randomUUID()
        val producer = producer(recorder)

        producer.alreadyRunningRejected(firstActionId)
        producer.alreadyRunningRejected(secondActionId)

        assertEquals(2, recorder.events.size)
        assertEquals(listOf(firstActionId, secondActionId), recorder.events.map { it.actionId })
        assertEquals(2, recorder.events.map { it.eventId }.distinct().size)
        assertTrue(recorder.events.all { it.scope == EventScope.ACTION && it.executionId == null })
    }

    @Test fun observerFailureNeverEscapesIntoCaller() {
        val producer = producer(AtlasEventEmitter { throw IllegalStateException("synthetic observer failure") })

        producer.requestStarted(UUID.randomUUID())
        producer.alreadyRunningRejected(UUID.randomUUID())
        producer.timedOut(UUID.randomUUID(), timeoutMs = 30_000)
        producer.processStarted()
    }

    @Test fun diagnosticErrorsPersistOnlySanitizedExceptionMetadata() {
        val recorder = RecordingEmitter()
        val secret = "PRIVATE_PATH_/data/user/0/secret-token"
        producer(recorder).diagnosticError(
            UUID.randomUUID(),
            ComponentCode.UI,
            IllegalStateException(secret, IllegalArgumentException("COMMAND=private")),
            DiagnosticCode.DISPATCH_REJECTED,
            retryable = false
        )
        val event = recorder.events.single()
        assertEquals(EventType.DIAGNOSTIC_ERROR, event.eventType)
        assertEquals(EventValidationResult.Valid, AtlasEventValidator.validate(event))
        val payload = event.payload as DiagnosticErrorAttributes
        assertEquals(ExceptionKind.ILLEGAL_STATE, payload.exceptionKind)
        assertEquals(listOf(ExceptionKind.ILLEGAL_ARGUMENT), payload.causeKinds)
        assertFalse(payload.toString().contains(secret))
        assertFalse(payload.toString().contains("COMMAND=private"))
    }
    @Test fun lifecycleEventsShareOneStableProcessIdentity() {
        val recorder = RecordingEmitter()
        val processInstanceId = UUID.randomUUID()
        val producer = Experiment5EventProducer(
            emitter = recorder,
            nowEpochMs = { 1_800_000_000_000L },
            processId = 4242,
            processInstanceId = processInstanceId
        )

        producer.processStarted()
        producer.foregroundObserved()
        producer.backgroundObserved()
        producer.previousTerminationUnobserved()

        assertEquals(4, recorder.events.size)
        val lifecyclePayloads = recorder.events.map { it.payload as LifecycleAttributes }
        assertTrue(lifecyclePayloads.all { it.processId == 4242 })
        assertTrue(lifecyclePayloads.all { it.processInstanceId == processInstanceId })
        recorder.events.forEach { assertEquals(EventValidationResult.Valid, AtlasEventValidator.validate(it)) }
    }


    @Test fun requestAndDispatchIntentObservationsCarryUnknownOutcomeForProjectionMapping() {
        val recorder = RecordingEmitter()
        val producer = producer(recorder)
        val id = UUID.randomUUID()

        producer.requestStarted(id)
        producer.dispatchAttempted(id)

        assertEquals(EventOutcome.UNKNOWN, recorder.events[0].outcome)
        assertEquals(EventOutcome.UNKNOWN, recorder.events[1].outcome)
    }

    @Test fun callbackReceiptUsesWaitingCallbackPhase() {
        val recorder = RecordingEmitter()
        producer(recorder).callbackReceived(UUID.randomUUID(), resultRecognized = true, exitCode = null)

        val attributes = recorder.events.single().payload as ExecutionAttributes
        assertEquals(ExecutionPhase.WAITING_CALLBACK, attributes.executionPhase)
        assertEquals(DispatchState.ACKNOWLEDGED, attributes.dispatchState)
    }

    @Test fun successfulResultFileDisplayRestorationDoesNotClaimProjectionReconciliation() {
        val recorder = RecordingEmitter()
        producer(recorder).resultRecovery(UUID.randomUUID(), recovered = true)

        val payload = recorder.events.single().payload as RecoveryAttributes
        assertEquals(RecoveryDecision.RESTORED, payload.recoveryDecision)
        assertEquals(0, payload.reconciledCount)
    }

}
