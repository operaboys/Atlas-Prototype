package org.atlas.prototype.observability.runtime

import android.content.Context
import android.os.Process
import androidx.room.Room
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import android.content.SharedPreferences
import org.atlas.prototype.observability.ObservabilityDispatchResult
import org.atlas.prototype.observability.ObservabilitySinkDispatcher
import org.atlas.prototype.observability.journal.ExecutionJournalDatabase
import org.atlas.prototype.observability.journal.ExecutionJournalMigrations
import org.atlas.prototype.observability.journal.ExecutionJournalRepository
import org.atlas.prototype.observability.journal.JournalAppendResult
import org.atlas.prototype.observability.journal.JournalReadResult
import org.atlas.prototype.observability.journal.JournalDatabaseNameGuard
import org.atlas.prototype.observability.sink.FileDiagnosticSink
import org.atlas.prototype.observability.producer.AtlasEventEmitter
import org.atlas.prototype.observability.producer.Experiment5EventProducer
import org.atlas.prototype.observability.producer.Experiment5Telemetry
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Runtime composition for the prototype diagnostic logger.
 *
 * This class owns a dedicated Room journal and bounded file sink. It has no reference to
 * AtlasExecutionDatabase and performs all sink work away from Android lifecycle callbacks.
 */
data class DiagnosticExport(val complete: Boolean, val text: String)

class PrototypeObservabilityRuntime(
    context: Context,
    private val processIdProvider: () -> Int = { Process.myPid() },
    private val processInstanceIdProvider: () -> UUID = { UUID.randomUUID() }
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecyclePrefs: SharedPreferences =
        appContext.getSharedPreferences(LIFECYCLE_PREFS_NAME, Context.MODE_PRIVATE)
    private val journalDatabase: ExecutionJournalDatabase
    private val journalRepository: ExecutionJournalRepository
    private val fileSink: FileDiagnosticSink
    private val dispatcher: ObservabilitySinkDispatcher
    private val dispatchCounters = ConcurrentHashMap<String, AtomicLong>()
    private val dispatchJobs = ConcurrentHashMap.newKeySet<Job>()
    private val dispatchGeneration = AtomicLong()

    val producer: Experiment5EventProducer

    init {
        check(JournalDatabaseNameGuard.isAllowed(JOURNAL_DATABASE_NAME))
        journalDatabase = Room.databaseBuilder(
            appContext,
            ExecutionJournalDatabase::class.java,
            JOURNAL_DATABASE_NAME
        ).addMigrations(
            ExecutionJournalMigrations.MIGRATION_1_2,
            ExecutionJournalMigrations.MIGRATION_2_3,
            ExecutionJournalMigrations.MIGRATION_3_4
        ).build()
        fileSink = FileDiagnosticSink(
            File(appContext.noBackupFilesDir, DIAGNOSTIC_DIRECTORY)
        )
        journalRepository = ExecutionJournalRepository(journalDatabase)
        dispatcher = ObservabilitySinkDispatcher(fileSink, journalRepository)
        val processId = processIdProvider().takeIf { it > 0 }
        val processInstanceId = processId?.let { processInstanceIdProvider() }
        producer = Experiment5EventProducer(
            emitter = AtlasEventEmitter { event ->
                // Keep Termux/UI callbacks non-blocking while retaining in-flight dispatch jobs.
                dispatchGeneration.incrementAndGet()
                val job = scope.launch {
                    try {
                        recordDispatchResult(dispatcher.dispatch(event))
                    } catch (cancelled: CancellationException) {
                        incrementDispatchCounter("dispatch.cancelled")
                        throw cancelled
                    } catch (_: Exception) {
                        incrementDispatchCounter("dispatch.unexpected_failure")
                    }
                }
                dispatchJobs.add(job)
                job.invokeOnCompletion { dispatchJobs.remove(job) }
            },
            processId = processId,
            processInstanceId = processInstanceId
        )
    }

    fun start() {
        Experiment5Telemetry.producer = producer
        val previousForegroundWasUnobserved = lifecyclePrefs.getBoolean(KEY_LAST_FOREGROUND, false)
        lifecyclePrefs.edit().putBoolean(KEY_LAST_FOREGROUND, false).apply()
        if (previousForegroundWasUnobserved) producer.previousTerminationUnobserved()
        scope.launch { journalRepository.pruneExpired() }
    }

    fun foregroundObserved() {
        lifecyclePrefs.edit().putBoolean(KEY_LAST_FOREGROUND, true).apply()
        producer.foregroundObserved()
    }

    fun backgroundObserved() {
        lifecyclePrefs.edit().putBoolean(KEY_LAST_FOREGROUND, false).apply()
        producer.backgroundObserved()
    }

    /**
     * Snapshot of completed dispatch outcomes. Keys are bounded enum/reason labels only;
     * no event payloads, command text, paths, URIs, or exception messages are retained.
     */
    fun dispatchHealthSnapshot(): Map<String, Long> =
        dispatchCounters.entries
            .associate { it.key to it.value.get() }
            .toSortedMap()

    private fun incrementDispatchCounter(key: String) {
        dispatchCounters.computeIfAbsent(key) { AtomicLong() }.incrementAndGet()
    }

    private fun recordDispatchResult(result: ObservabilityDispatchResult) {
        when (result) {
            is ObservabilityDispatchResult.Rejected -> {
                incrementDispatchCounter("dispatch.rejected.${result.reason.name}")
            }
            is ObservabilityDispatchResult.Attempted -> {
                incrementDispatchCounter("dispatch.attempted")
                incrementDispatchCounter("file.${result.file.name}")
                when (val journal = result.journal) {
                    is JournalAppendResult.Appended -> incrementDispatchCounter("journal.APPENDED")
                    is JournalAppendResult.Duplicate -> incrementDispatchCounter("journal.DUPLICATE")
                    is JournalAppendResult.Rejected -> incrementDispatchCounter("journal.REJECTED.${journal.reason.name}")
                    JournalAppendResult.Conflict -> incrementDispatchCounter("journal.CONFLICT")
                    JournalAppendResult.Failed -> incrementDispatchCounter("journal.FAILED")
                }
            }
        }
    }

    /**
     * Human-readable export of the file sink's line-oriented ATLAS_EVENT_V1 event records
     * and bounded dispatch outcome counters. Newlines separate encoded fields and records.
     * File records remain asynchronous; this is not a flush barrier.
     */
    fun readAll(): String {
        val records = readFileRecords()
        val health = fileSink.healthSnapshot()
        val dispatchSummary = dispatchHealthSnapshot().entries.joinToString("\n") {
            "${it.key}=${it.value}"
        }.ifEmpty { "No dispatch outcomes completed yet." }
        val eventText = if (records.isEmpty()) "No structured diagnostic events have been written yet."
        else records.joinToString(separator = "\n")
        return eventText + "\n\n-- Dispatch outcome counters --\n" + dispatchSummary +
            "\n\n-- Diagnostic sink health --\n" +
            "state=${health.state}; queue=${health.queueSize}/${health.queueCapacity}; " +
            "highWater=${health.queueHighWaterMark}; writeFailures=${health.writeFailures}; " +
            "overflowDrops=${health.overflowDrops}; contentionDrops=${health.contentionDrops}; " +
            "coalesced=${health.coalescedEvents}; degradedDrops=${health.degradedQueueDrops}; " +
            "policyRejections=${health.policyRejections}; invalidRejections=${health.invalidRejections}"
    }

    /** Waits for quiescent dispatch, flushes the file queue, and exports both retained sinks. */
    suspend fun exportAll(timeoutMs: Long = DEFAULT_EXPORT_TIMEOUT_MS): DiagnosticExport {
        require(timeoutMs in 1L..MAX_EXPORT_TIMEOUT_MS)
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        fun remainingMs() = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(0L)
        val drained = kotlinx.coroutines.withTimeoutOrNull(remainingMs().coerceAtLeast(1L)) {
            while (true) {
                val generation = dispatchGeneration.get()
                dispatchJobs.toList().forEach { it.join() }
                if (dispatchJobs.isEmpty() && dispatchGeneration.get() == generation) break
            }
            true
        } ?: false
        val generationAtBarrier = dispatchGeneration.get()
        val fileFlushed = drained && remainingMs() > 0L && kotlinx.coroutines.withContext(Dispatchers.IO) { fileSink.flush(remainingMs()) }
        val stable = dispatchGeneration.get() == generationAtBarrier
        val fileRecords = kotlinx.coroutines.withContext(Dispatchers.IO) { readFileRecords() }
        val journalResult = if (drained && stable) {
            kotlinx.coroutines.withTimeoutOrNull(remainingMs().coerceAtLeast(1L)) {
                journalRepository.readRecent(MAX_EXPORT_JOURNAL_ROWS)
            } ?: JournalReadResult.Failed
        } else JournalReadResult.Failed
        val journalTotal = kotlinx.coroutines.withTimeoutOrNull(remainingMs().coerceAtLeast(1L)) {
            journalRepository.countAll()
        }
        val journalRecords = (journalResult as? JournalReadResult.Success)?.records
        val health = fileSink.healthSnapshot()
        val counters = dispatchHealthSnapshot()
        val reasons = mutableListOf<String>()
        if (!drained) reasons += "dispatch_drain_timeout"
        if (!fileFlushed) reasons += "file_sink_flush_incomplete"
        if (!stable) reasons += "new_events_arrived_during_export"
        if (health.state != org.atlas.prototype.observability.sink.FileWriterHealth.HEALTHY) reasons += "file_sink_not_healthy"
        if (health.overflowDrops + health.contentionDrops + health.coalescedEvents + health.degradedQueueDrops + health.policyRejections + health.invalidRejections + health.oversizeRejections + health.closedRejections + health.degradedRejections + health.writeFailures > 0L) reasons += "file_sink_loss_or_rejection_counters"
        if (journalRecords == null) reasons += "journal_read_failed"
        if (journalTotal == null) reasons += "journal_count_unavailable"
        if (journalTotal != null && journalTotal > MAX_EXPORT_JOURNAL_ROWS) reasons += "journal_export_truncated"
        if (dispatchGeneration.get() != generationAtBarrier) reasons += "new_events_arrived_during_export"
        if (counters.any { (key, value) -> value > 0L && isLossOrRejectionCounter(key) }) reasons += "dispatch_outcome_loss_or_rejection_counters"
        val complete = reasons.isEmpty()
        val dispatchText = counters.entries.joinToString("\n") { "${it.key}=${it.value}" }.ifEmpty { "No dispatch outcomes completed." }
        val fileText = fileRecords.joinToString("\n")
        val journalText = journalRecords.orEmpty().joinToString("\n") { org.atlas.prototype.observability.codec.AtlasEventCodec.encode(it.snapshot) }
        val text = buildString {
            appendLine("ATLAS DIAGNOSTIC EXPORT")
            appendLine("export.complete=$complete")
            appendLine("export.reasons=${reasons.joinToString(",").ifEmpty { "none" }}")
            appendLine("export.dispatch_drained=$drained")
            appendLine("export.file_flush_completed=$fileFlushed")
            appendLine("export.file_flush_semantics=queue_drained_and_file_handles_closed_not_fsync")
            appendLine("export.file_records=${fileRecords.size}")
            appendLine("export.journal_records=${journalRecords?.size ?: 0}")
            appendLine("export.journal_total_rows=${journalTotal ?: "unknown"}")
            appendLine("-- FILE SINK RECORDS (retained files only) --")
            if (fileText.isEmpty()) appendLine("No retained file-sink records.") else appendLine(fileText)
            appendLine("-- ROOM JOURNAL RECORDS (bounded newest slice) --")
            if (journalText.isEmpty()) appendLine("No journal records in export slice.") else appendLine(journalText)
            appendLine("-- DISPATCH OUTCOME COUNTERS --")
            appendLine(dispatchText)
            appendLine("-- FILE SINK HEALTH --")
            appendLine("state=${health.state}; queue=${health.queueSize}/${health.queueCapacity}; highWater=${health.queueHighWaterMark}; writeFailures=${health.writeFailures}; overflowDrops=${health.overflowDrops}; contentionDrops=${health.contentionDrops}; coalesced=${health.coalescedEvents}; degradedDrops=${health.degradedQueueDrops}; policyRejections=${health.policyRejections}; invalidRejections=${health.invalidRejections}; oversizeRejections=${health.oversizeRejections}; closedRejections=${health.closedRejections}; degradedRejections=${health.degradedRejections}")
        }
        return DiagnosticExport(complete, text)
    }

    private fun readFileRecords(): List<String> {
        val files = File(appContext.noBackupFilesDir, DIAGNOSTIC_DIRECTORY).listFiles()
            ?.filter { it.isFile && it.name.matches(Regex("atlas-diagnostic-[0-9]+\\.log")) }
            ?.sortedByDescending { it.name.substringAfterLast('-').substringBefore('.').toIntOrNull() ?: -1 }
            ?: emptyList()
        return files.flatMap { file -> runCatching { file.readLines() }.getOrDefault(emptyList()).mapNotNull { line ->
            runCatching { String(Base64.getDecoder().decode(line), Charsets.UTF_8) }.getOrNull()
        } }
    }

    /**
     * Durable Outbox delivery entry point. Decode and revalidate the immutable payload
     * before using the Journal's receipt-backed idempotent append transaction.
     */
    suspend fun appendOutboxEvent(
        encodedEvent: String,
        outboxSequence: Long
    ): JournalAppendResult = when (val decoded = org.atlas.prototype.observability.codec.AtlasEventCodec.decode(encodedEvent)) {
        is org.atlas.prototype.observability.codec.DecodeResult.Accepted ->
            journalRepository.appendFromOutbox(decoded.snapshot, outboxSequence)
        org.atlas.prototype.observability.codec.DecodeResult.Invalid ->
            JournalAppendResult.Rejected(org.atlas.prototype.observability.journal.JournalRejection.INVALID_EVENT)
    }

    suspend fun cleanupOrphanOutboxReceipts(existingOutboxEventIds: Set<String>): Int? =
        journalRepository.cleanupOrphanOutboxReceipts(existingOutboxEventIds)

    suspend fun readExecution(executionId: UUID): JournalReadResult =
        journalRepository.readExecution(executionId)

    override fun close() {
        Experiment5Telemetry.producer = Experiment5EventProducer()
        scope.cancel()
        fileSink.close()
        journalDatabase.close()
    }

    companion object {
        internal fun isLossOrRejectionCounter(key: String): Boolean =
            key.startsWith("dispatch.rejected") ||
                key.startsWith("dispatch.cancelled") ||
                key.startsWith("dispatch.unexpected_failure") ||
                key.startsWith("file.DROPPED") ||
                key.startsWith("file.REJECTED") ||
                key == "file.ADMISSION_FAILED" ||
                (key.startsWith("journal.REJECTED") && key != "journal.REJECTED.NON_JOURNAL_SCOPE") ||
                key == "journal.FAILED" ||
                key == "journal.CONFLICT"

        const val JOURNAL_DATABASE_NAME = "atlas-observability-journal.db"
        const val DIAGNOSTIC_DIRECTORY = "atlas-diagnostics"
        private const val LIFECYCLE_PREFS_NAME = "atlas-observability-lifecycle"
        private const val KEY_LAST_FOREGROUND = "last_foreground"
        const val DEFAULT_EXPORT_TIMEOUT_MS = 3_000L
        const val MAX_EXPORT_TIMEOUT_MS = 10_000L
        const val MAX_EXPORT_JOURNAL_ROWS = 500
    }
}
