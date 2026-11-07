package org.atlas.prototype.observability.journal

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.atlas.prototype.observability.codec.SafeEventSnapshot
import org.atlas.prototype.observability.codec.SnapshotResult
import org.atlas.prototype.observability.model.*
import org.atlas.prototype.observability.taxonomy.DiagnosticCode
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExecutionJournalRepositoryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var database: ExecutionJournalDatabase
    private lateinit var repository: ExecutionJournalRepository
    private var ownedDirectory: File? = null

    private fun openInMemory() {
        database = Room.inMemoryDatabaseBuilder(
            context,
            ExecutionJournalDatabase::class.java
        ).allowMainThreadQueries().build()
        repository = ExecutionJournalRepository(database)
    }

    private fun openFile(file: File) {
        require(JournalDatabaseNameGuard.isAllowed(file.name))
        database = Room.databaseBuilder(
            context,
            ExecutionJournalDatabase::class.java,
            file.absolutePath
        ).allowMainThreadQueries().build()
        repository = ExecutionJournalRepository(database)
    }

    private fun executionSnapshot(
        executionId: UUID = UUID.randomUUID(),
        eventId: UUID = UUID.randomUUID(),
        occurredAt: Long = 1_700_000_000_000L,
        recordingClass: RecordingClass = RecordingClass.P1,
        severity: EventSeverity = EventSeverity.INFO
    ): SafeEventSnapshot {
        val event = AtlasEvent(
            eventId = eventId,
            occurredAtEpochMs = occurredAt,
            scope = EventScope.EXECUTION,
            eventType = EventType.EXECUTION_PHASE_CHANGED,
            source = ComponentCode.TERMUX_ADAPTER,
            actionId = null,
            executionId = executionId,
            severity = severity,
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
        return (SafeEventSnapshot.capture(event) as SnapshotResult.Accepted).snapshot
    }

    private fun actionSnapshot(): SafeEventSnapshot {
        val event = AtlasEvent(
            eventId = UUID.randomUUID(),
            occurredAtEpochMs = 1_700_000_000_000L,
            scope = EventScope.ACTION,
            eventType = EventType.ACTION_REQUESTED,
            source = ComponentCode.ACTION_ENGINE,
            actionId = UUID.randomUUID(),
            severity = EventSeverity.INFO,
            recordingClass = RecordingClass.P1,
            payload = ActionAttributes(ActionKind.CREATE_DIRECTORY, ValidationResult.ACCEPTED)
        )
        return (SafeEventSnapshot.capture(event) as SnapshotResult.Accepted).snapshot
    }

    private fun applicationSnapshot(): SafeEventSnapshot {
        val event = AtlasEvent(
            eventId = UUID.randomUUID(),
            occurredAtEpochMs = 1_700_000_000_000L,
            scope = EventScope.APPLICATION,
            eventType = EventType.APP_LIFECYCLE,
            source = ComponentCode.APPLICATION,
            severity = EventSeverity.INFO,
            recordingClass = RecordingClass.P0,
            payload = LifecycleAttributes(LifecycleKind.PROCESS_STARTED, ProcessState.CREATED)
        )
        return (SafeEventSnapshot.capture(event) as SnapshotResult.Accepted).snapshot
    }

    @Before
    fun setUp() {
        openInMemory()
    }

    @After
    fun tearDown() {
        if (::database.isInitialized && database.isOpen) database.close()
        ownedDirectory?.deleteRecursively()
    }

    @Test
    fun appendsAndReadsCanonicalSafeEventSnapshot() = runBlocking {
        val snapshot = executionSnapshot()
        val result = repository.append(snapshot)
        assertEquals(JournalAppendResult.Appended(1L), result)

        val read = repository.readExecution(snapshot.event.executionId!!)
        assertTrue(read is JournalReadResult.Success)
        val records = (read as JournalReadResult.Success).records
        assertEquals(1, records.size)
        assertEquals(1L, records.single().sequence)
        assertEquals(snapshot.event, records.single().snapshot.event)
    }

    @Test
    fun identicalEventReplayIsIdempotentAndConflictingReuseDoesNotMutate() = runBlocking {
        val eventId = UUID.randomUUID()
        val executionId = UUID.randomUUID()
        val original = executionSnapshot(executionId = executionId, eventId = eventId)
        val changed = executionSnapshot(
            executionId = executionId,
            eventId = eventId,
            occurredAt = 1_700_000_000_123L
        )

        assertEquals(JournalAppendResult.Appended(1L), repository.append(original))
        assertEquals(JournalAppendResult.Duplicate(1L), repository.append(original))
        assertEquals(JournalAppendResult.Conflict, repository.append(changed))
        assertEquals(1, repository.countForExecution(executionId))
    }

    @Test
    fun acceptsBothAllowedDiagnosticRecordingClasses() = runBlocking {
        val p0 = executionSnapshot(recordingClass = RecordingClass.P0)
        val p1 = executionSnapshot(recordingClass = RecordingClass.P1)
        assertEquals(JournalAppendResult.Appended(1L), repository.append(p0))
        assertEquals(JournalAppendResult.Appended(1L), repository.append(p1))
        assertEquals(1, repository.countForExecution(p0.event.executionId!!))
        assertEquals(1, repository.countForExecution(p1.event.executionId!!))
    }

    @Test
    fun rejectsNonExecutionScopeAndActionIdBearingExecutionBeforePersistence() = runBlocking {
        assertEquals(
            JournalAppendResult.Rejected(JournalRejection.NON_EXECUTION_SCOPE),
            repository.append(actionSnapshot())
        )
        assertEquals(
            JournalAppendResult.Rejected(JournalRejection.NON_EXECUTION_SCOPE),
            repository.append(applicationSnapshot())
        )

        val actionIdEvent = executionSnapshot().event.copy(actionId = UUID.randomUUID())
        val actionIdSnapshot = (SafeEventSnapshot.capture(actionIdEvent) as SnapshotResult.Accepted).snapshot
        assertEquals(
            JournalAppendResult.Rejected(JournalRejection.ACTION_ID_PRESENT),
            repository.append(actionIdSnapshot)
        )
        assertEquals(0, database.executionJournalDao().countAll())
    }

    @Test
    fun p2AndP3AndInvalidEventsAreRejectedBeforeJournalAppend() = runBlocking {
        val p2 = executionSnapshot().event.copy(recordingClass = RecordingClass.P2)
        val p3 = executionSnapshot().event.copy(recordingClass = RecordingClass.P3)
        assertTrue(SafeEventSnapshot.capture(p2) is SnapshotResult.Rejected)
        assertTrue(SafeEventSnapshot.capture(p3) is SnapshotResult.Rejected)

        val invalid = executionSnapshot().event.copy(occurredAtEpochMs = 0L)
        assertTrue(SafeEventSnapshot.capture(invalid) is SnapshotResult.Rejected)
        assertEquals(0, database.executionJournalDao().countAll())
    }

    @Test
    fun sequencesAreIndependentPerExecutionAndReadsFollowSequenceNotTimestamp() = runBlocking {
        val firstExecution = UUID.randomUUID()
        val secondExecution = UUID.randomUUID()
        val first = executionSnapshot(firstExecution, occurredAt = 1_700_000_000_200L)
        val second = executionSnapshot(firstExecution, occurredAt = 1_700_000_000_100L)
        val other = executionSnapshot(secondExecution, occurredAt = 1_700_000_000_050L)

        assertEquals(JournalAppendResult.Appended(1L), repository.append(first))
        assertEquals(JournalAppendResult.Appended(2L), repository.append(second))
        assertEquals(JournalAppendResult.Appended(1L), repository.append(other))

        val read = repository.readExecution(firstExecution) as JournalReadResult.Success
        assertEquals(listOf(1L, 2L), read.records.map { it.sequence })
        assertEquals(
            listOf(first.event.eventId, second.event.eventId),
            read.records.map { it.snapshot.event.eventId }
        )
        assertEquals(1, repository.countForExecution(secondExecution))
    }

    @Test
    fun concurrentAppendsAllocateUniqueContiguousSequencesAcrossExecutions() = runBlocking {
        val executionIds = (0 until 8).map { UUID.randomUUID() }
        val results = (0 until 800).map { index ->
            async(Dispatchers.IO) {
                val executionId = executionIds[index % executionIds.size]
                repository.append(executionSnapshot(executionId = executionId))
            }
        }.awaitAll()

        assertEquals(800, results.count { it is JournalAppendResult.Appended })
        assertTrue(results.all { it is JournalAppendResult.Appended })
        executionIds.forEach { executionId ->
            val read = repository.readExecution(executionId) as JournalReadResult.Success
            assertEquals(100, read.records.size)
            assertEquals((1L..100L).toList(), read.records.map { it.sequence })
            assertEquals(100, repository.countForExecution(executionId))
        }
    }

    @Test
    fun committedEventsAndSequenceContinuitySurviveCloseAndReopen() = runBlocking {
        ownedDirectory = Files.createTempDirectory("atlas-journal-restart").toFile()
        val file = File(ownedDirectory, "isolated-journal-test.db")
        val executionId = UUID.randomUUID()
        val first = executionSnapshot(executionId = executionId)
        val second = executionSnapshot(executionId = executionId)

        // The persistence assertions must use the file-backed database from the start.
        // The in-memory database created by @Before is intentionally not part of this test.
        database.close()
        openFile(file)

        assertEquals(JournalAppendResult.Appended(1L), repository.append(first))
        assertEquals(JournalAppendResult.Appended(2L), repository.append(second))
        database.close()

        openFile(file)
        val read = repository.readExecution(executionId) as JournalReadResult.Success
        assertEquals(listOf(1L, 2L), read.records.map { it.sequence })
        assertEquals(JournalAppendResult.Appended(3L), repository.append(executionSnapshot(executionId)))
    }

    @Test
    fun failedInsertRollsBackAndNextSuccessfulAppendUsesSameSequence() = runBlocking {
        val snapshot = executionSnapshot()
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER fail_execution_journal_insert
            BEFORE INSERT ON observability_execution_events
            BEGIN
                SELECT RAISE(ABORT, 'injected journal insert failure');
            END
            """.trimIndent()
        )

        assertEquals(JournalAppendResult.Failed, repository.append(snapshot))
        assertEquals(0, database.executionJournalDao().countAll())

        database.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_execution_journal_insert")
        assertEquals(JournalAppendResult.Appended(1L), repository.append(snapshot))
        assertEquals(1, database.executionJournalDao().countAll())
    }

    @Test
    fun activeDatabaseNameIsRejectedWithoutResolvingOrOpeningIt() {
        assertFalse(JournalDatabaseNameGuard.isAllowed("atlas-executions.db"))
        assertFalse(JournalDatabaseNameGuard.isAllowed("ATLAS-EXECUTIONS.DB"))
        assertFalse(JournalDatabaseNameGuard.isAllowed("../atlas-executions.db"))
        assertFalse(JournalDatabaseNameGuard.isAllowed("."))
        assertFalse(JournalDatabaseNameGuard.isAllowed(".."))
        assertFalse(JournalDatabaseNameGuard.isAllowed("/data/data/app/atlas-executions.db"))
        assertTrue(JournalDatabaseNameGuard.isAllowed("isolated-journal-test.db"))
        assertTrue(JournalDatabaseNameGuard.isAllowed("observability-journal-v1"))
    }

    @Test
    fun readLimitIsBoundedAndInvalidLimitsAreRejected() = runBlocking {
        val executionId = UUID.randomUUID()
        assertEquals(
            JournalReadResult.Rejected(JournalRejection.INVALID_LIMIT),
            repository.readExecution(executionId, 0)
        )
        assertEquals(
            JournalReadResult.Rejected(JournalRejection.INVALID_LIMIT),
            repository.readExecution(executionId, ExecutionJournalRepository.MAX_READ_LIMIT + 1)
        )
        assertEquals(JournalReadResult.Success(emptyList()), repository.readExecution(executionId, 1))
    }
}
