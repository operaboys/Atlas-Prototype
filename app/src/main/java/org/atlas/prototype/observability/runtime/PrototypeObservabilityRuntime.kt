package org.atlas.prototype.observability.runtime

import android.content.Context
import android.os.Process
import androidx.room.Room
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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

    val producer: Experiment5EventProducer

    init {
        check(JournalDatabaseNameGuard.isAllowed(JOURNAL_DATABASE_NAME))
        journalDatabase = Room.databaseBuilder(
            appContext,
            ExecutionJournalDatabase::class.java,
            JOURNAL_DATABASE_NAME
        ).addMigrations(
            ExecutionJournalMigrations.MIGRATION_1_2,
            ExecutionJournalMigrations.MIGRATION_2_3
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
                // Keep Termux/UI callbacks non-blocking, but never discard the dispatch result.
                scope.launch {
                    try {
                        recordDispatchResult(dispatcher.dispatch(event))
                    } catch (cancelled: CancellationException) {
                        incrementDispatchCounter("dispatch.cancelled")
                        throw cancelled
                    } catch (_: Exception) {
                        incrementDispatchCounter("dispatch.unexpected_failure")
                    }
                }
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
     * Human-readable export of the file sink's canonical JSON event records and bounded
     * dispatch outcome counters. File records remain asynchronous; this is not a flush barrier.
     */
    fun readAll(): String {
        val files = File(appContext.noBackupFilesDir, DIAGNOSTIC_DIRECTORY)
            .listFiles()
            ?.filter { it.isFile && it.name.matches(Regex("atlas-diagnostic-[0-9]+\\.log")) }
            ?.sortedByDescending {
                it.name.substringAfterLast('-').substringBefore('.').toIntOrNull() ?: -1
            }
            ?: emptyList()
        val records = files.flatMap { file ->
            runCatching { file.readLines() }.getOrDefault(emptyList()).mapNotNull { line ->
                runCatching {
                    String(Base64.getDecoder().decode(line), Charsets.UTF_8)
                }.getOrNull()
            }
        }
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

    suspend fun readExecution(executionId: UUID): JournalReadResult =
        journalRepository.readExecution(executionId)

    override fun close() {
        Experiment5Telemetry.producer = Experiment5EventProducer()
        scope.cancel()
        fileSink.close()
        journalDatabase.close()
    }

    companion object {
        const val JOURNAL_DATABASE_NAME = "atlas-observability-journal.db"
        const val DIAGNOSTIC_DIRECTORY = "atlas-diagnostics"
        private const val LIFECYCLE_PREFS_NAME = "atlas-observability-lifecycle"
        private const val KEY_LAST_FOREGROUND = "last_foreground"
    }
}
