package org.atlas.prototype.infrastructure.persistence

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.atlas.prototype.observability.codec.AtlasEventCodec
import org.atlas.prototype.observability.codec.DecodeResult
import org.atlas.prototype.observability.codec.SafeEventSnapshot
import org.atlas.prototype.observability.codec.SnapshotResult
import org.atlas.prototype.observability.journal.ExecutionJournalDatabase
import org.atlas.prototype.observability.journal.ExecutionJournalRepository
import org.atlas.prototype.observability.journal.ExecutionJournalMigrations
import org.atlas.prototype.observability.journal.JournalAppendResult
import org.atlas.prototype.observability.journal.JournalRejection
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
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = OutboxWorkerTestApplication::class, sdk = [35])
class ExecutionOutboxDeliveryWorkerTest {
    private lateinit var app: OutboxWorkerTestApplication
    private var ownedDirectory: File? = null

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.openInMemoryDatabases()
    }

    @After
    fun tearDown() {
        app.closeDatabases()
        ownedDirectory?.deleteRecursively()
    }

    private fun runWorker(attempt: Int = 0): ListenableWorker.Result =
        TestListenableWorkerBuilder<ExecutionOutboxDeliveryWorker>(app)
            .setRunAttemptCount(attempt)
            .build()
            .startWork()
            .get(10, TimeUnit.SECONDS)

    private fun snapshot(
        executionId: UUID = UUID.randomUUID(),
        eventId: UUID = UUID.randomUUID(),
        occurredAt: Long = 10_000L
    ): SafeEventSnapshot {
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
        return (SafeEventSnapshot.capture(event) as SnapshotResult.Accepted).snapshot
    }

    private fun seed(
        snapshot: SafeEventSnapshot,
        sequence: Long = 1L,
        encoded: String = AtlasEventCodec.encode(snapshot)
    ) {
        app.experiment5Database.executionOutboxDao().insert(
            ExecutionOutboxEntity(
                eventId = snapshot.event.eventId.toString(),
                executionId = snapshot.event.executionId.toString(),
                sequence = sequence,
                occurredAtEpochMs = snapshot.event.occurredAtEpochMs,
                createdAtEpochMs = snapshot.event.occurredAtEpochMs,
                encodedEvent = encoded
            )
        )
    }

    private fun assertCancelledAfterInjectedCrash() {
        val failure = runCatching { runWorker() }.exceptionOrNull()
        assertNotNull("Injected cancellation must interrupt Worker execution", failure)
        assertTrue(
            "Expected CancellationException, got $failure",
            failure is CancellationException || failure?.cause is CancellationException
        )
    }

    @Test
    fun actualWorkerAppendsToJournalThenAcknowledgesOutboxRow() = runBlocking {
        val event = snapshot()
        seed(event)

        assertEquals(ListenableWorker.Result.success(), runWorker())

        val eventId = event.event.eventId.toString()
        assertNull(app.experiment5Database.executionOutboxDao().get(eventId))
        assertEquals(1, app.journalDatabase.executionJournalDao().countAll())
        assertNull("Receipt must be removed after the acknowledged Outbox row is gone",
            app.journalDatabase.executionJournalDao().findOutboxReceiptByEventId(eventId))
    }

    @Test
    fun existingIdenticalReceiptIsTreatedAsDuplicateAndAcknowledged() = runBlocking {
        val event = snapshot()
        assertEquals(JournalAppendResult.Appended(1L), app.appendToJournal(AtlasEventCodec.encode(event), 1L))
        seed(event)

        assertEquals(ListenableWorker.Result.success(), runWorker())

        assertNull(app.experiment5Database.executionOutboxDao().get(event.event.eventId.toString()))
        assertEquals(1, app.journalDatabase.executionJournalDao().countAll())
        }

    @Test
    fun permanentReceiptConflictBlocksStreamHeadAndHoldsLaterRows() = runBlocking {
        val first = snapshot()
        val conflicting = snapshot(
            executionId = first.event.executionId!!,
            eventId = first.event.eventId,
            occurredAt = first.event.occurredAtEpochMs + 1L
        )
        assertEquals(
            JournalAppendResult.Appended(1L),
            app.appendToJournal(AtlasEventCodec.encode(first), 1L)
        )
        seed(conflicting, sequence = 1L)
        seed(snapshot(executionId = first.event.executionId!!), sequence = 2L)

        assertEquals(ListenableWorker.Result.success(), runWorker())

        val dao = app.experiment5Database.executionOutboxDao()
        assertEquals(ExecutionOutboxDeliveryState.BLOCKED.name, dao.get(first.event.eventId.toString())?.deliveryState)
        assertEquals(ExecutionOutboxDeliveryState.PENDING.name,
            dao.getForExecution(first.event.executionId.toString()).single { it.sequence == 2L }.deliveryState)
        assertTrue(dao.getNextDeliverable(System.currentTimeMillis() + 60_000L, 10).isEmpty())
        }

    @Test
    fun transientJournalFailureSchedulesBoundedRetryAndKeepsOutboxRow() = runBlocking {
        val event = snapshot()
        seed(event)
        app.appendInterceptor = { _, _ -> JournalAppendResult.Failed }
        val before = System.currentTimeMillis()

        assertEquals(ListenableWorker.Result.retry(), runWorker(attempt = 2))

        val row = app.experiment5Database.executionOutboxDao().get(event.event.eventId.toString())!!
        assertEquals(1, row.attemptCount)
        assertEquals("JOURNAL_TEMPORARY_FAILURE", row.lastFailureCode)
        assertTrue(row.nextAttemptAtEpochMs - before in 119_000L..121_000L)
        }

    @Test
    fun cancellationAfterJournalCommitBeforeAckReplaysAsDuplicateWithoutLoss() = runBlocking {
        val event = snapshot()
        seed(event)
        var firstAttempt = true
        app.appendInterceptor = { encoded, sequence ->
            val result = app.appendToJournal(encoded, sequence)
            if (firstAttempt) {
                firstAttempt = false
                throw CancellationException("injected crash after Journal transaction commit")
            }
            result
        }

        assertCancelledAfterInjectedCrash()
        val eventId = event.event.eventId.toString()
        assertNotNull(app.experiment5Database.executionOutboxDao().get(eventId))
        assertNotNull(app.journalDatabase.executionJournalDao().findOutboxReceiptByEventId(eventId))

        app.appendInterceptor = null
        assertEquals(ListenableWorker.Result.success(), runWorker())

        assertNull(app.experiment5Database.executionOutboxDao().get(eventId))
        assertEquals(1, app.journalDatabase.executionJournalDao().countAll())
        }

    @Test
    fun cancellationAfterAckLeavesHarmlessReceiptAndNextRunCleansIt() = runBlocking {
        val event = snapshot()
        seed(event)
        var firstCleanup = true
        app.cleanupInterceptor = { ids ->
            if (firstCleanup) {
                firstCleanup = false
                throw CancellationException("injected crash after Outbox acknowledgement")
            }
            app.cleanupReceipts(ids)
        }

        assertCancelledAfterInjectedCrash()
        val eventId = event.event.eventId.toString()
        assertNull(app.experiment5Database.executionOutboxDao().get(eventId))
        assertNotNull(app.journalDatabase.executionJournalDao().findOutboxReceiptByEventId(eventId))

        app.cleanupInterceptor = null
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertNull(app.journalDatabase.executionJournalDao().findOutboxReceiptByEventId(eventId))
        assertEquals(1, app.journalDatabase.executionJournalDao().countAll())
        }

    @Test
    fun pendingOutboxSurvivesDatabaseReopenAndIsDeliveredByNewWorkerInstance() = runBlocking {
        ownedDirectory = Files.createTempDirectory(app.cacheDir.toPath(), "outbox-worker-reopen").toFile()
        val event = snapshot()
        app.openFileDatabases(ownedDirectory!!)
        seed(event)
        app.closeDatabases()

        // Robolectric/file-backed recreation simulation only; this is not an Android OS process kill.
        app.openFileDatabases(ownedDirectory!!)
        assertNotNull(app.experiment5Database.executionOutboxDao().get(event.event.eventId.toString()))

        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertNull(app.experiment5Database.executionOutboxDao().get(event.event.eventId.toString()))
        assertEquals(1, app.journalDatabase.executionJournalDao().countAll())
        }

    @Test
    fun concurrentWorkersDoNotLoseOrDuplicateJournalEvents() = runBlocking {
        val executionId = UUID.randomUUID()
        val first = snapshot(executionId = executionId)
        val second = snapshot(executionId = executionId)
        seed(first, sequence = 1L)
        seed(second, sequence = 2L)

        val firstWorker = TestListenableWorkerBuilder<ExecutionOutboxDeliveryWorker>(app).build()
        val secondWorker = TestListenableWorkerBuilder<ExecutionOutboxDeliveryWorker>(app).build()
        val firstResult = firstWorker.startWork()
        val secondResult = secondWorker.startWork()

        assertEquals(ListenableWorker.Result.success(), firstResult.get(10, TimeUnit.SECONDS))
        assertEquals(ListenableWorker.Result.success(), secondResult.get(10, TimeUnit.SECONDS))
        assertEquals(2, app.journalDatabase.executionJournalDao().countAll())
        assertEquals(0, app.experiment5Database.executionOutboxDao().countAll())
        assertNull("First receipt must be cleaned after its Outbox row is acknowledged",
            app.journalDatabase.executionJournalDao()
                .findOutboxReceiptByExecutionAndSequence(executionId.toString(), 1L))
        assertNull("Second receipt must be cleaned after its Outbox row is acknowledged",
            app.journalDatabase.executionJournalDao()
                .findOutboxReceiptByExecutionAndSequence(executionId.toString(), 2L))
    }
}

/** A side-effect-free Application used only by this disposable Worker test harness. */
class OutboxWorkerTestApplication : Application(), ExecutionOutboxDeliveryDependencies {
    private lateinit var executionDb: Experiment5ExecutionDatabase
    private lateinit var journalDb: ExecutionJournalDatabase
    private lateinit var journalRepository: ExecutionJournalRepository

    override val experiment5Database: Experiment5ExecutionDatabase
        get() = executionDb
    val journalDatabase: ExecutionJournalDatabase
        get() = journalDb

    var appendInterceptor: (suspend (String, Long) -> JournalAppendResult)? = null
    var cleanupInterceptor: (suspend (Set<String>) -> Int?)? = null

    fun openInMemoryDatabases() {
        executionDb = Room.inMemoryDatabaseBuilder(this, Experiment5ExecutionDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        journalDb = Room.inMemoryDatabaseBuilder(this, ExecutionJournalDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        journalRepository = ExecutionJournalRepository(journalDb)
    }

    fun openFileDatabases(directory: File) {
        executionDb = Room.databaseBuilder(
            this,
            Experiment5ExecutionDatabase::class.java,
            File(directory, "experiment5-disposable.db").absolutePath
        ).allowMainThreadQueries().build()
        journalDb = Room.databaseBuilder(
            this,
            ExecutionJournalDatabase::class.java,
            File(directory, "journal-disposable.db").absolutePath
        ).addMigrations(
            ExecutionJournalMigrations.MIGRATION_1_2,
            ExecutionJournalMigrations.MIGRATION_2_3,
            ExecutionJournalMigrations.MIGRATION_3_4
        ).allowMainThreadQueries().build()
        journalRepository = ExecutionJournalRepository(journalDb)
    }

    fun closeDatabases() {
        if (::executionDb.isInitialized && executionDb.isOpen) executionDb.close()
        if (::journalDb.isInitialized && journalDb.isOpen) journalDb.close()
    }

    override suspend fun appendOutboxEvent(
        encodedEvent: String,
        outboxSequence: Long
    ): JournalAppendResult = appendInterceptor?.invoke(encodedEvent, outboxSequence)
        ?: appendToJournal(encodedEvent, outboxSequence)

    suspend fun appendToJournal(encodedEvent: String, outboxSequence: Long): JournalAppendResult =
        when (val decoded = AtlasEventCodec.decode(encodedEvent)) {
            is DecodeResult.Accepted -> journalRepository.appendFromOutbox(decoded.snapshot, outboxSequence)
            DecodeResult.Invalid -> JournalAppendResult.Rejected(JournalRejection.INVALID_EVENT)
        }

    override suspend fun cleanupOrphanOutboxReceipts(existingOutboxEventIds: Set<String>): Int? =
        if (cleanupInterceptor != null) cleanupInterceptor!!.invoke(existingOutboxEventIds)
        else cleanupReceipts(existingOutboxEventIds)

    suspend fun cleanupReceipts(existingOutboxEventIds: Set<String>): Int? =
        journalRepository.cleanupOrphanOutboxReceipts(existingOutboxEventIds)
}
