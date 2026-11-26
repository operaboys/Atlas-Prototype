package org.atlas.prototype.testing

import android.app.Application
import android.os.Build
import android.os.Process
import android.os.SystemClock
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
import java.util.concurrent.Executors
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

    /** Unique for this Application process; changes after every genuine process recreation. */
    private val processInstanceId: String = UUID.randomUUID().toString()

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
        Log.i(
            LOG_TAG,
            "APPLICATION_CREATED pid=" + Process.myPid() +
                " processInstanceId=" + processInstanceId
        )
        startWorkInfoObservation()
    }

    /**
     * Read-only snapshots of the persisted WorkManager state after each process creation.
     *
     * This observer exists only in the isolated ProcessRecovery build variant. It never
     * enqueues, cancels, reschedules, or force-runs work; it only queries the existing unique
     * Work chain so a post-SIGKILL restart can report WorkInfo.stopReason and eligibility time.
     */
    private fun startWorkInfoObservation() {
        val sampleOffsetsMs = longArrayOf(0L, 50L, 150L, 500L, 1_500L, 5_000L, 9_000L)
        val observer = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "atlas-workinfo-observer").apply { isDaemon = true }
        }

        sampleOffsetsMs.forEachIndexed { sampleIndex, delayMs ->
            observer.schedule({
                try {
                    val workInfos = WorkManager.getInstance(applicationContext)
                        .getWorkInfosForUniqueWork(ExecutionOutboxDeliveryWorker.UNIQUE_WORK_NAME)
                        .get(3, TimeUnit.SECONDS)

                    if (workInfos.isEmpty()) {
                        Log.i(
                            LOG_TAG,
                            "WORKINFO_SNAPSHOT sample=$sampleIndex count=0" +
                                " processInstanceId=$processInstanceId pid=" + Process.myPid() +
                                " observedAtEpochMs=" + System.currentTimeMillis() +
                                " elapsedRealtimeMs=" + SystemClock.elapsedRealtime()
                        )
                    } else {
                        workInfos.forEach { info ->
                            val stopReason = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                info.stopReason
                            } else {
                                -1
                            }
                            Log.i(
                                LOG_TAG,
                                "WORKINFO_SNAPSHOT sample=$sampleIndex" +
                                    " processInstanceId=$processInstanceId" +
                                    " pid=" + Process.myPid() +
                                    " observedAtEpochMs=" + System.currentTimeMillis() +
                                    " elapsedRealtimeMs=" + SystemClock.elapsedRealtime() +
                                    " workId=" + info.id +
                                    " state=" + info.state.name +
                                    " runAttemptCount=" + info.runAttemptCount +
                                    " stopReason=" + stopReason +
                                    " nextScheduleTimeMillis=" + info.nextScheduleTimeMillis +
                                    " tags=" + info.tags.joinToString(",")
                            )
                        }
                    }
                } catch (failure: Exception) {
                    Log.w(
                        LOG_TAG,
                        "WORKINFO_SNAPSHOT_ERROR sample=$sampleIndex" +
                            " processInstanceId=$processInstanceId pid=" + Process.myPid() +
                            " error=" + failure.javaClass.simpleName +
                            " message=" + failure.message,
                        failure
                    )
                } finally {
                    if (sampleIndex == sampleOffsetsMs.lastIndex) {
                        observer.shutdown()
                    }
                }
            }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    /**
     * Dispatches one isolated fixture preparation path. Invoked only by the ProcessRecovery
     * Activity; all databases and markers belong to this disposable build variant.
     */
    fun prepareScenario(scenario: String) {
        when (scenario) {
            ProcessRecoveryHarnessActivity.SCENARIO_BEFORE_WORKER_START -> prepareBeforeWorkerStart()
            ProcessRecoveryHarnessActivity.SCENARIO_JOURNAL_COMMIT_BEFORE_ACK -> prepareJournalCommitCrash()
            ProcessRecoveryHarnessActivity.SCENARIO_ACK_BEFORE_RECEIPT_CLEANUP -> prepareAckBeforeReceiptCleanupCrash()
            ProcessRecoveryHarnessActivity.SCENARIO_RETRY_SCHEDULED -> prepareRetryScheduling()
            else -> error("Unsupported ProcessRecovery scenario: " + scenario)
        }
    }

    private fun prepareBeforeWorkerStart() {
        val eventId = seedOneEvent()
        val request = OneTimeWorkRequestBuilder<ExecutionOutboxDeliveryWorker>()
            .setInitialDelay(INITIAL_WORK_DELAY_SECONDS, TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(applicationContext).enqueueUniqueWork(
            ExecutionOutboxDeliveryWorker.UNIQUE_WORK_NAME,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request
        ).result.get(15, TimeUnit.SECONDS)

        val workInfo = latestWorkInfo()
            ?: error("WorkManager did not persist the delayed delivery request")
        check(workInfo.state == WorkInfo.State.ENQUEUED && workInfo.runAttemptCount == 0) {
            "Expected delayed delivery ENQUEUED with zero attempts; got " +
                workInfo.state + " attempts=" + workInfo.runAttemptCount
        }
        check(experiment5Database.executionOutboxDao().get(eventId) != null) {
            "The ProcessRecovery Outbox fixture was not persisted"
        }
        check(runBlocking { journalDatabase.executionJournalDao().countAll() } == 0) {
            "Journal must be empty before the delayed Worker starts"
        }
        signalFixtureState("before-worker-start", eventId)
        Log.i(LOG_TAG, "HARNESS_PREPARED scenario=before-worker-start eventId=" + eventId)
    }

    private fun prepareJournalCommitCrash() {
        armCheckpoint(CHECKPOINT_AFTER_JOURNAL_COMMIT)
        val eventId = seedOneEvent()
        ExecutionOutboxDeliveryWorker.enqueue(applicationContext)
        awaitMarker(CHECKPOINT_AFTER_JOURNAL_COMMIT)

        check(runBlocking { journalDatabase.executionJournalDao().countAll() } == 1)
        check(runBlocking {
            journalDatabase.executionJournalDao().findOutboxReceiptByEventId(eventId)
        } != null)
        check(experiment5Database.executionOutboxDao().get(eventId) != null)
        signalFixtureState("journal-commit-before-ack", eventId)
        Log.i(LOG_TAG, "HARNESS_PREPARED scenario=journal-commit-before-ack eventId=" + eventId)
    }

    private fun prepareAckBeforeReceiptCleanupCrash() {
        armCheckpoint(CHECKPOINT_AFTER_OUTBOX_ACK)
        val eventId = seedOneEvent()
        ExecutionOutboxDeliveryWorker.enqueue(applicationContext)
        awaitMarker(CHECKPOINT_AFTER_OUTBOX_ACK)

        check(runBlocking { journalDatabase.executionJournalDao().countAll() } == 1)
        check(experiment5Database.executionOutboxDao().get(eventId) == null)
        check(runBlocking {
            journalDatabase.executionJournalDao().findOutboxReceiptByEventId(eventId)
        } != null)
        signalFixtureState("ack-before-receipt-cleanup", eventId)
        Log.i(LOG_TAG, "HARNESS_PREPARED scenario=ack-before-receipt-cleanup eventId=" + eventId)
    }

    private fun prepareRetryScheduling() {
        setTransientFailuresRemaining(1)
        val eventId = seedOneEvent()
        ExecutionOutboxDeliveryWorker.enqueue(applicationContext)
        val deadline = System.currentTimeMillis() + RETRY_FIXTURE_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val info = latestWorkInfo()
            val row = experiment5Database.executionOutboxDao().get(eventId)
            if (info != null &&
                info.state == WorkInfo.State.ENQUEUED &&
                info.runAttemptCount >= 1 &&
                row != null &&
                row.attemptCount == 1 &&
                row.nextAttemptAtEpochMs > System.currentTimeMillis()
            ) {
                check(runBlocking { journalDatabase.executionJournalDao().countAll() } == 0) {
                    "Journal must remain empty before the persisted retry is recovered"
                }
                signalFixtureState("retry-scheduled", eventId)
                signalMarker(MARKER_RETRY_SCHEDULED)
                Log.i(
                    LOG_TAG,
                    "HARNESS_PREPARED scenario=retry-scheduled eventId=" + eventId +
                        " runAttemptCount=" + info.runAttemptCount +
                        " nextAttemptAtEpochMs=" + row.nextAttemptAtEpochMs
                )
                return
            }
            if (info?.state == WorkInfo.State.FAILED) {
                error("WorkManager retry fixture failed before the host-controlled kill")
            }
            Thread.sleep(200)
        }
        error("Timed out waiting for persisted WorkManager retry scheduling")
    }

    private fun seedOneEvent(): String {
        val executionId = UUID.randomUUID()
        val eventId = UUID.randomUUID()
        val occurredAt = System.currentTimeMillis()
        val event = AtlasEvent(
            eventId = eventId,
            occurredAtEpochMs = occurredAt,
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
                occurredAtEpochMs = occurredAt,
                createdAtEpochMs = occurredAt,
                encodedEvent = encoded
            )
        )
        return eventIdText
    }

    private fun latestWorkInfo(): WorkInfo? =
        WorkManager.getInstance(applicationContext)
            .getWorkInfosForUniqueWork(ExecutionOutboxDeliveryWorker.UNIQUE_WORK_NAME)
            .get(15, TimeUnit.SECONDS)
            .lastOrNull()

    private fun signalFixtureState(scenario: String, eventId: String) {
        val outbox = experiment5Database.executionOutboxDao().get(eventId)
        val journalCount = runBlocking { journalDatabase.executionJournalDao().countAll() }
        val receiptCount = runBlocking {
            journalDatabase.executionJournalDao().getAllOutboxReceipts().size
        }
        val workInfo = latestWorkInfo()
        signalMarker(
            MARKER_FIXTURE_STATE,
            mapOf(
                "scenario" to scenario,
                "eventId" to eventId,
                "journalCount" to journalCount.toString(),
                "outboxCount" to experiment5Database.executionOutboxDao().countAll().toString(),
                "receiptCount" to receiptCount.toString(),
                "outboxAttemptCount" to (outbox?.attemptCount ?: 0).toString(),
                "nextAttemptAtEpochMs" to (outbox?.nextAttemptAtEpochMs ?: 0L).toString(),
                "workState" to (workInfo?.state?.name ?: "UNKNOWN"),
                "workRunAttemptCount" to (workInfo?.runAttemptCount ?: -1).toString()
            )
        )
    }

    private fun awaitMarker(marker: String, timeoutMs: Long = 60_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (markerExists(marker)) return
            Thread.sleep(100)
        }
        error("Timed out waiting for ProcessRecovery checkpoint: " + marker)
    }

    override suspend fun appendOutboxEvent(
        encodedEvent: String,
        outboxSequence: Long
    ): JournalAppendResult {
        signalMarker(MARKER_WORKER_STARTED)
        if (consumeTransientFailure()) {
            signalMarker(MARKER_TRANSIENT_FAILURE)
            return JournalAppendResult.Failed
        }

        val result = when (val decoded = AtlasEventCodec.decode(encodedEvent)) {
            is DecodeResult.Accepted ->
                journalRepository.appendFromOutbox(decoded.snapshot, outboxSequence)
            DecodeResult.Invalid ->
                JournalAppendResult.Rejected(
                    org.atlas.prototype.observability.journal.JournalRejection.INVALID_EVENT
                )
        }

        if (result is JournalAppendResult.Duplicate) {
            signalMarker(MARKER_JOURNAL_DUPLICATE)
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
        signalMarker(
            MARKER_CLEANUP_STARTED,
            mapOf("existingOutboxEventCount" to existingOutboxEventIds.size.toString())
        )
        val deleted = journalRepository.cleanupOrphanOutboxReceipts(existingOutboxEventIds)
        if (deleted != null) {
            signalMarker(
                MARKER_CLEANUP_COMPLETED,
                mapOf("deletedReceiptCount" to deleted.toString())
            )
            if (deleted > 0) signalMarker(MARKER_ORPHAN_RECEIPT_CLEANED)
            signalMarker(MARKER_WORKER_COMPLETED)
        }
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

    fun signalMarker(marker: String, details: Map<String, String> = emptyMap()) {
        val payload = (
            listOf(
                "processInstanceId=" + processInstanceId,
                "pid=" + Process.myPid(),
                "timestampEpochMs=" + System.currentTimeMillis()
            ) + details.map { (key, value) -> key + "=" + value }
        ).joinToString("\n", postfix = "\n")
        val destination = markerFile(marker)
        val temporary = File(markerDirectory, marker + ".marker.tmp")
        temporary.writeText(payload)
        if (destination.exists()) {
            check(destination.delete()) { "Could not replace ProcessRecovery marker: " + marker }
        }
        check(temporary.renameTo(destination)) {
            "Could not atomically publish ProcessRecovery marker: " + marker
        }
        Log.i(
            LOG_TAG,
            "MARKER:" + marker + " processInstanceId=" + processInstanceId +
                " pid=" + Process.myPid()
        )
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
        const val MARKER_RETRY_SCHEDULED = "retry-scheduled"
        const val MARKER_TRANSIENT_FAILURE = "transient-failure"
        const val MARKER_JOURNAL_DUPLICATE = "journal-duplicate"
        const val MARKER_ORPHAN_RECEIPT_CLEANED = "orphan-receipt-cleaned"
        const val MARKER_CLEANUP_STARTED = "cleanup-started"
        const val MARKER_CLEANUP_COMPLETED = "cleanup-completed"
        const val MARKER_FIXTURE_STATE = "fixture-state"

        private const val INITIAL_WORK_DELAY_SECONDS = 45L
        private const val RETRY_FIXTURE_TIMEOUT_MS = 25_000L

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
