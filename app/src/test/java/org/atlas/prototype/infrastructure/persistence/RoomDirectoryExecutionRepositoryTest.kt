package org.atlas.prototype.infrastructure.persistence

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import android.content.Context
import org.atlas.prototype.domain.files.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RoomDirectoryExecutionRepositoryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var database: AtlasExecutionDatabase
    private lateinit var repository: RoomDirectoryExecutionRepository

    private fun open(name: String = ":memory:") {
        database = Room.databaseBuilder(context, AtlasExecutionDatabase::class.java, name)
            .addMigrations(AtlasExecutionDatabase.MIGRATION_1_2)
            .allowMainThreadQueries()
            .build()
        repository = RoomDirectoryExecutionRepository(database)
    }

    private fun record(id: String, status: DirectoryExecutionStatus = DirectoryExecutionStatus.PREPARED) =
        DirectoryExecution(
            executionId = ExecutionId(id),
            status = status,
            request = DirectoryExecutionRequestSnapshot(
                "parent-ref",
                LocationKind.TERMUX_PATH,
                ContextProvenance.EXPLICIT_SELECTION,
                "child",
                ConflictPolicy.CREATE_ONLY
            )
        )

    @Before fun setUp() { open() }

    @After fun tearDown() { if (::database.isInitialized) database.close() }

    @Test fun insertReadAndRequestSnapshotRoundTrip() {
        val value = record("round-trip")
        assertTrue(repository.insertIfAbsent(value))
        assertEquals(value, repository.get(value.executionId))
        assertFalse(repository.insertIfAbsent(value))
    }

    @Test fun updateAdvancesRevisionAndRejectsStaleWriter() {
        val value = record("revision")
        assertTrue(repository.insertIfAbsent(value))
        val stale = repository.get(value.executionId)!!
        val changed = stale.copy(status = DirectoryExecutionStatus.DISPATCHED)
        assertTrue(repository.update(changed))
        assertEquals(1L, repository.get(value.executionId)?.revision)
        assertFalse(repository.update(stale.copy(status = DirectoryExecutionStatus.FAILED)))
        assertEquals(DirectoryExecutionStatus.DISPATCHED, repository.get(value.executionId)?.status)
    }

    @Test fun unfinishedReturnsOnlyRecoverableStates() {
        listOf(
            record("prepared"),
            record("dispatched", DirectoryExecutionStatus.DISPATCHED),
            record("unknown", DirectoryExecutionStatus.UNKNOWN),
            record("success", DirectoryExecutionStatus.SUCCEEDED),
            record("failed", DirectoryExecutionStatus.FAILED)
        ).forEach { assertTrue(repository.insertIfAbsent(it)) }
        assertEquals(
            setOf("prepared", "dispatched", "unknown"),
            repository.getUnfinished().map { it.executionId.value }.toSet()
        )
    }


    @Test fun journalStartsWithPreparedEventAndNeverStoresRequestText() {
        val value = record("journal-private")
        assertTrue(repository.insertIfAbsent(value))

        val events = database.directoryExecutionDao().getEvents(value.executionId.value)
        assertEquals(1, events.size)
        val event = events.single()
        assertEquals(1L, event.sequence)
        assertEquals("EXECUTION_PREPARED", event.eventType)
        assertEquals("COORDINATOR", event.source)
        assertEquals("PREPARED", event.outcome)

        val persistedJournal = event.toString()
        assertFalse(persistedJournal.contains("parent-ref"))
        assertFalse(persistedJournal.contains("child"))
    }

    @Test fun stateTransitionsAppendOrderedImmutableJournalEntries() {
        val value = record("journal-sequence")
        assertTrue(repository.insertIfAbsent(value))

        val prepared = database.directoryExecutionDao().getEvents(value.executionId.value).single()
        val current = repository.get(value.executionId)!!
        assertTrue(repository.update(current.copy(status = DirectoryExecutionStatus.DISPATCHED)))
        assertTrue(repository.update(repository.get(value.executionId)!!.copy(
            status = DirectoryExecutionStatus.UNKNOWN,
            error = ActionError(
                ActionErrorCategory.FILESYSTEM_FAILURE,
                ActionErrorSource.RUNTIME,
                "The outcome could not be confirmed.",
                "/private/path/secret"
            )
        )))

        val events = database.directoryExecutionDao().getEvents(value.executionId.value)
        assertEquals(listOf(1L, 2L, 3L), events.map { it.sequence })
        assertEquals(
            listOf("EXECUTION_PREPARED", "DISPATCH_ACCEPTED", "OUTCOME_UNCERTAIN"),
            events.map { it.eventType }
        )
        assertEquals(prepared, events.first())
        assertEquals("FILESYSTEM_FAILURE", events.last().errorCategory)
        assertFalse(events.toString().contains("/private/path/secret"))
    }

    @Test fun duplicateAndStaleUpdatesDoNotAppendJournalEvents() {
        val value = record("journal-idempotency")
        assertTrue(repository.insertIfAbsent(value))
        val stale = repository.get(value.executionId)!!
        assertTrue(repository.update(stale.copy(status = DirectoryExecutionStatus.DISPATCHED)))
        assertFalse(repository.update(stale.copy(status = DirectoryExecutionStatus.FAILED)))

        val events = database.directoryExecutionDao().getEvents(value.executionId.value)
        assertEquals(2, events.size)
        assertEquals(listOf(1L, 2L), events.map { it.sequence })
    }


    @Test fun phaseEventsPersistOnlyTypedCategoricalValues() {
        val value = record("phase-journal")
        assertTrue(repository.insertIfAbsent(value))

        repository.recordPhaseEvent(value.executionId, ExecutionJournalPhase.PARENT_CANONICAL, ExecutionJournalOutcome.DISPATCH_ATTEMPTED)
        repository.recordPhaseEvent(value.executionId, ExecutionJournalPhase.CREATE, ExecutionJournalOutcome.CALLBACK_RECEIVED)
        repository.recordPhaseEvent(value.executionId, ExecutionJournalPhase.CREATE, ExecutionJournalOutcome.RESULT_ACCEPTED)

        val events = database.directoryExecutionDao().getEvents(value.executionId.value)
        assertEquals(4, events.size)
        assertEquals(listOf(1L, 2L, 3L, 4L), events.map { it.sequence })
        assertEquals(listOf(
            "EXECUTION_PREPARED", "TERMUX_PHASE", "TERMUX_PHASE", "TERMUX_PHASE"
        ), events.map { it.eventType })
        assertEquals("PARENT_CANONICAL", events[1].phase)
        assertEquals("DISPATCH_ATTEMPTED", events[1].outcome)
        assertFalse(events.toString().contains("private/path"))
        assertFalse(events.toString().contains("raw stdout secret"))
        val journal = repository.getJournal(value.executionId)
        assertEquals(4, journal.size)
        assertEquals(ExecutionJournalEventType.EXECUTION_PREPARED, journal.first().type)
        assertEquals(ExecutionJournalPhase.PARENT_CANONICAL, journal[1].phase)
        assertEquals(ExecutionJournalOutcome.RESULT_ACCEPTED, journal.last().outcome)
    }


    @Test fun migrationFromVersionOnePreservesExecutionsAndCreatesEmptyJournal() {
        val name = "execution-v1-migration-test.db"
        context.deleteDatabase(name)
        database.close()

        val file = context.getDatabasePath(name)
        file.parentFile?.mkdirs()
        val legacy = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null)
        legacy.execSQL("""
            CREATE TABLE IF NOT EXISTS directory_executions (
                executionId TEXT NOT NULL,
                status TEXT NOT NULL,
                createdLocationReference TEXT,
                createdLocationKind TEXT,
                errorCategory TEXT,
                errorSource TEXT,
                errorUserMessage TEXT,
                errorTechnicalDetails TEXT,
                parentReferenceId TEXT,
                parentKind TEXT,
                parentProvenance TEXT,
                directoryName TEXT,
                conflictPolicy TEXT,
                revision INTEGER NOT NULL,
                PRIMARY KEY(executionId)
            )
        """.trimIndent())
        legacy.execSQL("""
            INSERT INTO directory_executions (
                executionId, status, parentReferenceId, parentKind,
                parentProvenance, directoryName, conflictPolicy, revision
            ) VALUES (
                'legacy-execution', 'UNKNOWN', 'parent-ref', 'TERMUX_PATH',
                'EXPLICIT_SELECTION', 'legacy-child', 'CREATE_ONLY', 7
            )
        """.trimIndent())
        legacy.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
        legacy.execSQL(
            "INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES (42, '73b9b7d5b672e4b2665a7fb72e3b23b9')"
        )
        legacy.version = 1
        legacy.close()

        open(name)
        val migrated = repository.get(ExecutionId("legacy-execution"))
        assertNotNull(migrated)
        assertEquals(DirectoryExecutionStatus.UNKNOWN, migrated?.status)
        assertEquals(7L, migrated?.revision)
        assertEquals("legacy-child", migrated?.request?.directoryName)
        assertTrue(database.directoryExecutionDao().getEvents("legacy-execution").isEmpty())

        val schemaVersion = database.openHelper.readableDatabase.version
        assertEquals(2, schemaVersion)
        database.close()
        context.deleteDatabase(name)
    }


    @Test fun retentionDeletesOnlyExpiredTerminalExecutionsAndTheirJournal() {
        val expiredSuccess = record("expired-success", DirectoryExecutionStatus.SUCCEEDED)
        val expiredFailure = record("expired-failure", DirectoryExecutionStatus.FAILED)
        val activePrepared = record("active-prepared", DirectoryExecutionStatus.PREPARED)
        val activeUnknown = record("active-unknown", DirectoryExecutionStatus.UNKNOWN)
        val recentFailure = record("recent-failure", DirectoryExecutionStatus.FAILED)
        listOf(expiredSuccess, expiredFailure, activePrepared, activeUnknown, recentFailure)
            .forEach { assertTrue(repository.insertIfAbsent(it)) }

        val cutoff = System.currentTimeMillis() - 86_400_000L
        database.openHelper.writableDatabase.execSQL(
            "UPDATE execution_events SET occurredAtEpochMillis = ? WHERE executionId IN (?, ?)",
            arrayOf(cutoff - 1L, "expired-success", "expired-failure")
        )

        val result = ExecutionRetentionManager(database).pruneBefore(cutoff)
        assertEquals(2, result.executionsDeleted)
        assertEquals(2, result.orphanedEventsDeleted)

        assertNull(repository.get(expiredSuccess.executionId))
        assertNull(repository.get(expiredFailure.executionId))
        assertNotNull(repository.get(activePrepared.executionId))
        assertNotNull(repository.get(activeUnknown.executionId))
        assertNotNull(repository.get(recentFailure.executionId))
        assertTrue(database.directoryExecutionDao().getEvents("expired-success").isEmpty())
        assertTrue(database.directoryExecutionDao().getEvents("expired-failure").isEmpty())
        assertEquals(1, repository.getJournal(activePrepared.executionId).size)
        assertEquals(1, repository.getJournal(activeUnknown.executionId).size)
    }

    @Test fun retentionRejectsFutureCutoffWithoutChangingData() {
        val value = record("future-cutoff", DirectoryExecutionStatus.SUCCEEDED)
        assertTrue(repository.insertIfAbsent(value))
        try {
            ExecutionRetentionManager(database).pruneBefore(System.currentTimeMillis() + 60_000L)
            fail("Future cutoff must be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected: no cleanup is performed for an invalid cutoff.
        }
        assertNotNull(repository.get(value.executionId))
        assertEquals(1, repository.getJournal(value.executionId).size)
    }

    @Test fun recordsSurviveDatabaseCloseAndReopen() {
        val name = "execution-restart-test.db"
        context.deleteDatabase(name)
        database.close()
        open(name)
        val value = record("survives-restart", DirectoryExecutionStatus.UNKNOWN)
        assertTrue(repository.insertIfAbsent(value))
        database.close()

        open(name)
        assertEquals(value, repository.get(value.executionId))
        database.close()
        context.deleteDatabase(name)
    }
}
