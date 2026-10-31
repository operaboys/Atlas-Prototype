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
