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
    private var clockNow = 1_700_000_000_000L

    private fun openInMemory() {
        database = Room.inMemoryDatabaseBuilder(context, ExecutionJournalDatabase::class.java)
            .allowMainThreadQueries().build()
        repository = ExecutionJournalRepository(database, clock = { clockNow })
    }

    private fun openFile(file: File) {
        require(JournalDatabaseNameGuard.isAllowed(file.name))
        database = Room.databaseBuilder(context, ExecutionJournalDatabase::class.java, file.absolutePath)
            .addMigrations(
                ExecutionJournalMigrations.MIGRATION_1_2,
                ExecutionJournalMigrations.MIGRATION_2_3
            )
            .allowMainThreadQueries().build()
        repository = ExecutionJournalRepository(database, clock = { clockNow })
    }

    private fun execution(
        id: UUID = UUID.randomUUID(),
        eventId: UUID = UUID.randomUUID(),
        actionId: UUID? = null
    ) = snapshot(AtlasEvent(
        eventId = eventId,
        occurredAtEpochMs = clockNow,
        scope = EventScope.EXECUTION,
        eventType = EventType.EXECUTION_PHASE_CHANGED,
        source = ComponentCode.TERMUX_ADAPTER,
        actionId = actionId,
        executionId = id,
        severity = EventSeverity.INFO,
        recordingClass = RecordingClass.DIAGNOSTIC,
        phase = EventPhase.EXECUTING,
        diagnosticCode = DiagnosticCode.NONE,
        payload = ExecutionAttributes(
            AdapterCode.FAKE, ExecutionPhase.RUNNING, DispatchState.DISPATCHED, 1
        )
    ))

    private fun action(
        id: UUID = UUID.randomUUID(),
        eventId: UUID = UUID.randomUUID()
    ) = snapshot(AtlasEvent(
        eventId = eventId,
        occurredAtEpochMs = clockNow,
        scope = EventScope.ACTION,
        eventType = EventType.ACTION_REQUESTED,
        source = ComponentCode.ACTION_ENGINE,
        actionId = id,
        severity = EventSeverity.INFO,
        recordingClass = RecordingClass.DIAGNOSTIC,
        payload = ActionAttributes(ActionKind.CREATE_DIRECTORY, ValidationResult.ACCEPTED)
    ))

    private fun snapshot(event: AtlasEvent) =
        (SafeEventSnapshot.capture(event) as SnapshotResult.Accepted).snapshot

    @Before fun setUp() = openInMemory()

    @After fun tearDown() {
        if (::database.isInitialized && database.isOpen) database.close()
        ownedDirectory?.deleteRecursively()
    }

    @Test fun actionAndExecutionStreamsHaveIndependentSequencesAndReads() = runBlocking {
        val actionId = UUID.randomUUID()
        val executionId = UUID.randomUUID()
        assertEquals(JournalAppendResult.Appended(1L), repository.append(action(actionId)))
        assertEquals(JournalAppendResult.Appended(2L), repository.append(action(actionId)))
        assertEquals(JournalAppendResult.Appended(1L), repository.append(execution(executionId)))
        assertEquals(
            listOf(1L, 2L),
            (repository.readAction(actionId) as JournalReadResult.Success).records.map { it.sequence }
        )
        assertEquals(
            listOf(1L),
            (repository.readExecution(executionId) as JournalReadResult.Success).records.map { it.sequence }
        )
    }

    @Test fun executionPreservesOptionalActionCorrelation() = runBlocking {
        val actionId = UUID.randomUUID()
        val executionId = UUID.randomUUID()
        val event = execution(executionId, actionId = actionId)
        assertEquals(JournalAppendResult.Appended(1L), repository.append(event))
        val read = repository.readExecution(executionId) as JournalReadResult.Success
        assertEquals(actionId, read.records.single().snapshot.event.actionId)
        val row = database.executionJournalDao().findByEventId(event.event.eventId.toString())!!
        assertEquals(JournalStreamType.EXECUTION, row.streamType)
        assertEquals(executionId.toString(), row.streamId)
        assertEquals(actionId.toString(), row.actionId)
        assertEquals(clockNow, row.storedAtEpochMs)
    }

    @Test fun eventIdIsGlobalAcrossStreamsAndSameStreamReplayIsIdempotent() = runBlocking {
        val eventId = UUID.randomUUID()
        val actionId = UUID.randomUUID()
        val executionId = UUID.randomUUID()
        val first = action(actionId, eventId)
        assertEquals(JournalAppendResult.Appended(1L), repository.append(first))
        assertEquals(JournalAppendResult.Duplicate(1L), repository.append(first))
        assertEquals(
            JournalAppendResult.Conflict,
            repository.append(execution(executionId, eventId))
        )
        assertEquals(1, repository.countForAction(actionId))
        assertEquals(0, repository.countForExecution(executionId))
    }

    @Test fun changedEnvelopeWithSameEventIdConflictsWithinOneStream() = runBlocking {
        val executionId = UUID.randomUUID()
        val eventId = UUID.randomUUID()
        val original = execution(executionId, eventId)
        val changed = snapshot(original.event.copy(occurredAtEpochMs = clockNow + 123L))
        assertEquals(JournalAppendResult.Appended(1L), repository.append(original))
        assertEquals(JournalAppendResult.Conflict, repository.append(changed))
        assertEquals(1, repository.countForExecution(executionId))
    }

    @Test fun applicationScopeIsRejectedAndDoesNotPersist() = runBlocking {
        val app = snapshot(AtlasEvent(
            eventId = UUID.randomUUID(),
            occurredAtEpochMs = clockNow,
            scope = EventScope.APPLICATION,
            eventType = EventType.APP_LIFECYCLE,
            source = ComponentCode.APPLICATION,
            severity = EventSeverity.INFO,
            recordingClass = RecordingClass.USER_VISIBLE,
            payload = LifecycleAttributes(LifecycleKind.PROCESS_STARTED, ProcessState.CREATED)
        ))
        assertEquals(
            JournalAppendResult.Rejected(JournalRejection.NON_JOURNAL_SCOPE),
            repository.append(app)
        )
        assertEquals(0, database.executionJournalDao().countAll())
    }

    @Test fun concurrentAppendsAllocateUniqueSequencesForBothStreamTypes() = runBlocking {
        val executionIds = List(4) { UUID.randomUUID() }
        val actionIds = List(4) { UUID.randomUUID() }
        val results = (0 until 400).map { index ->
            async(Dispatchers.IO) {
                if (index % 2 == 0) {
                    repository.append(execution(executionIds[(index / 2) % 4]))
                } else {
                    repository.append(action(actionIds[(index / 2) % 4]))
                }
            }
        }.awaitAll()
        assertEquals(400, results.count { it is JournalAppendResult.Appended })
        executionIds.forEach { id ->
            val records = (repository.readExecution(id) as JournalReadResult.Success).records
            assertEquals((1L..50L).toList(), records.map { it.sequence })
        }
        actionIds.forEach { id ->
            val records = (repository.readAction(id) as JournalReadResult.Success).records
            assertEquals((1L..50L).toList(), records.map { it.sequence })
        }
    }

    @Test fun failedInsertRollsBackSequenceAndNextAppendSucceeds() = runBlocking {
        val event = execution()
        database.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER fail_journal_insert BEFORE INSERT ON observability_journal_events
            BEGIN SELECT RAISE(ABORT, 'injected failure'); END
        """.trimIndent())
        assertEquals(JournalAppendResult.Failed, repository.append(event))
        assertEquals(0, database.executionJournalDao().countAll())
        database.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_journal_insert")
        assertEquals(JournalAppendResult.Appended(1L), repository.append(event))
    }

    @Test fun corruptedStreamMetadataIsRejectedOnRead() = runBlocking {
        val event = execution()
        val corruptedStreamId = UUID.randomUUID()
        assertEquals(JournalAppendResult.Appended(1L), repository.append(event))
        database.openHelper.writableDatabase.execSQL(
            "UPDATE observability_journal_events SET streamId = ? WHERE eventId = ?",
            arrayOf(corruptedStreamId.toString(), event.event.eventId.toString())
        )
        assertEquals(JournalReadResult.Failed, repository.readExecution(corruptedStreamId))
    }

    @Test fun restartPreservesRowsAndSequenceAndActiveDatabaseNameGuardStillRejects() = runBlocking {
        ownedDirectory = Files.createTempDirectory("atlas-journal-restart").toFile()
        val file = File(ownedDirectory, "isolated-journal-test.db")
        val id = UUID.randomUUID()
        database.close()
        openFile(file)
        assertEquals(JournalAppendResult.Appended(1L), repository.append(execution(id)))
        database.close()
        openFile(file)
        assertEquals(
            listOf(1L),
            (repository.readExecution(id) as JournalReadResult.Success).records.map { it.sequence }
        )
        assertEquals(JournalAppendResult.Appended(2L), repository.append(execution(id)))
        assertFalse(JournalDatabaseNameGuard.isAllowed("atlas-executions.db"))
        assertFalse(JournalDatabaseNameGuard.isAllowed("../atlas-executions.db"))
        assertTrue(JournalDatabaseNameGuard.isAllowed("isolated-journal-test.db"))
    }

    @Test fun rowCapEvictionKeepsSequenceCheckpointForAnActiveStream() = runBlocking {
        val bounded = ExecutionJournalRepository(
            database,
            clock = { clockNow },
            retentionPolicy = JournalRetentionPolicy(maxRows = 2, maxAgeMs = 30L * 24L * 60L * 60L * 1000L)
        )
        val evictedStream = UUID.randomUUID()
        assertEquals(JournalAppendResult.Appended(1L), bounded.append(execution(evictedStream)))
        clockNow += 1L
        assertEquals(JournalAppendResult.Appended(1L), bounded.append(execution()))
        clockNow += 1L
        assertEquals(JournalAppendResult.Appended(1L), bounded.append(execution()))
        assertEquals(0, bounded.countForExecution(evictedStream))
        assertEquals(
            1L,
            database.executionJournalDao()
                .findStreamState(JournalStreamType.EXECUTION, evictedStream.toString())!!.lastSequence
        )

        clockNow += 1L
        assertEquals(JournalAppendResult.Appended(2L), bounded.append(execution(evictedStream)))
        val records = (bounded.readExecution(evictedStream) as JournalReadResult.Success).records
        assertEquals(listOf(2L), records.map { it.sequence })
        assertEquals(2, database.executionJournalDao().countAll())
    }

    @Test fun returningAfterAgeExpiryStartsANewStreamEpoch() = runBlocking {
        val id = UUID.randomUUID()
        assertEquals(JournalAppendResult.Appended(1L), repository.append(execution(id)))
        clockNow += JournalRetentionPolicy.DEFAULT_MAX_AGE_MS + 1L

        // Expiry must happen before sequence allocation; callers need not remember to prune first.
        assertEquals(JournalAppendResult.Appended(1L), repository.append(execution(id)))
        val records = (repository.readExecution(id) as JournalReadResult.Success).records
        assertEquals(listOf(1L), records.map { it.sequence })
        assertEquals(1, repository.countForExecution(id))
    }

    @Test fun explicitPruneRemovesExpiredRowsAndInactiveStreamCheckpoint() = runBlocking {
        val id = UUID.randomUUID()
        assertEquals(JournalAppendResult.Appended(1L), repository.append(execution(id)))
        clockNow += JournalRetentionPolicy.DEFAULT_MAX_AGE_MS + 1L
        repository.pruneExpired()
        assertEquals(0, repository.countForExecution(id))
        assertNull(
            database.executionJournalDao()
                .findStreamState(JournalStreamType.EXECUTION, id.toString())
        )
    }

    @Test fun readLimitRemainsBounded() = runBlocking {
        val id = UUID.randomUUID()
        assertEquals(
            JournalReadResult.Rejected(JournalRejection.INVALID_LIMIT),
            repository.readExecution(id, 0)
        )
        assertEquals(
            JournalReadResult.Rejected(JournalRejection.INVALID_LIMIT),
            repository.readAction(id, ExecutionJournalRepository.MAX_READ_LIMIT + 1)
        )
        assertEquals(JournalReadResult.Success(emptyList()), repository.readExecution(id, 1))
    }
}
