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

        when (scenario) {
            "journal-commit-before-ack" -> assertTrue(
                "Recovery replay must be recognized as an idempotent Duplicate",
                app.markerExists(ProcessRecoveryTestApplication.MARKER_JOURNAL_DUPLICATE)
            )
            "ack-before-receipt-cleanup" -> {
                assertTrue(
                    "Recovery must enter orphan-receipt cleanup in the new process",
                    app.markerExists(ProcessRecoveryTestApplication.MARKER_CLEANUP_STARTED)
                )
                assertTrue(
                    "Recovery must complete orphan-receipt cleanup",
                    app.markerExists(ProcessRecoveryTestApplication.MARKER_CLEANUP_COMPLETED)
                )
                assertTrue(
                    "Recovery must remove the orphaned receipt after ACK",
                    app.markerExists(ProcessRecoveryTestApplication.MARKER_ORPHAN_RECEIPT_CLEANED)
                )
            }
            "retry-scheduled" -> assertTrue(
                "WorkManager retry attempt count must survive process recreation",
                completed.runAttemptCount >= 1
            )
            "before-worker-start" -> assertEquals(1, completed.runAttemptCount)
            else -> fail("Unknown ProcessRecovery verification scenario: " + scenario)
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
