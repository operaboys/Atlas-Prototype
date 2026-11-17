package org.atlas.prototype.infrastructure.persistence

import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.BackoffPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import org.atlas.prototype.observability.codec.AtlasEventCodec
import org.atlas.prototype.observability.codec.SafeEventSnapshot
import org.atlas.prototype.observability.codec.SnapshotResult
import org.atlas.prototype.observability.model.*
import org.atlas.prototype.testing.ProcessRecoveryTestApplication
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import kotlinx.coroutines.runBlocking
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class WorkManagerProcessRecoveryInstrumentedTest {

    private val app: ProcessRecoveryTestApplication
        get() = InstrumentationRegistry.getInstrumentation()
            .targetContext.applicationContext as ProcessRecoveryTestApplication

    @Test
    fun prepareBeforeWorkerStart() = runBlocking {
        seedOneEvent()
        enqueueWithInitialDelay(45)

        val info = awaitWorkInfo { it.state == WorkInfo.State.ENQUEUED }
        assertEquals(WorkInfo.State.ENQUEUED, info.state)
        assertEquals(0, app.journalDatabase.executionJournalDao().countAll())
        assertEquals(1, app.experiment5Database.executionOutboxDao().countAll())
    }

    @Test
    fun prepareJournalCommitCrash() = runBlocking {
        app.armCheckpoint(ProcessRecoveryTestApplication.CHECKPOINT_AFTER_JOURNAL_COMMIT)
        val eventId = seedOneEvent()
        ExecutionOutboxDeliveryWorker.enqueue(app)
        awaitMarker(ProcessRecoveryTestApplication.CHECKPOINT_AFTER_JOURNAL_COMMIT)

        assertEquals(1, app.journalDatabase.executionJournalDao().countAll())
        assertNotNull(app.journalDatabase.executionJournalDao().findOutboxReceiptByEventId(eventId))
        assertNotNull(app.experiment5Database.executionOutboxDao().get(eventId))
    }

    @Test
    fun prepareAckBeforeReceiptCleanupCrash() = runBlocking {
        app.armCheckpoint(ProcessRecoveryTestApplication.CHECKPOINT_AFTER_OUTBOX_ACK)
        val eventId = seedOneEvent()
        ExecutionOutboxDeliveryWorker.enqueue(app)
        awaitMarker(ProcessRecoveryTestApplication.CHECKPOINT_AFTER_OUTBOX_ACK)

        assertEquals(1, app.journalDatabase.executionJournalDao().countAll())
        assertNull(app.experiment5Database.executionOutboxDao().get(eventId))
        assertNotNull(app.journalDatabase.executionJournalDao().findOutboxReceiptByEventId(eventId))
    }

    @Test
    fun prepareRetryScheduling() = runBlocking {
        app.setTransientFailuresRemaining(1)
        val eventId = seedOneEvent()
        ExecutionOutboxDeliveryWorker.enqueue(app)

        val info = awaitWorkInfo {
            it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount >= 1
        }
        assertTrue("WorkManager must persist a retry attempt", info.runAttemptCount >= 1)
        val row = app.experiment5Database.executionOutboxDao().get(eventId)
        assertNotNull(row)
        assertEquals(1, row!!.attemptCount)
        assertEquals(0, app.journalDatabase.executionJournalDao().countAll())
    }

    @Test
    fun verifyRecoveryAfterProcessDeath() = runBlocking {
        val scenario = InstrumentationRegistry.getArguments().getString("scenario")
        assertNotNull("Host orchestrator must provide the recovery scenario", scenario)

        val completed = awaitWorkInfo(timeoutMs = 180_000L) {
            it.state == WorkInfo.State.SUCCEEDED
        }
        assertEquals(WorkInfo.State.SUCCEEDED, completed.state)

        val eventId = app.expectedEventId()
        assertNotNull("Expected Event ID must survive process death", eventId)
        assertEquals(1, app.journalDatabase.executionJournalDao().countAll())
        assertNotNull(app.journalDatabase.executionJournalDao().findByEventId(eventId!!))
        assertEquals(0, app.experiment5Database.executionOutboxDao().countAll())
        assertTrue(app.journalDatabase.executionJournalDao().getAllOutboxReceipts().isEmpty())

        if (scenario == "retry-scheduled") {
            assertTrue(
                "WorkManager retry attempt count must survive process recreation",
                completed.runAttemptCount >= 1
            )
        }

        assertEquals(
            "The isolated test APK must not hold Termux RUN_COMMAND permission",
            PackageManager.PERMISSION_DENIED,
            app.packageManager.checkPermission(
                "com.termux.permission.RUN_COMMAND",
                app.packageName
            )
        )
    }

    private fun seedOneEvent(): String {
        val executionId = UUID.randomUUID()
        val eventId = UUID.randomUUID()
        val event = AtlasEvent(
            eventId = eventId,
            occurredAtEpochMs = System.currentTimeMillis(),
            scope = EventScope.EXECUTION,
            eventType = EventType.EXECUTION_PHASE_CHANGED,
            source = ComponentCode.TERMUX_ADAPTER,
            executionId = executionId,
            severity = EventSeverity.INFO,
            recordingClass = RecordingClass.DIAGNOSTIC,
            phase = EventPhase.EXECUTING,
            diagnosticCode = DiagnosticCode.NONE,
            payload = ExecutionAttributes(
                AdapterCode.FAKE,
                ExecutionPhase.RUNNING,
                DispatchState.DISPATCHED,
                1
            )
        )
        val snapshot = (SafeEventSnapshot.capture(event) as SnapshotResult.Accepted).snapshot
        val encoded = AtlasEventCodec.encode(snapshot)
        val eventIdText = eventId.toString()
        app.rememberExpectedEvent(eventIdText)
        app.experiment5Database.executionOutboxDao().insert(
            ExecutionOutboxEntity(
                eventId = eventIdText,
                executionId = executionId.toString(),
                sequence = 1L,
                occurredAtEpochMs = event.occurredAtEpochMs,
                createdAtEpochMs = event.occurredAtEpochMs,
                encodedEvent = encoded
            )
        )
        return eventIdText
    }

    private fun enqueueWithInitialDelay(delaySeconds: Long) {
        val request = OneTimeWorkRequestBuilder<ExecutionOutboxDeliveryWorker>()
            .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                30,
                TimeUnit.SECONDS
            )
            .build()
        WorkManager.getInstance(app).enqueueUniqueWork(
            ExecutionOutboxDeliveryWorker.UNIQUE_WORK_NAME,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request
        ).result.get(15, TimeUnit.SECONDS)
    }

    private fun awaitMarker(marker: String, timeoutMs: Long = 60_000L) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (app.markerExists(marker)) return
            SystemClock.sleep(100)
        }
        fail("Timed out waiting for WorkManager checkpoint marker: " + marker)
    }

    private fun awaitWorkInfo(
        timeoutMs: Long = 30_000L,
        predicate: (WorkInfo) -> Boolean
    ): WorkInfo {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val infos = WorkManager.getInstance(app)
                .getWorkInfosForUniqueWork(ExecutionOutboxDeliveryWorker.UNIQUE_WORK_NAME)
                .get(10, TimeUnit.SECONDS)
            val match = infos.lastOrNull()
            if (match != null && predicate(match)) return match
            if (match?.state == WorkInfo.State.FAILED) {
                fail("WorkManager work failed before the expected state")
            }
            SystemClock.sleep(200)
        }
        fail("Timed out waiting for expected WorkManager state")
        throw AssertionError("unreachable")
    }
}
