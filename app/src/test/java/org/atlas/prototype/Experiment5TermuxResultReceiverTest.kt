package org.atlas.prototype

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import java.util.UUID
import org.atlas.prototype.observability.model.EventOutcome
import org.atlas.prototype.observability.model.EventPhase
import org.atlas.prototype.observability.model.EventType
import org.atlas.prototype.observability.producer.AtlasEventEmitter
import org.atlas.prototype.observability.producer.Experiment5EventProducer
import org.atlas.prototype.observability.producer.Experiment5Telemetry
import org.atlas.prototype.observability.model.ExecutionAttributes
import org.atlas.prototype.observability.taxonomy.DiagnosticCode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf

/**
 * Android-boundary tests for synthetic Termux callback payloads.
 *
 * These tests exercise Android Intent/Bundle behavior under Robolectric only;
 * they do not start Termux, dispatch RUN_COMMAND, or touch the app database.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Experiment5TermuxResultReceiverTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private val events = mutableListOf<org.atlas.prototype.observability.model.AtlasEvent>()

    @After
    fun clearTestHooks() {
        PrototypeResultStore.onResult = null
        Experiment5TimeoutMonitor.detach()
        Experiment5TimeoutMonitor.cancelPending()
        Experiment5Telemetry.producer = Experiment5EventProducer()
    }

    @Test
    fun callbackWithNoResultFieldsPublishesUnknownResultMessage() {
        val published = mutableListOf<String>()
        PrototypeResultStore.onResult = published::add
        val executionId = UUID.randomUUID()
        installRecordingProducer()
        var recoveryAttempted = false
        Experiment5TimeoutMonitor.attach {
            recoveryAttempted = it == executionId
            false
        }
        Experiment5TimeoutMonitor.schedule(executionId, 1_000L)
        val intent = callbackIntent(executionId)

        TermuxResultReceiver().onReceive(context, intent)

        assertEquals(1, published.size)
        assertTrue(published.single().contains("output fields were not recognized"))
        assertEquals(1, events.size)
        assertEquals(EventPhase.CALLBACK_RECEIVED, events.single().phase)
        assertEquals(EventOutcome.UNKNOWN, events.single().outcome)
        assertEquals(executionId, events.single().executionId)
        assertTrue(Experiment5TimeoutMonitor.hasPendingExecution(executionId))
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        assertTrue(recoveryAttempted)
        assertTrue(events.any { it.diagnosticCode == DiagnosticCode.CALLBACK_TIMEOUT })
    }

    @Test
    fun stdoutOnlyCallbackRemainsUnknownAndTimeoutRecoveryStillRuns() {
        assertCallbackWithoutExitCodeRemainsUnknown("stdout", "synthetic stdout")
    }

    @Test
    fun stderrOnlyCallbackRemainsUnknownAndTimeoutRecoveryStillRuns() {
        assertCallbackWithoutExitCodeRemainsUnknown("stderr", "synthetic stderr")
    }

    @Test
    fun errorMessageOnlyCallbackRemainsUnknownAndTimeoutRecoveryStillRuns() {
        assertCallbackWithoutExitCodeRemainsUnknown("errmsg", "synthetic Termux message")
    }

    private fun assertCallbackWithoutExitCodeRemainsUnknown(key: String, value: String) {
        val executionId = UUID.randomUUID()
        installRecordingProducer()
        var recoveryAttempted = false
        Experiment5TimeoutMonitor.attach {
            recoveryAttempted = it == executionId
            false
        }
        Experiment5TimeoutMonitor.schedule(executionId, 1_000L)

        TermuxResultReceiver().onReceive(
            context,
            callbackIntent(executionId).putExtra(key, value)
        )

        assertTrue(Experiment5TimeoutMonitor.hasPendingExecution(executionId))
        assertEquals(EventOutcome.UNKNOWN, events.single().outcome)
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        assertTrue(recoveryAttempted)
        assertTrue(events.any { it.diagnosticCode == DiagnosticCode.CALLBACK_TIMEOUT })
    }

    @Test
    fun rootBundleFieldsPreserveOutputAndAuthoritativeExitCodeForPresentation() {
        val published = mutableListOf<String>()
        PrototypeResultStore.onResult = published::add
        val executionId = UUID.randomUUID()
        installRecordingProducer()
        val intent = callbackIntent(executionId)
            .putExtra("stdout", "Atlas synthetic callback")
            .putExtra("stderr", "synthetic warning")
            .putExtra("exitCode", 23)

        TermuxResultReceiver().onReceive(context, intent)

        val result = published.single()
        assertTrue(result.contains("Atlas synthetic callback"))
        assertTrue(result.contains("stderr:"))
        assertTrue(result.contains("synthetic warning"))
        assertTrue(result.contains("Exit code: 23"))
        assertEquals(2, events.size)
        assertEquals(EventPhase.CALLBACK_RECEIVED, events[0].phase)
        assertEquals(EventOutcome.UNKNOWN, events[0].outcome)
        assertEquals(EventType.EXECUTION_FAILED, events[1].eventType)
        assertEquals(EventOutcome.FAILURE, events[1].outcome)
        assertEquals(executionId, events[1].executionId)
    }

    @Test
    fun nestedTermuxResultBundleIsParsed() {
        val published = mutableListOf<String>()
        PrototypeResultStore.onResult = published::add
        val executionId = UUID.randomUUID()
        installRecordingProducer()
        val nested = Bundle().apply {
            putString("com.termux.plugin_result_bundle_stdout", "Nested Atlas result")
            putInt("com.termux.plugin_result_bundle_exit_code", 0)
        }
        val intent = callbackIntent(executionId)
            .putExtra("com.termux.plugin_result_bundle", nested)

        TermuxResultReceiver().onReceive(context, intent)

        val result = published.single()
        assertTrue(result.contains("Nested Atlas result"))
        assertTrue(result.contains("Exit code: 0"))
        assertEquals(2, events.size)
        assertEquals(EventPhase.CALLBACK_RECEIVED, events[0].phase)
        assertEquals(EventOutcome.UNKNOWN, events[0].outcome)
        assertEquals(EventType.EXECUTION_COMPLETED, events[1].eventType)
        assertEquals(EventOutcome.SUCCESS, events[1].outcome)
        assertEquals(executionId, events[1].executionId)
    }

    @Test
    fun documentedAllowExternalAppsPolicyErrorIsPresentedAsRejectedAndCancelsTimeout() {
        val published = mutableListOf<String>()
        PrototypeResultStore.onResult = published::add
        val executionId = UUID.randomUUID()
        installRecordingProducer()
        Experiment5TimeoutMonitor.schedule(executionId, 10_000L)
        val intent = callbackIntent(executionId)
            .putExtra("err", 2)
            .putExtra("errmsg", "Termux requires allow-external-apps to be true")

        TermuxResultReceiver().onReceive(context, intent)

        assertTrue(published.single().contains("Outcome: REJECTED (Termux policy)"))
        assertTrue(published.single().contains("Termux message:"))
        assertFalse(Experiment5TimeoutMonitor.hasPendingExecution(executionId))
    }

    @Test
    fun callbackWithoutValidExecutionIdDoesNotExposePayloadFieldsOrEmitTelemetry() {
        val published = mutableListOf<String>()
        PrototypeResultStore.onResult = published::add
        installRecordingProducer()
        val intent = Intent()
            .putExtra("stdout", "must not be surfaced without execution identity")

        TermuxResultReceiver().onReceive(context, intent)

        assertEquals(1, published.size)
        assertTrue(published.single().contains("without a valid execution identifier"))
        assertTrue(!published.single().contains("must not be surfaced"))
        assertTrue(events.isEmpty())
    }

    @Test
    fun nonzeroExitCodeEmitsCallbackReceiptThenAuthoritativeExecutionFailure() {
        val executionId = UUID.randomUUID()
        installRecordingProducer()
        val intent = callbackIntent(executionId)
            .putExtra("stdout", "synthetic failure output")
            .putExtra("exitCode", 23)

        TermuxResultReceiver().onReceive(context, intent)

        assertEquals(2, events.size)
        assertEquals(EventPhase.CALLBACK_RECEIVED, events[0].phase)
        assertEquals(EventOutcome.UNKNOWN, events[0].outcome)
        assertEquals(executionId, events[0].executionId)
        assertEquals(EventType.EXECUTION_FAILED, events[1].eventType)
        assertEquals(EventOutcome.FAILURE, events[1].outcome)
        assertEquals(23, (events[1].payload as ExecutionAttributes).exitCode)
    }

    @Test
    fun zeroExitCodeEmitsCallbackReceiptThenExecutionCompleted() {
        val executionId = UUID.randomUUID()
        installRecordingProducer()
        Experiment5TimeoutMonitor.schedule(executionId, 10_000L)
        val intent = callbackIntent(executionId)
            .putExtra("stdout", "synthetic success output")
            .putExtra("exitCode", 0)

        TermuxResultReceiver().onReceive(context, intent)

        assertFalse(Experiment5TimeoutMonitor.hasPendingExecution(executionId))
        assertEquals(2, events.size)
        assertEquals(EventPhase.CALLBACK_RECEIVED, events[0].phase)
        assertEquals(EventOutcome.UNKNOWN, events[0].outcome)
        assertEquals(EventType.EXECUTION_COMPLETED, events[1].eventType)
        assertEquals(EventOutcome.SUCCESS, events[1].outcome)
        assertEquals(executionId, events[1].executionId)
    }

    private fun installRecordingProducer() {
        Experiment5Telemetry.producer = Experiment5EventProducer(
            emitter = AtlasEventEmitter { events += it },
            nowEpochMs = { 1_800_000_000_000L }
        )
    }

    private fun callbackIntent(executionId: UUID): Intent =
        Intent().putExtra("org.atlas.prototype.EXTRA_EXECUTION_ID", executionId.toString())
}
