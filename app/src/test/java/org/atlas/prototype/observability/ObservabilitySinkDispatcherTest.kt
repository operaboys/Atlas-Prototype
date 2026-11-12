package org.atlas.prototype.observability

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.atlas.prototype.observability.codec.AtlasEventCodec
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
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ObservabilitySinkDispatcherTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var database: ExecutionJournalDatabase
    private lateinit var journal: ExecutionJournalRepository
    private lateinit var directory: File
    private lateinit var fileSink: FileDiagnosticSink

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(context, ExecutionJournalDatabase::class.java)
            .allowMainThreadQueries().build()
        journal = ExecutionJournalRepository(database)
        directory = Files.createTempDirectory("atlas-d1-dispatcher").toFile()
        fileSink = FileDiagnosticSink(directory)
    }

    @After
    fun tearDown() {
        if (::fileSink.isInitialized) fileSink.close()
        if (::database.isInitialized && database.isOpen) database.close()
        if (::directory.isInitialized) directory.deleteRecursively()
    }

    private fun event(
        eventId: UUID = UUID.randomUUID(),
        executionId: UUID = UUID.randomUUID(),
        recordingClass: RecordingClass = RecordingClass.DIAGNOSTIC,
        contractVersion: Int = AtlasEvent.CURRENT_CONTRACT_VERSION,
        actionId: UUID? = null
    ) = AtlasEvent(
        contractVersion = contractVersion,
        eventId = eventId,
        occurredAtEpochMs = 1_700_000_000_000L,
        scope = EventScope.EXECUTION,
        eventType = EventType.EXECUTION_PHASE_CHANGED,
        source = ComponentCode.TERMUX_ADAPTER,
        actionId = actionId,
        executionId = executionId,
        severity = EventSeverity.INFO,
        recordingClass = recordingClass,
        phase = EventPhase.EXECUTING,
        diagnosticCode = DiagnosticCode.NONE,
        payload = ExecutionAttributes(
            adapterCode = AdapterCode.FAKE,
            executionPhase = ExecutionPhase.RUNNING,
            dispatchState = DispatchState.DISPATCHED,
            attempt = 1
        )
    )


    private fun actionEvent(
        actionId: UUID,
        eventId: UUID = UUID.randomUUID()
    ) = AtlasEvent(
        eventId = eventId,
        occurredAtEpochMs = 1_700_000_000_000L,
        scope = EventScope.ACTION,
        eventType = EventType.ACTION_REQUESTED,
        source = ComponentCode.ACTION_ENGINE,
        actionId = actionId,
        severity = EventSeverity.INFO,
        recordingClass = RecordingClass.DIAGNOSTIC,
        payload = ActionAttributes(ActionKind.CREATE_DIRECTORY, ValidationResult.ACCEPTED)
    )

    private fun applicationEvent(
        eventId: UUID = UUID.randomUUID()
    ) = AtlasEvent(
        eventId = eventId,
        occurredAtEpochMs = 1_700_000_000_000L,
        scope = EventScope.APPLICATION,
        eventType = EventType.APP_LIFECYCLE,
        source = ComponentCode.APPLICATION,
        severity = EventSeverity.INFO,
        recordingClass = RecordingClass.USER_VISIBLE,
        payload = LifecycleAttributes(LifecycleKind.PROCESS_STARTED, ProcessState.CREATED)
    )

    private fun persistedText(): String =
        directory.listFiles().orEmpty().filter { it.isFile }
            .joinToString("\n") { it.readText(StandardCharsets.US_ASCII) }
            .lineSequence().filter { it.isNotBlank() }
            .map { String(Base64.getDecoder().decode(it), StandardCharsets.UTF_8) }
            .joinToString("\n")

    private fun await(description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(description, condition())
    }

    @Test
    fun oneCapturedSafeEventReachesBothRealSinksWithCanonicalPayload() = runBlocking {
        val canonicalEvent = event()
        val expected = (SafeEventSnapshot.capture(canonicalEvent) as SnapshotResult.Accepted).snapshot
        val result = ObservabilitySinkDispatcher(fileSink, journal).dispatch(canonicalEvent)
        assertTrue(result is ObservabilityDispatchResult.Attempted)
        val dispatched = result as ObservabilityDispatchResult.Attempted
        assertEquals(FileAdmissionResult.ACCEPTED, dispatched.file)
        assertEquals(JournalAppendResult.Appended(1L), dispatched.journal)
        await("file sink should persist the event") { persistedText().contains("eventId=${canonicalEvent.eventId}") }

        val row = database.executionJournalDao().findByEventId(canonicalEvent.eventId.toString())
        assertNotNull(row)
        val filePayload = persistedText().trim()
        val journalPayload = row!!.encodedEvent
        assertEquals(AtlasEventCodec.encode(expected), filePayload)
        assertEquals(filePayload, journalPayload)
        val readBack = journal.readExecution(canonicalEvent.executionId!!)
        assertTrue(readBack is JournalReadResult.Success)
        val decoded = (readBack as JournalReadResult.Success).records.single().snapshot
        assertEquals(filePayload, AtlasEventCodec.encode(decoded))
        assertEquals(canonicalEvent.eventId, dispatched.eventId)
    }


    @Test
    fun actionAndExecutionDispatchUseIndependentJournalSequencesAndPreserveCorrelation() = runBlocking {
        val actionId = UUID.randomUUID()
        val executionId = UUID.randomUUID()
        val firstAction = actionEvent(actionId)
        val secondAction = actionEvent(actionId)
        val execution = event(executionId = executionId, actionId = actionId)
        val dispatcher = ObservabilitySinkDispatcher(fileSink, journal)

        val first = dispatcher.dispatch(firstAction) as ObservabilityDispatchResult.Attempted
        val second = dispatcher.dispatch(secondAction) as ObservabilityDispatchResult.Attempted
        val executionResult = dispatcher.dispatch(execution) as ObservabilityDispatchResult.Attempted

        assertEquals(FileAdmissionResult.ACCEPTED, first.file)
        assertEquals(FileAdmissionResult.ACCEPTED, second.file)
        assertEquals(FileAdmissionResult.ACCEPTED, executionResult.file)
        assertEquals(JournalAppendResult.Appended(1L), first.journal)
        assertEquals(JournalAppendResult.Appended(2L), second.journal)
        assertEquals(JournalAppendResult.Appended(1L), executionResult.journal)

        await("all three events should reach the file sink") {
            val text = persistedText()
            text.contains("eventId=${firstAction.eventId}") &&
                text.contains("eventId=${secondAction.eventId}") &&
                text.contains("eventId=${execution.eventId}")
        }

        val actionRead = journal.readAction(actionId) as JournalReadResult.Success
        assertEquals(listOf(1L, 2L), actionRead.records.map { it.sequence })
        assertEquals(
            listOf(firstAction.eventId, secondAction.eventId),
            actionRead.records.map { it.snapshot.event.eventId }
        )

        val executionRead = journal.readExecution(executionId) as JournalReadResult.Success
        assertEquals(listOf(1L), executionRead.records.map { it.sequence })
        assertEquals(actionId, executionRead.records.single().snapshot.event.actionId)
        val row = database.executionJournalDao().findByEventId(execution.eventId.toString())!!
        assertEquals(actionId.toString(), row.actionId)
    }

    @Test
    fun applicationScopeIsAcceptedByFileButRejectedByJournal() = runBlocking {
        val application = applicationEvent()
        val result = ObservabilitySinkDispatcher(fileSink, journal).dispatch(application)
            as ObservabilityDispatchResult.Attempted

        assertEquals(FileAdmissionResult.ACCEPTED, result.file)
        assertEquals(
            JournalAppendResult.Rejected(org.atlas.prototype.observability.journal.JournalRejection.NON_JOURNAL_SCOPE),
            result.journal
        )
        await("application event should reach the file sink") {
            persistedText().contains("eventId=${application.eventId}")
        }
        assertEquals(0, database.executionJournalDao().countAll())
    }

    @Test
    fun fileAdmissionExceptionDoesNotSuppressJournalAttempt() = runBlocking {
        val calls = AtomicInteger()
        val dispatcher = ObservabilitySinkDispatcher(
            fileOffer = { throw IOException("D1_FILE_FAILURE_SENTINEL") },
            journalAppend = { snapshot ->
                calls.incrementAndGet()
                journal.appendValidatedSnapshot(snapshot)
            }
        )
        val result = dispatcher.dispatch(event()) as ObservabilityDispatchResult.Attempted
        assertEquals(FileAdmissionResult.ADMISSION_FAILED, result.file)
        assertEquals(JournalAppendResult.Appended(1L), result.journal)
        assertEquals(1, calls.get())
        assertFalse(database.executionJournalDao().findByEventId(result.eventId.toString())!!.encodedEvent
            .contains("D1_FILE_FAILURE_SENTINEL"))
    }

    @Test
    fun journalFailureDoesNotSuppressFilePersistence() = runBlocking {
        val sentinel = "D1_JOURNAL_FAILURE_SENTINEL"
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER d1_fail_journal_insert
            BEFORE INSERT ON observability_journal_events
            BEGIN
                SELECT RAISE(ABORT, '$sentinel');
            END
            """.trimIndent()
        )
        val result = ObservabilitySinkDispatcher(fileSink, journal).dispatch(event())
            as ObservabilityDispatchResult.Attempted
        assertEquals(FileAdmissionResult.ACCEPTED, result.file)
        assertEquals(JournalAppendResult.Failed, result.journal)
        await("file sink should persist despite journal failure") {
            persistedText().contains("eventId=${result.eventId}")
        }
        assertFalse(persistedText().contains(sentinel))
        assertEquals(0, database.executionJournalDao().countAll())
    }

    @Test
    fun duplicateJournalEventRemainsTypedAndDoesNotDuplicateJournalRows() = runBlocking {
        val canonicalEvent = event()
        val dispatcher = ObservabilitySinkDispatcher(fileSink, journal)
        val first = dispatcher.dispatch(canonicalEvent) as ObservabilityDispatchResult.Attempted
        val second = dispatcher.dispatch(canonicalEvent) as ObservabilityDispatchResult.Attempted
        assertEquals(JournalAppendResult.Appended(1L), first.journal)
        assertEquals(JournalAppendResult.Duplicate(1L), second.journal)
        assertEquals(1, database.executionJournalDao().countAll())
    }

    @Test
    fun privacyRejectedAndMalformedEventsReachNeitherSink() = runBlocking {
        val fileCalls = AtomicInteger()
        val journalCalls = AtomicInteger()
        val dispatcher = ObservabilitySinkDispatcher(
            fileOffer = { fileCalls.incrementAndGet(); FileAdmissionOutcome.ACCEPTED },
            journalAppend = { journalCalls.incrementAndGet(); JournalAppendResult.Appended(1L) }
        )
        val rejected = listOf(
            RecordingClass.USER_VISIBLE,
            RecordingClass.DIAGNOSTIC,
            RecordingClass.DEVELOPER_DEBUG
        ).map { channel ->
            val unsafe = event(recordingClass = channel).copy(
                eventType = EventType.DIAGNOSTIC_ERROR,
                severity = EventSeverity.ERROR,
                diagnosticCode = DiagnosticCode.EXECUTION_FAILED,
                payload = DiagnosticErrorAttributes(
                    ExceptionKind.ILLEGAL_STATE, emptyList(),
                    listOf(SanitizedStackFrame(ComponentCode.TERMUX_ADAPTER, "dispatch", 42)),
                    DiagnosticCode.EXECUTION_FAILED, retryable = false
                )
            )
            dispatcher.dispatch(unsafe)
        }
        val malformed = dispatcher.dispatch(event(contractVersion = 999))
        rejected.forEachIndexed { index, result ->
            assertTrue(
                "unsafe metadata must be rejected for ${listOf(RecordingClass.USER_VISIBLE, RecordingClass.DIAGNOSTIC, RecordingClass.DEVELOPER_DEBUG)[index]}",
                result is ObservabilityDispatchResult.Rejected
            )
        }
        assertTrue(malformed is ObservabilityDispatchResult.Rejected)
        assertEquals(0, fileCalls.get())
        assertEquals(0, journalCalls.get())
    }

    @Test
    fun cancellationPropagatesAfterFileAdmissionWithoutPretendingAtomicity() = runBlocking {
        val dispatcher = ObservabilitySinkDispatcher(
            fileOffer = fileSink::offer,
            journalAppend = { throw CancellationException("D1_TEST_CANCELLATION") }
        )
        try {
            dispatcher.dispatch(event())
            fail("cancellation must propagate")
        } catch (_: CancellationException) {
            // Expected: the file admission may already have happened; no cross-sink atomicity.
        }
        await("file delivery may remain after journal cancellation") {
            persistedText().contains("eventId=")
        }
    }

    @Test
    fun bothSinksReceiveTheSameSingleCapturedSnapshotInstance() = runBlocking {
        val fileSnapshot = java.util.concurrent.atomic.AtomicReference<SafeEventSnapshot?>()
        val journalSnapshot = java.util.concurrent.atomic.AtomicReference<SafeEventSnapshot?>()
        val dispatcher = ObservabilitySinkDispatcher(
            fileOffer = { snapshot -> fileSnapshot.set(snapshot); FileAdmissionOutcome.ACCEPTED },
            journalAppend = { snapshot ->
                journalSnapshot.set(snapshot)
                JournalAppendResult.Appended(1L)
            }
        )
        dispatcher.dispatch(event())
        assertNotNull(fileSnapshot.get())
        assertSame(fileSnapshot.get(), journalSnapshot.get())
    }

}
