package org.atlas.prototype.observability.journal

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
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
class ExecutionJournalOutboxReceiptTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var database: ExecutionJournalDatabase
    private lateinit var repository: ExecutionJournalRepository
    private var ownedDirectory: File? = null
    private var now = 10_000L

    @Before fun setUp() = openInMemory()

    private fun openInMemory(policy: JournalRetentionPolicy = JournalRetentionPolicy()) {
        database = Room.inMemoryDatabaseBuilder(context, ExecutionJournalDatabase::class.java)
            .allowMainThreadQueries().build()
        repository = ExecutionJournalRepository(database, clock = { now }, retentionPolicy = policy)
    }

    private fun openFile(file: File) {
        database = Room.databaseBuilder(
            context, ExecutionJournalDatabase::class.java, file.absolutePath
        ).addMigrations(
            ExecutionJournalMigrations.MIGRATION_1_2,
            ExecutionJournalMigrations.MIGRATION_2_3,
            ExecutionJournalMigrations.MIGRATION_3_4
        ).allowMainThreadQueries().build()
        repository = ExecutionJournalRepository(database, clock = { now })
    }

    private fun execution(
        id: UUID = UUID.randomUUID(),
        eventId: UUID = UUID.randomUUID(),
        occurredAt: Long = now
    ): SafeEventSnapshot {
        val event = AtlasEvent(
            eventId = eventId,
            occurredAtEpochMs = occurredAt,
            scope = EventScope.EXECUTION,
            eventType = EventType.EXECUTION_PHASE_CHANGED,
            source = ComponentCode.TERMUX_ADAPTER,
            executionId = id,
            severity = EventSeverity.INFO,
            recordingClass = RecordingClass.DIAGNOSTIC,
            phase = EventPhase.EXECUTING,
            diagnosticCode = DiagnosticCode.NONE,
            payload = ExecutionAttributes(
                AdapterCode.FAKE, ExecutionPhase.RUNNING, DispatchState.DISPATCHED, 1
            )
        )
        return (SafeEventSnapshot.capture(event) as SnapshotResult.Accepted).snapshot
    }

    @After fun tearDown() {
        if (::database.isInitialized && database.isOpen) database.close()
        ownedDirectory?.deleteRecursively()
    }

    @Test fun appendAndReplayUseDurableReceiptAndSamePayloadIsDuplicate() = runBlocking {
        val id = UUID.randomUUID()
        val snapshot = execution(id)
        assertEquals(JournalAppendResult.Appended(1L), repository.appendFromOutbox(snapshot, 1L))
        assertEquals(JournalAppendResult.Duplicate(1L), repository.appendFromOutbox(snapshot, 1L))

        val receipt = database.executionJournalDao()
            .findOutboxReceiptByEventId(snapshot.event.eventId.toString())!!
        assertEquals(id.toString(), receipt.executionId)
        assertEquals(1L, receipt.outboxSequence)
        assertEquals(1L, receipt.journalSequence)
        assertEquals(64, receipt.payloadSha256.length)
    }

    @Test fun sameEventIdWithChangedPayloadConflicts() = runBlocking {
        val id = UUID.randomUUID()
        val original = execution(id)
        assertEquals(JournalAppendResult.Appended(1L), repository.appendFromOutbox(original, 1L))
        val changed = (SafeEventSnapshot.capture(
            original.event.copy(occurredAtEpochMs = now + 1L)
        ) as SnapshotResult.Accepted).snapshot
        assertEquals(JournalAppendResult.Conflict, repository.appendFromOutbox(changed, 1L))
    }

    @Test fun sameEventIdCannotBeReusedForAnotherOutboxSequence() = runBlocking {
        val id = UUID.randomUUID()
        val snapshot = execution(id)
        assertEquals(JournalAppendResult.Appended(1L), repository.appendFromOutbox(snapshot, 1L))
        assertEquals(JournalAppendResult.Conflict, repository.appendFromOutbox(snapshot, 2L))
        assertEquals(
            1L,
            database.executionJournalDao()
                .findOutboxReceiptByEventId(snapshot.event.eventId.toString())!!.outboxSequence
        )
    }

    @Test fun sameExecutionRevisionCannotBeClaimedByAnotherEventId() = runBlocking {
        val id = UUID.randomUUID()
        assertEquals(JournalAppendResult.Appended(1L), repository.appendFromOutbox(execution(id), 4L))
        assertEquals(
            JournalAppendResult.Conflict,
            repository.appendFromOutbox(execution(id), 4L)
        )
    }

    @Test fun legacyJournalRowCanSeedAnIdempotentOutboxReceipt() = runBlocking {
        val snapshot = execution()
        assertEquals(JournalAppendResult.Appended(1L), repository.append(snapshot))
        assertEquals(JournalAppendResult.Duplicate(1L), repository.appendFromOutbox(snapshot, 1L))
        assertNotNull(database.executionJournalDao()
            .findOutboxReceiptByEventId(snapshot.event.eventId.toString()))
        assertEquals(1, database.executionJournalDao().countAll())
    }

    @Test fun receiptSurvivesEventRowPruningAndProtectsStreamCheckpointUntilOutboxGone() = runBlocking {
        repository = ExecutionJournalRepository(
            database,
            clock = { now },
            retentionPolicy = JournalRetentionPolicy(maxRows = 1, maxAgeMs = 100L)
        )
        val executionId = UUID.randomUUID()
        val outboxEvent = execution(executionId)
        assertEquals(JournalAppendResult.Appended(1L), repository.appendFromOutbox(outboxEvent, 1L))

        now += 1L
        assertEquals(JournalAppendResult.Appended(1L), repository.append(execution()))
        assertEquals(1, database.executionJournalDao().countAll())
        assertNull(database.executionJournalDao().findByEventId(outboxEvent.event.eventId.toString()))

        now += 200L
        repository.pruneExpired()
        assertEquals(1, database.executionJournalDao().getAllOutboxReceipts().size)
        assertNotNull(database.executionJournalDao()
            .findStreamState(JournalStreamType.EXECUTION, executionId.toString()))
        assertEquals(JournalAppendResult.Duplicate(1L), repository.appendFromOutbox(outboxEvent, 1L))

        assertEquals(0, repository.cleanupOrphanOutboxReceipts(setOf(outboxEvent.event.eventId.toString())))
        assertEquals(1, repository.cleanupOrphanOutboxReceipts(emptySet()))
        repository.pruneExpired()
        assertNull(database.executionJournalDao()
            .findStreamState(JournalStreamType.EXECUTION, executionId.toString()))
    }

    @Test fun receiptSurvivesJournalDatabaseReopen() = runBlocking {
        ownedDirectory = Files.createTempDirectory("atlas-journal-outbox-receipt").toFile()
        val file = File(ownedDirectory, "isolated-journal-test.db")
        val id = UUID.randomUUID()
        val snapshot = execution(id)
        database.close()
        openFile(file)

        assertEquals(JournalAppendResult.Appended(1L), repository.appendFromOutbox(snapshot, 3L))
        database.close()
        openFile(file)
        assertEquals(JournalAppendResult.Duplicate(1L), repository.appendFromOutbox(snapshot, 3L))
    }

    @Test fun invalidOutboxSequenceIsRejected() = runBlocking {
        assertEquals(
            JournalAppendResult.Rejected(JournalRejection.INVALID_EVENT),
            repository.appendFromOutbox(execution(), 0L)
        )
        assertEquals(0, database.executionJournalDao().countAll())
    }
}
