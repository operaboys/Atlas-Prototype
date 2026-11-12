package org.atlas.prototype.observability

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.atlas.prototype.observability.codec.SafeEventSnapshot
import org.atlas.prototype.observability.codec.SnapshotResult
import org.atlas.prototype.observability.journal.ExecutionJournalDatabase
import org.atlas.prototype.observability.journal.ExecutionJournalRepository
import org.atlas.prototype.observability.journal.JournalAppendResult
import org.atlas.prototype.observability.journal.JournalReadResult
import org.atlas.prototype.observability.model.*
import org.atlas.prototype.observability.sink.FileDiagnosticSink
import org.atlas.prototype.observability.sink.FileAdmissionOutcome
import org.atlas.prototype.observability.taxonomy.DiagnosticCode
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ObservabilitySinkIsolationTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var database: ExecutionJournalDatabase
    private lateinit var journal: ExecutionJournalRepository
    private lateinit var directory: File

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            context,
            ExecutionJournalDatabase::class.java
        ).allowMainThreadQueries().build()
        journal = ExecutionJournalRepository(database)
        directory = Files.createTempDirectory("atlas-c3-sink-isolation").toFile()
    }

    @After
    fun tearDown() {
        if (::database.isInitialized && database.isOpen) database.close()
        if (::directory.isInitialized) directory.deleteRecursively()
    }

    private fun snapshot(): SafeEventSnapshot {
        val event = AtlasEvent(
            eventId = UUID.randomUUID(),
            occurredAtEpochMs = 1_700_000_000_000L,
            scope = EventScope.EXECUTION,
            eventType = EventType.EXECUTION_PHASE_CHANGED,
            source = ComponentCode.TERMUX_ADAPTER,
            executionId = UUID.randomUUID(),
            severity = EventSeverity.INFO,
            recordingClass = RecordingClass.DIAGNOSTIC,
            phase = EventPhase.EXECUTING,
            diagnosticCode = DiagnosticCode.NONE,
            payload = ExecutionAttributes(
                adapterCode = AdapterCode.FAKE,
                executionPhase = ExecutionPhase.RUNNING,
                dispatchState = DispatchState.DISPATCHED,
                attempt = 1
            )
        )
        return (SafeEventSnapshot.capture(event) as SnapshotResult.Accepted).snapshot
    }

    private fun await(description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(description, condition())
    }

    private fun persistedText(): String =
        directory.listFiles().orEmpty()
            .filter { it.isFile }
            .joinToString("\n") { it.readText(StandardCharsets.US_ASCII) }
            .lineSequence()
            .filter { it.isNotBlank() }
            .map { String(Base64.getDecoder().decode(it), StandardCharsets.UTF_8) }
            .joinToString("\n")

    @Test
    fun fileSinkFailureDoesNotPreventIndependentJournalAppendAndRead() = runBlocking {
        val event = snapshot()
        val sinkFailureSentinel = "C3_FILE_SINK_FAILURE_SENTINEL"
        val fileSink = FileDiagnosticSink(
            directory,
            onDiskWrite = { _, _ -> throw IOException(sinkFailureSentinel) }
        )

        try {
            assertEquals(FileAdmissionOutcome.ACCEPTED, fileSink.offer(event))
            await("file sink should report its own degraded state") {
                fileSink.dropCounts().degraded
            }
            assertEquals(1L, fileSink.dropCounts().writeFailures)

            assertEquals(JournalAppendResult.Appended(1L), journal.append(event))
            val read = journal.readExecution(event.event.executionId!!)
            assertTrue(read is JournalReadResult.Success)
            assertEquals(1, (read as JournalReadResult.Success).records.size)
            assertEquals(1, database.executionJournalDao().countAll())
            val journalRow = database.executionJournalDao().findByEventId(event.event.eventId.toString())
            assertNotNull(journalRow)
            assertFalse(journalRow!!.encodedEvent.contains(sinkFailureSentinel))
            assertFalse(persistedText().contains(sinkFailureSentinel))
        } finally {
            fileSink.close()
        }
    }

    @Test
    fun journalInsertFailureDoesNotPreventIndependentFilePersistenceOrLeakFailureText() = runBlocking {
        val event = snapshot()
        val journalFailureSentinel = "C3_JOURNAL_INSERT_FAILURE_SENTINEL"
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER c3_fail_journal_insert
            BEFORE INSERT ON observability_journal_events
            BEGIN
                SELECT RAISE(ABORT, '$journalFailureSentinel');
            END
            """.trimIndent()
        )

        val fileSink = FileDiagnosticSink(directory)
        try {
            assertEquals(JournalAppendResult.Failed, journal.append(event))
            assertEquals(0, database.executionJournalDao().countAll())

            assertEquals(FileAdmissionOutcome.ACCEPTED, fileSink.offer(event))
            await("file sink should persist despite journal failure") {
                persistedText().contains("eventId=${event.event.eventId}")
            }

            val stored = persistedText()
            assertTrue(stored.contains("eventId=${event.event.eventId}"))
            assertFalse(stored.contains(journalFailureSentinel))
            assertEquals(0, database.executionJournalDao().countAll())
        } finally {
            fileSink.close()
        }
    }

    @Test
    fun disallowedStructuredMetadataIsRejectedBeforeEitherSinkForEveryRecordingChannel() = runBlocking {
        val fileSink = FileDiagnosticSink(directory)
        try {
            val dispatcher = ObservabilitySinkDispatcher(fileSink, journal)
            listOf(
                RecordingClass.USER_VISIBLE,
                RecordingClass.DIAGNOSTIC,
                RecordingClass.DEVELOPER_DEBUG
            ).forEach { channel ->
                val unsafe = snapshot().event.copy(
                    recordingClass = channel,
                    eventType = EventType.DIAGNOSTIC_ERROR,
                    severity = EventSeverity.ERROR,
                    diagnosticCode = DiagnosticCode.EXECUTION_FAILED,
                    payload = DiagnosticErrorAttributes(
                        ExceptionKind.ILLEGAL_STATE, emptyList(),
                        listOf(SanitizedStackFrame(ComponentCode.TERMUX_ADAPTER, "dispatch", 42)),
                        DiagnosticCode.EXECUTION_FAILED, retryable = false
                    )
                )
                assertTrue(
                    "unsafe metadata must be rejected for $channel",
                    dispatcher.dispatch(unsafe) is ObservabilityDispatchResult.Rejected
                )
            }
            assertEquals(0, database.executionJournalDao().countAll())
            assertTrue(directory.listFiles().orEmpty().none { it.isFile && it.length() > 0L })
        } finally {
            fileSink.close()
        }
    }
}
