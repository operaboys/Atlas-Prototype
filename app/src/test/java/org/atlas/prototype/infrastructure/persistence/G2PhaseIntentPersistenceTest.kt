package org.atlas.prototype.infrastructure.persistence

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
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
class G2PhaseIntentPersistenceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var database: AtlasG2ExecutionDatabase
    private lateinit var repository: RoomG2DirectoryExecutionRepository

    private fun open(name: String = ":memory:") {
        database = Room.databaseBuilder(
            context,
            AtlasG2ExecutionDatabase::class.java,
            name
        ).addMigrations(AtlasG2ExecutionDatabase.MIGRATION_1_2)
            .allowMainThreadQueries()
            .build()
        repository = RoomG2DirectoryExecutionRepository(database)
    }

    private fun execution(
        id: String,
        status: DirectoryExecutionStatus = DirectoryExecutionStatus.PREPARED
    ) = DirectoryExecution(
        executionId = ExecutionId(id),
        status = status,
        request = DirectoryExecutionRequestSnapshot(
            parentReferenceId = "fixture-parent",
            parentKind = LocationKind.TERMUX_PATH,
            parentProvenance = ContextProvenance.EXPLICIT_SELECTION,
            directoryName = "child",
            conflictPolicy = ConflictPolicy.CREATE_ONLY
        )
    )

    private fun intent(
        phase: String,
        resultDirectoryId: String = "result-$phase",
        action: String = "org.atlas.prototype.G2_RESULT"
    ) = G2PhaseDispatchIntent(
        executionId = "phase-execution",
        phase = phase,
        resultDirectoryId = resultDirectoryId,
        expectedAction = action,
        intentRecordedAtEpochMillis = 1_000L
    )

    private fun callback(
        phase: String,
        resultDirectoryId: String = "result-$phase",
        action: String = "org.atlas.prototype.G2_RESULT"
    ) = G2PhaseCallback(
        executionId = "phase-execution",
        phase = phase,
        resultDirectoryId = resultDirectoryId,
        action = action
    )

    @Before
    fun setUp() = open()

    @After
    fun tearDown() {
        if (::database.isInitialized) database.close()
        context.deleteDatabase("atlas-g2-phase-reopen-test.db")
        context.deleteDatabase("atlas-g2-migration-test.db")
    }

    @Test
    fun intentRequiresKnownExecutionAndValidIdentity() {
        assertEquals(
            G2PhaseIntentRegistration.EXECUTION_NOT_FOUND,
            repository.recordPhaseDispatchIntent(intent("CREATE"))
        )
        assertTrue(repository.insertIfAbsent(execution("phase-execution")))
        assertEquals(
            G2PhaseIntentRegistration.INVALID_INPUT,
            repository.recordPhaseDispatchIntent(intent(" "))
        )
        assertNull(repository.getExpectedPhase("phase-execution"))
    }

    @Test
    fun registrationIsDurableIdempotentAndDoesNotAuthorizeDuplicateDispatch() {
        assertTrue(repository.insertIfAbsent(execution("phase-execution")))
        val first = intent("CREATE")
        assertEquals(
            G2PhaseIntentRegistration.REGISTERED,
            repository.recordPhaseDispatchIntent(first)
        )
        assertEquals(
            G2PhaseIntentRegistration.ALREADY_REGISTERED,
            repository.recordPhaseDispatchIntent(first.copy(intentRecordedAtEpochMillis = 2_000L))
        )
        assertEquals(
            G2PhaseIntentRegistration.CONFLICT,
            repository.recordPhaseDispatchIntent(first.copy(resultDirectoryId = "other-result"))
        )
        assertEquals(first, repository.getExpectedPhase("phase-execution"))
        assertEquals(listOf(first), repository.getPhaseIntents("phase-execution"))
    }

    @Test
    fun nextPhaseRequiresAcceptedCallbackAndResolvedPhaseResult() {
        assertTrue(repository.insertIfAbsent(execution("phase-execution")))
        assertEquals(G2PhaseIntentRegistration.REGISTERED, repository.recordPhaseDispatchIntent(intent("PREFLIGHT")))
        assertEquals(
            G2PhaseIntentRegistration.PREVIOUS_PHASE_PENDING,
            repository.recordPhaseDispatchIntent(intent("CREATE"))
        )

        assertEquals(
            G2PhaseCallbackAcceptance.ACCEPTED,
            repository.acceptPhaseCallback(callback("PREFLIGHT"), 1_500L)
        )
        assertEquals(
            G2PhaseIntentRegistration.PREVIOUS_PHASE_PENDING,
            repository.recordPhaseDispatchIntent(intent("CREATE"))
        )
        assertEquals(
            G2PhaseResolution.RESOLVED,
            repository.markPhaseResolved("phase-execution", "PREFLIGHT", "result-PREFLIGHT", 1_600L)
        )
        assertEquals(
            G2PhaseIntentRegistration.REGISTERED,
            repository.recordPhaseDispatchIntent(intent("CREATE"))
        )
        assertEquals("CREATE", repository.getExpectedPhase("phase-execution")?.phase)
        assertEquals(
            listOf("PREFLIGHT", "CREATE"),
            repository.getPhaseIntents("phase-execution").map { it.phase }
        )
    }

    @Test
    fun callbackRequiresFullTupleAndExpectedActionWithoutConsumingIntent() {
        assertTrue(repository.insertIfAbsent(execution("phase-execution")))
        assertEquals(G2PhaseIntentRegistration.REGISTERED, repository.recordPhaseDispatchIntent(intent("CREATE")))

        assertEquals(
            G2PhaseCallbackAcceptance.TUPLE_MISMATCH,
            repository.acceptPhaseCallback(callback("VERIFY"), 1_500L)
        )
        assertEquals(
            G2PhaseCallbackAcceptance.TUPLE_MISMATCH,
            repository.acceptPhaseCallback(callback("CREATE", resultDirectoryId = "stale-result"), 1_500L)
        )
        assertEquals(
            G2PhaseCallbackAcceptance.ACTION_MISMATCH,
            repository.acceptPhaseCallback(callback("CREATE", action = "wrong.action"), 1_500L)
        )
        assertEquals("CREATE", repository.getExpectedPhase("phase-execution")?.phase)
        assertEquals(
            G2PhaseCallbackAcceptance.ACCEPTED,
            repository.acceptPhaseCallback(callback("CREATE"), 1_600L)
        )
    }

    @Test
    fun duplicateAndOutOfOrderCallbacksAreRejectedIdempotently() {
        assertTrue(repository.insertIfAbsent(execution("phase-execution")))
        repository.recordPhaseDispatchIntent(intent("PREFLIGHT"))
        assertEquals(
            G2PhaseCallbackAcceptance.ACCEPTED,
            repository.acceptPhaseCallback(callback("PREFLIGHT"), 1_500L)
        )
        assertEquals(
            G2PhaseCallbackAcceptance.DUPLICATE,
            repository.acceptPhaseCallback(callback("PREFLIGHT"), 1_600L)
        )

        repository.markPhaseResolved("phase-execution", "PREFLIGHT", "result-PREFLIGHT", 1_650L)
        repository.recordPhaseDispatchIntent(intent("CREATE"))
        assertEquals(
            G2PhaseCallbackAcceptance.TUPLE_MISMATCH,
            repository.acceptPhaseCallback(callback("PREFLIGHT"), 1_700L)
        )
        assertEquals("CREATE", repository.getExpectedPhase("phase-execution")?.phase)
    }

    @Test
    fun resultDirectoryCannotBeReusedAcrossPhases() {
        assertTrue(repository.insertIfAbsent(execution("phase-execution")))
        repository.recordPhaseDispatchIntent(intent("PREFLIGHT", resultDirectoryId = "shared-result"))
        repository.acceptPhaseCallback(callback("PREFLIGHT", resultDirectoryId = "shared-result"), 1_500L)
        repository.markPhaseResolved("phase-execution", "PREFLIGHT", "shared-result", 1_600L)
        assertEquals(
            G2PhaseIntentRegistration.CONFLICT,
            repository.recordPhaseDispatchIntent(intent("CREATE", resultDirectoryId = "shared-result"))
        )
    }

    @Test
    fun terminalExecutionCannotReceiveNewPhaseIntentOrCallback() {
        assertTrue(repository.insertIfAbsent(execution("phase-execution", DirectoryExecutionStatus.SUCCEEDED)))
        assertEquals(
            G2PhaseIntentRegistration.EXECUTION_TERMINAL,
            repository.recordPhaseDispatchIntent(intent("CREATE"))
        )
        assertEquals(
            G2PhaseCallbackAcceptance.EXECUTION_TERMINAL,
            repository.acceptPhaseCallback(callback("CREATE"), 1_500L)
        )
    }


    @Test
    fun recoveryResolutionDoesNotPretendCallbackWasReceivedAndBlocksLateCallback() {
        assertTrue(repository.insertIfAbsent(execution("phase-execution")))
        val phaseIntent = intent("CREATE")
        assertEquals(
            G2PhaseIntentRegistration.REGISTERED,
            repository.recordPhaseDispatchIntent(phaseIntent)
        )
        assertEquals(
            G2PhaseResolution.RESOLVED,
            repository.markPhaseResolvedFromRecovery(
                phaseIntent.executionId,
                phaseIntent.phase,
                phaseIntent.resultDirectoryId,
                1_700L
            )
        )
        assertEquals(
            G2PhaseCallbackAcceptance.DUPLICATE,
            repository.acceptPhaseCallback(callback("CREATE"), 1_800L)
        )
        assertEquals(
            G2PhaseIntentRegistration.REGISTERED,
            repository.recordPhaseDispatchIntent(intent("VERIFY"))
        )
    }

    @Test
    fun phaseIntentAndCallbackConsumptionSurviveDatabaseReopen() {
        database.close()
        open("atlas-g2-phase-reopen-test.db")
        assertTrue(repository.insertIfAbsent(execution("phase-execution")))
        repository.recordPhaseDispatchIntent(intent("CREATE"))
        database.close()

        open("atlas-g2-phase-reopen-test.db")
        assertEquals(intent("CREATE"), repository.getExpectedPhase("phase-execution"))
        assertEquals(
            G2PhaseCallbackAcceptance.ACCEPTED,
            repository.acceptPhaseCallback(callback("CREATE"), 1_500L)
        )
        database.close()

        open("atlas-g2-phase-reopen-test.db")
        assertEquals(
            G2PhaseCallbackAcceptance.DUPLICATE,
            repository.acceptPhaseCallback(callback("CREATE"), 1_600L)
        )
    }

    @Test
    fun versionOneDatabaseMigratesWithoutLosingExecutionRows() {
        database.close()
        val file = context.getDatabasePath("atlas-g2-migration-test.db")
        file.parentFile?.mkdirs()
        file.delete()

        val legacy = SQLiteDatabase.openOrCreateDatabase(file.absolutePath, null)
        legacy.execSQL(
            """
            CREATE TABLE directory_executions (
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
            """.trimIndent()
        )
        legacy.execSQL(
            """
            CREATE TABLE room_master_table (
                id INTEGER PRIMARY KEY,
                identity_hash TEXT
            )
            """.trimIndent()
        )
        legacy.execSQL(
            "INSERT INTO room_master_table (id, identity_hash) VALUES (42, '73b9b7d5b672e4b2665a7fb72e3b23b9')"
        )
        legacy.execSQL(
            """
            INSERT INTO directory_executions (
                executionId, status, createdLocationReference, createdLocationKind,
                errorCategory, errorSource, errorUserMessage, errorTechnicalDetails,
                parentReferenceId, parentKind, parentProvenance, directoryName,
                conflictPolicy, revision
            ) VALUES (
                'legacy-g2-execution', 'PREPARED', NULL, NULL, NULL, NULL, NULL, NULL,
                'fixture-parent', 'TERMUX_PATH', 'EXPLICIT_SELECTION', 'child',
                'CREATE_ONLY', 0
            )
            """.trimIndent()
        )
        legacy.execSQL("PRAGMA user_version = 1")
        legacy.close()

        open("atlas-g2-migration-test.db")
        val migrated = repository.get(ExecutionId("legacy-g2-execution"))
        assertNotNull(migrated)
        assertEquals(DirectoryExecutionStatus.PREPARED, migrated?.status)
        assertEquals("fixture-parent", migrated?.request?.parentReferenceId)
        assertTrue(repository.getPhaseIntents("legacy-g2-execution").isEmpty())
        assertEquals(2, database.openHelper.writableDatabase.version)
    }
}
