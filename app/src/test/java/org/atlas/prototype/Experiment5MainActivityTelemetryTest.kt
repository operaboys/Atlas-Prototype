package org.atlas.prototype

import android.app.Application
import org.atlas.prototype.observability.model.AtlasEvent
import org.atlas.prototype.observability.model.EventType
import org.atlas.prototype.observability.model.LifecycleAttributes
import org.atlas.prototype.observability.model.LifecycleKind
import org.atlas.prototype.observability.producer.AtlasEventEmitter
import org.atlas.prototype.observability.producer.Experiment5EventProducer
import org.atlas.prototype.observability.producer.Experiment5Telemetry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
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
        Experiment5Telemetry.producer = Experiment5EventProducer()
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
