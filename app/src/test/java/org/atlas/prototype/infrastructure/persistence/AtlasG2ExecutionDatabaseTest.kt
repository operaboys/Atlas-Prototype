package org.atlas.prototype.infrastructure.persistence

import android.content.Context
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
class AtlasG2ExecutionDatabaseTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var g2Database: AtlasG2ExecutionDatabase
    private lateinit var g2Repository: RoomG2DirectoryExecutionRepository

    private fun openG2(name: String = ":memory:") {
        g2Database = Room.databaseBuilder(
            context,
            AtlasG2ExecutionDatabase::class.java,
            name
        ).allowMainThreadQueries().build()
        g2Repository = RoomG2DirectoryExecutionRepository(g2Database)
    }

    private fun record(
        id: String,
        status: DirectoryExecutionStatus = DirectoryExecutionStatus.PREPARED
    ) = DirectoryExecution(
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

    @Before
    fun setUp() {
        openG2()
    }

    @After
    fun tearDown() {
        if (::g2Database.isInitialized) g2Database.close()
    }

    @Test
    fun insertReadAndRequestSnapshotRoundTrip() {
        val value = record("g2-round-trip")
        assertTrue(g2Repository.insertIfAbsent(value))
        assertEquals(value, g2Repository.get(value.executionId))
        assertFalse(g2Repository.insertIfAbsent(value))
    }

    @Test
    fun updateAdvancesRevisionAndRejectsStaleWriter() {
        val value = record("g2-revision")
        assertTrue(g2Repository.insertIfAbsent(value))
        val stale = g2Repository.get(value.executionId)!!
        assertTrue(g2Repository.update(stale.copy(status = DirectoryExecutionStatus.DISPATCHED)))
        assertEquals(1L, g2Repository.get(value.executionId)?.revision)
        assertFalse(g2Repository.update(stale.copy(status = DirectoryExecutionStatus.FAILED)))
        assertEquals(
            DirectoryExecutionStatus.DISPATCHED,
            g2Repository.get(value.executionId)?.status
        )
    }

    @Test
    fun unfinishedReturnsOnlyRecoverableStates() {
        listOf(
            record("g2-prepared"),
            record("g2-dispatched", DirectoryExecutionStatus.DISPATCHED),
            record("g2-unknown", DirectoryExecutionStatus.UNKNOWN),
            record("g2-success", DirectoryExecutionStatus.SUCCEEDED),
            record("g2-failed", DirectoryExecutionStatus.FAILED)
        ).forEach { assertTrue(g2Repository.insertIfAbsent(it)) }

        assertEquals(
            setOf("g2-prepared", "g2-dispatched", "g2-unknown"),
            g2Repository.getUnfinished().map { it.executionId.value }.toSet()
        )
    }

    @Test
    fun g2AndActiveExecutionDatabasesRemainPhysicallyIndependent() {
        val g2Name = AtlasG2ExecutionDatabase.DATABASE_NAME
        val activeTestName = "atlas-executions-isolation-test.db"
        context.deleteDatabase(g2Name)
        context.deleteDatabase(activeTestName)

        g2Database.close()
        val isolatedG2 = Room.databaseBuilder(
            context,
            AtlasG2ExecutionDatabase::class.java,
            g2Name
        ).allowMainThreadQueries().build()
        val isolatedG2Repository = RoomG2DirectoryExecutionRepository(isolatedG2)

        val activeDatabase = Room.databaseBuilder(
            context,
            AtlasExecutionDatabase::class.java,
            activeTestName
        ).allowMainThreadQueries().build()
        val activeRepository = RoomDirectoryExecutionRepository(activeDatabase)

        try {
            val g2Record = record("only-in-g2")
            val activeRecord = record("only-in-active-test-db")
            assertTrue(isolatedG2Repository.insertIfAbsent(g2Record))
            assertTrue(activeRepository.insertIfAbsent(activeRecord))

            assertEquals(g2Record, isolatedG2Repository.get(g2Record.executionId))
            assertNull(isolatedG2Repository.get(activeRecord.executionId))
            assertEquals(activeRecord, activeRepository.get(activeRecord.executionId))
            assertNull(activeRepository.get(g2Record.executionId))
        } finally {
            activeDatabase.close()
            isolatedG2.close()
            context.deleteDatabase(g2Name)
            context.deleteDatabase(activeTestName)
        }
    }

    @Test
    fun recordsSurviveG2DatabaseCloseAndReopen() {
        val name = "atlas-g2-reopen-test.db"
        context.deleteDatabase(name)
        g2Database.close()

        openG2(name)
        val value = record("g2-survives-restart", DirectoryExecutionStatus.UNKNOWN)
        assertTrue(g2Repository.insertIfAbsent(value))
        g2Database.close()

        openG2(name)
        assertEquals(value, g2Repository.get(value.executionId))
        g2Database.close()
        context.deleteDatabase(name)
    }
}
