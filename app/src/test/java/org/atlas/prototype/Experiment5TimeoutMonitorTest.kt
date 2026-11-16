package org.atlas.prototype

import android.app.Application
import android.os.Looper
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.atlas.prototype.observability.model.AtlasEvent
import org.atlas.prototype.observability.model.DiagnosticCode
import org.atlas.prototype.observability.model.EventType
import org.atlas.prototype.observability.model.ExecutionAttributes
import org.atlas.prototype.observability.producer.AtlasEventEmitter
import org.atlas.prototype.observability.producer.Experiment5EventProducer
import org.atlas.prototype.observability.producer.Experiment5Telemetry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Experiment5TimeoutMonitorTest {
    private val events = mutableListOf<AtlasEvent>()

    @After
    fun resetMonitor() {
        Experiment5TimeoutMonitor.detach()
        Experiment5TimeoutMonitor.setTimeoutRecorder(null)
        Experiment5TimeoutMonitor.cancelPending()
        Experiment5Telemetry.producer = Experiment5EventProducer()
    }

    private fun installProducer() {
        Experiment5Telemetry.producer = Experiment5EventProducer(
            emitter = AtlasEventEmitter { events += it },
            nowEpochMs = { 1_800_000_000_000L }
        )
    }

    @Test
    fun timeoutSurvivesActivityObserverDetachAndReattach() {
        installProducer()
        val id = UUID.randomUUID()
        var observedByReplacement = false

        Experiment5TimeoutMonitor.attach { false }
        Experiment5TimeoutMonitor.schedule(id, 1_000L)
        Experiment5TimeoutMonitor.detach()
        assertTrue(Experiment5TimeoutMonitor.hasPendingExecution(id))

        Experiment5TimeoutMonitor.attach { observedByReplacement = it == id; false }
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)

        assertTrue(observedByReplacement)
        assertFalse(Experiment5TimeoutMonitor.hasPendingExecution(id))
        assertEquals(1, events.size)
        assertEquals(EventType.EXECUTION_PHASE_CHANGED, events.single().eventType)
        assertEquals(DiagnosticCode.CALLBACK_TIMEOUT, events.single().diagnosticCode)
        assertEquals(id, events.single().executionId)
    }

    @Test
    fun durableTimeoutRecorderReplacesLegacyTimeoutEmission() {
        installProducer()
        val id = UUID.randomUUID()
        var recordedId: UUID? = null
        var recordedTimeout: Long? = null

        Experiment5TimeoutMonitor.setTimeoutRecorder { executionId, timeoutMs ->
            recordedId = executionId
            recordedTimeout = timeoutMs
        }
        Experiment5TimeoutMonitor.attach { false }
        Experiment5TimeoutMonitor.schedule(id, 1_000L)
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)

        assertEquals(id, recordedId)
        assertEquals(1_000L, recordedTimeout)
        assertTrue(events.isEmpty())
    }

    @Test
    fun matchingCallbackCancellationPreventsTimeoutButDoesNotCancelAnotherExecution() {
        installProducer()
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()

        Experiment5TimeoutMonitor.schedule(first, 1_000L)
        Experiment5TimeoutMonitor.schedule(second, 2_000L)
        Experiment5TimeoutMonitor.cancel(first)
        assertTrue(Experiment5TimeoutMonitor.hasPendingExecution(second))

        shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS)

        assertEquals(1, events.size)
        assertEquals(second, events.single().executionId)
        assertEquals(DiagnosticCode.CALLBACK_TIMEOUT, events.single().diagnosticCode)
    }

    @Test
    fun successfulResultRecoveryCanResolveTimeoutWithoutUnknownTimeoutEvent() {
        installProducer()
        val id = UUID.randomUUID()
        var recoveryObserved = false

        Experiment5TimeoutMonitor.attach {
            recoveryObserved = it == id
            true
        }
        Experiment5TimeoutMonitor.schedule(id, 1_000L)
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)

        assertTrue(recoveryObserved)
        assertTrue(events.isEmpty())
    }
}
