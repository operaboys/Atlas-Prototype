package org.atlas.prototype.testing

import android.app.Application
import android.os.Process
import android.util.Log
import androidx.room.Room
import androidx.work.BackoffPolicy
import androidx.work.Configuration
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import org.atlas.prototype.infrastructure.persistence.ExecutionOutboxDeliveryDependencies
import org.atlas.prototype.infrastructure.persistence.ExecutionOutboxDeliveryWorker
import org.atlas.prototype.infrastructure.persistence.ExecutionOutboxEntity
import org.atlas.prototype.infrastructure.persistence.Experiment5ExecutionDatabase
import org.atlas.prototype.observability.codec.AtlasEventCodec
import org.atlas.prototype.observability.codec.DecodeResult
import org.atlas.prototype.observability.codec.SafeEventSnapshot
import org.atlas.prototype.observability.codec.SnapshotResult
import org.atlas.prototype.observability.model.*
import org.atlas.prototype.observability.journal.ExecutionJournalDatabase
import org.atlas.prototype.observability.journal.ExecutionJournalMigrations
import org.atlas.prototype.observability.journal.ExecutionJournalRepository
import org.atlas.prototype.observability.journal.JournalAppendResult
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Isolated Application used only by the processRecovery build type.
 *
 * It deliberately does not instantiate AtlasPrototypeApplication, G2 persistence,
 * PrototypeObservabilityRuntime, Termux receivers, or any production database file.
 */
class ProcessRecoveryTestApplication : Application(),
    Configuration.Provider,
    ExecutionOutboxDeliveryDependencies {

    private val preferences by lazy {
        getSharedPreferences(PREFERENCES_NAME, MODE_PRIVATE)
    }

    private val markerDirectory by lazy {
        File(cacheDir, MARKER_DIRECTORY).apply { mkdirs() }
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setMinimumLoggingLevel(Log.DEBUG)
            .build()

    override val experiment5Database: Experiment5ExecutionDatabase by lazy {
        Room.databaseBuilder(
            applicationContext,
            Experiment5ExecutionDatabase::class.java,
            EXPERIMENT5_DATABASE_FILE
        ).allowMainThreadQueries().build()
    }

    val journalDatabase: ExecutionJournalDatabase by lazy {
        Room.databaseBuilder(
            applicationContext,
            ExecutionJournalDatabase::class.java,
            JOURNAL_DATABASE_FILE
        ).addMigrations(
            ExecutionJournalMigrations.MIGRATION_1_2,
            ExecutionJournalMigrations.MIGRATION_2_3,
            ExecutionJournalMigrations.MIGRATION_3_4
        ).allowMainThreadQueries().build()
    }

    private val journalRepository: ExecutionJournalRepository by lazy {
        ExecutionJournalRepository(journalDatabase)
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(LOG_TAG, "APPLICATION_CREATED pid=" + Process.myPid())
    }

    /**
     * Seeds the isolated database and schedules the delayed first delivery for the host-driven
     * process-death scenario. Called only by ProcessRecoveryHarnessActivity in this build variant.
     */
    fun prepareBeforeWorkerStart() {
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
        val snapshot = (SafeEventSnapshot.capture(event) as? SnapshotResult.Accepted)?.snapshot
            ?: error("Could not create the ProcessRecovery fixture event")
        val encoded = AtlasEventCodec.encode(snapshot)
        val eventIdText = eventId.toString()
        rememberExpectedEvent(eventIdText)
        experiment5Database.executionOutboxDao().insert(
            ExecutionOutboxEntity(
                eventId = eventIdText,
                executionId = executionId.toString(),
                sequence = 1L,
                occurredAtEpochMs = event.occurredAtEpochMs,
                createdAtEpochMs = event.occurredAtEpochMs,
                encodedEvent = encoded
            )
        )

        val workManager = WorkManager.getInstance(applicationContext)
        val request = OneTimeWorkRequestBuilder<ExecutionOutboxDeliveryWorker>()
            .setInitialDelay(INITIAL_WORK_DELAY_SECONDS, TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        workManager.enqueueUniqueWork(
            ExecutionOutboxDeliveryWorker.UNIQUE_WORK_NAME,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request
        ).result.get(15, TimeUnit.SECONDS)

        val workInfo = workManager
            .getWorkInfosForUniqueWork(ExecutionOutboxDeliveryWorker.UNIQUE_WORK_NAME)
            .get(15, TimeUnit.SECONDS)
            .lastOrNull()
            ?: error("WorkManager did not persist the delayed delivery request")
        check(workInfo.state == WorkInfo.State.ENQUEUED) {
            "Expected delayed delivery to be ENQUEUED, got " + workInfo.state
        }
        check(workInfo.runAttemptCount == 0) {
            "Expected no delivery attempt before host-controlled process death"
        }
        check(experiment5Database.executionOutboxDao().get(eventIdText) != null) {
            "The ProcessRecovery Outbox fixture was not persisted"
        }
        check(runBlocking { journalDatabase.executionJournalDao().countAll() } == 0) {
            "Journal must be empty before the delayed Worker starts"
        }
        Log.i(LOG_TAG, "HARNESS_PREPARED eventId=" + eventIdText + " workState=" + workInfo.state)
    }

    override suspend fun appendOutboxEvent(
        encodedEvent: String,
        outboxSequence: Long
    ): JournalAppendResult {
        signalMarker(MARKER_WORKER_STARTED)
        if (consumeTransientFailure()) return JournalAppendResult.Failed

        val result = when (val decoded = AtlasEventCodec.decode(encodedEvent)) {
            is DecodeResult.Accepted ->
                journalRepository.appendFromOutbox(decoded.snapshot, outboxSequence)
            DecodeResult.Invalid ->
                JournalAppendResult.Rejected(
                    org.atlas.prototype.observability.journal.JournalRejection.INVALID_EVENT
                )
        }

        if (result is JournalAppendResult.Appended || result is JournalAppendResult.Duplicate) {
            pauseAtArmedCheckpoint(CHECKPOINT_AFTER_JOURNAL_COMMIT)
        }
        return result
    }

    override suspend fun cleanupOrphanOutboxReceipts(
        existingOutboxEventIds: Set<String>
    ): Int? {
        // The Worker has already acknowledged all delivered Outbox rows when this is reached.
        pauseAtArmedCheckpoint(CHECKPOINT_AFTER_OUTBOX_ACK)
        val deleted = journalRepository.cleanupOrphanOutboxReceipts(existingOutboxEventIds)
        if (deleted != null) signalMarker(MARKER_WORKER_COMPLETED)
        return deleted
    }

    fun rememberExpectedEvent(eventId: String) {
        preferences.edit().putString(KEY_EXPECTED_EVENT_ID, eventId).commit()
    }

    fun expectedEventId(): String? = preferences.getString(KEY_EXPECTED_EVENT_ID, null)

    fun armCheckpoint(checkpoint: String) {
        markerFile(checkpoint).delete()
        preferences.edit().putString(KEY_CHECKPOINT, checkpoint).commit()
    }

    fun setTransientFailuresRemaining(count: Int) {
        preferences.edit().putInt(KEY_TRANSIENT_FAILURES, count).commit()
    }

    fun markerExists(marker: String): Boolean = markerFile(marker).isFile

    fun signalMarker(marker: String) {
        markerFile(marker).writeText(System.currentTimeMillis().toString())
        Log.i(LOG_TAG, "MARKER:" + marker)
    }

    private suspend fun pauseAtArmedCheckpoint(checkpoint: String) {
        if (preferences.getString(KEY_CHECKPOINT, null) != checkpoint) return

        // Consume the one-shot hook before blocking so a relaunched process can recover.
        if (!preferences.edit().remove(KEY_CHECKPOINT).commit()) {
            throw IllegalStateException("Could not persist one-shot checkpoint consumption")
        }
        signalMarker(checkpoint)
        Log.i(LOG_TAG, "BLOCKING_AT_CHECKPOINT:" + checkpoint)
        suspendCancellableCoroutine<Unit> { }
    }

    private fun consumeTransientFailure(): Boolean {
        val remaining = preferences.getInt(KEY_TRANSIENT_FAILURES, 0)
        if (remaining <= 0) return false
        val committed = preferences.edit()
            .putInt(KEY_TRANSIENT_FAILURES, remaining - 1)
            .commit()
        if (!committed) throw IllegalStateException("Could not persist retry fixture state")
        return true
    }

    private fun markerFile(marker: String): File =
        File(markerDirectory, marker + ".marker")

    companion object {
        const val CHECKPOINT_AFTER_JOURNAL_COMMIT = "journal-commit-before-ack"
        const val CHECKPOINT_AFTER_OUTBOX_ACK = "ack-before-receipt-cleanup"
        const val MARKER_WORKER_COMPLETED = "worker-completed"
        const val MARKER_WORKER_STARTED = "worker-started"
        const val MARKER_HARNESS_READY = "harness-ready"
        const val MARKER_HARNESS_FAILED = "harness-failed"

        private const val INITIAL_WORK_DELAY_SECONDS = 45L

        private const val PREFERENCES_NAME = "process-recovery-fixtures"
        private const val MARKER_DIRECTORY = "workmanager-process-recovery"
        private const val EXPERIMENT5_DATABASE_FILE = "process-recovery-experiment5.db"
        private const val JOURNAL_DATABASE_FILE = "process-recovery-journal.db"
        private const val KEY_CHECKPOINT = "armed-checkpoint"
        private const val KEY_TRANSIENT_FAILURES = "transient-failures-remaining"
        private const val KEY_EXPECTED_EVENT_ID = "expected-event-id"
        private const val LOG_TAG = "AtlasProcessRecovery"
    }
}
