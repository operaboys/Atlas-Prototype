package org.atlas.prototype

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.atlas.prototype.observability.codec.SafeEventSnapshot
import org.atlas.prototype.observability.codec.SnapshotResult
import org.atlas.prototype.observability.model.*
import org.atlas.prototype.observability.validation.AtlasEventValidator
import org.atlas.prototype.observability.validation.EventValidationResult
import org.atlas.prototype.observability.taxonomy.DiagnosticCode
import org.atlas.prototype.observability.model.LifecycleAttributes
import org.atlas.prototype.observability.model.LifecycleKind
import org.atlas.prototype.observability.producer.AtlasEventEmitter
import org.atlas.prototype.observability.producer.Experiment5EventProducer
import org.atlas.prototype.observability.producer.Experiment5Telemetry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Activity lifecycle wiring tests run with a plain Application so the production
 * startup database recovery path is not initialized by these synthetic tests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Experiment5MainActivityTelemetryTest {
    private val events = mutableListOf<AtlasEvent>()

    @After
    fun restoreRuntimeProducer() {
        Experiment5TimeoutMonitor.detach()
        Experiment5TimeoutMonitor.cancelPending()
        Experiment5Telemetry.producer = Experiment5EventProducer()
    }

    @Test
    fun pendingTimeoutSurvivesMainActivityRecreation() {
        Experiment5Telemetry.producer = Experiment5EventProducer(
            emitter = AtlasEventEmitter { events += it },
            nowEpochMs = { 1_800_000_000_000L }
        )
        ApplicationProvider.getApplicationContext<Application>()
            .getSharedPreferences("termux_result_files", Application.MODE_PRIVATE)
            .edit().clear().commit()
        val id = UUID.randomUUID()
        val first = Robolectric.buildActivity(MainActivity::class.java)
        first.create().start().resume()
        Experiment5TimeoutMonitor.schedule(id, 1_000L)

        first.pause().stop().destroy()
        assertTrue(Experiment5TimeoutMonitor.hasPendingExecution(id))

        val replacement = Robolectric.buildActivity(MainActivity::class.java)
        replacement.create().start().resume()
        assertTrue(Experiment5TimeoutMonitor.hasPendingExecution(id))
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)

        assertTrue(events.any {
            it.executionId == id && it.diagnosticCode == DiagnosticCode.CALLBACK_TIMEOUT
        })
        replacement.pause().stop().destroy()
    }

    @Test
    fun recreatedActivityKeepsExecutionGuardAndCannotStartDuplicateCommand() {
        Experiment5Telemetry.producer = Experiment5EventProducer(
            emitter = AtlasEventEmitter { events += it },
            nowEpochMs = { 1_800_000_000_000L }
        )
        val id = UUID.randomUUID()
        val prefs = ApplicationProvider.getApplicationContext<Application>()
            .getSharedPreferences("termux_result_files", Application.MODE_PRIVATE)
        prefs.edit().putString("latest_execution_id", id.toString()).commit()

        val first = Robolectric.buildActivity(MainActivity::class.java)
        first.create().start().resume()
        Experiment5TimeoutMonitor.schedule(id, 10_000L)
        first.pause().stop().destroy()

        val replacement = Robolectric.buildActivity(MainActivity::class.java)
        replacement.create().start().resume()
        assertTrue(replacement.get().hasActiveExperiment5Execution())

        val runCommand = MainActivity::class.java.getDeclaredMethod(
            "runTestCommand",
            Boolean::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!
        )
        runCommand.isAccessible = true
        runCommand.invoke(replacement.get(), true, false, false)

        assertTrue(Experiment5TimeoutMonitor.hasPendingExecution(id))
        assertTrue(replacement.get().hasActiveExperiment5Execution())
        assertEquals(id.toString(), prefs.getString("latest_execution_id", null))

        val rejectedActions = events.filter {
            it.scope == EventScope.ACTION &&
                it.eventType == EventType.ACTION_REJECTED &&
                it.diagnosticCode == DiagnosticCode.EXECUTION_ALREADY_RUNNING
        }
        assertEquals("one blocked tap must emit exactly one Action rejection", 1, rejectedActions.size)

        val rejection = rejectedActions.single()
        assertTrue("rejected action must have its own correlation ID", rejection.actionId != null)
        assertEquals(null, rejection.executionId)
        assertEquals(ComponentCode.UI, rejection.source)
        assertEquals(EventSeverity.WARNING, rejection.severity)
        assertEquals(RecordingClass.DIAGNOSTIC, rejection.recordingClass)
        assertEquals(null, rejection.phase)
        assertEquals(EventOutcome.REJECTED, rejection.outcome)
        assertEquals(DiagnosticCode.EXECUTION_ALREADY_RUNNING, rejection.diagnosticCode)

        val attributes = rejection.payload as ActionAttributes
        assertEquals(ActionKind.RUN_COMMAND, attributes.actionKind)
        assertEquals(ValidationResult.REJECTED, attributes.validationResult)
        assertEquals(DiagnosticCode.EXECUTION_ALREADY_RUNNING, attributes.rejectionCode)
        assertEquals(EventValidationResult.Valid, AtlasEventValidator.validate(rejection))
        assertTrue(SafeEventSnapshot.capture(rejection) is SnapshotResult.Accepted)

        assertTrue(
            "blocked tap must not create a synthetic Execution event",
            events.none { it.executionId != null && it.executionId != id }
        )

        replacement.pause().stop().destroy()
    }

    @Test
    fun activityStartAndStopEmitForegroundAndBackgroundObservations() {
        Experiment5Telemetry.producer = Experiment5EventProducer(
            emitter = AtlasEventEmitter { events += it },
            nowEpochMs = { 1_800_000_000_000L }
        )

        val controller = Robolectric.buildActivity(MainActivity::class.java)
        controller.create().start().resume().pause().stop().destroy()

        assertEquals(2, events.size)
        assertEquals(EventType.APP_LIFECYCLE, events[0].eventType)
        assertEquals(LifecycleKind.FOREGROUND, (events[0].payload as LifecycleAttributes).lifecycleKind)
        assertEquals(EventType.APP_LIFECYCLE, events[1].eventType)
        assertEquals(LifecycleKind.BACKGROUND, (events[1].payload as LifecycleAttributes).lifecycleKind)
    }
}
