package org.atlas.prototype.infrastructure.persistence

import android.app.Application
import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Test-only Room v1 fixture used to create a genuine pre-migration database. */
@Database(
    entities = [DirectoryExecutionEntity::class],
    version = 1,
    exportSchema = false
)
abstract class AtlasExecutionDatabaseV1Fixture : RoomDatabase() {
    abstract fun directoryExecutionDao(): DirectoryExecutionDao
}

class PersistenceTestApplication : Application()

@RunWith(RobolectricTestRunner::class)
@Config(application = PersistenceTestApplication::class, sdk = [35])
class AtlasExecutionMigrationTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private val databaseName = "atlas-execution-v1-v2-disposable-fixture.db"

    @Before
    fun cleanBefore() {
        context.deleteDatabase(databaseName)
    }

    @After
    fun cleanAfter() {
        context.deleteDatabase(databaseName)
    }

    @Test
    fun migrationPreservesG2RowsAndCreatesExperiment5ProjectionAndOutbox() {
        val legacy = Room.databaseBuilder(
            context,
            AtlasExecutionDatabaseV1Fixture::class.java,
            databaseName
        ).allowMainThreadQueries().build()

        val existingG2 = DirectoryExecutionEntity(
            executionId = "existing-g2-execution",
            status = "PREPARED",
            createdLocationReference = null,
            createdLocationKind = null,
            errorCategory = null,
            errorSource = null,
            errorUserMessage = null,
            errorTechnicalDetails = null,
            parentReferenceId = "fixture-parent",
            parentKind = "TERMUX_PATH",
            parentProvenance = "EXPLICIT_SELECTION",
            directoryName = "fixture-child",
            conflictPolicy = "CREATE_ONLY",
            revision = 7L
        )
        assertTrue(legacy.directoryExecutionDao().insertIfAbsent(existingG2) >= 0L)
        legacy.close()

        val migrated = Room.databaseBuilder(
            context,
            AtlasExecutionDatabase::class.java,
            databaseName
        )
            .addMigrations(AtlasExecutionMigrations.MIGRATION_1_2)
            .allowMainThreadQueries()
            .build()

        try {
            assertEquals(
                "The v1 G2 row must survive the schema migration unchanged",
                existingG2,
                migrated.directoryExecutionDao().get(existingG2.executionId)
            )

            val tableNames = migrated.openHelper.readableDatabase.query(
                "SELECT name FROM sqlite_master WHERE type = 'table'"
            ).use { cursor ->
                buildSet {
                    val nameIndex = cursor.getColumnIndexOrThrow("name")
                    while (cursor.moveToNext()) add(cursor.getString(nameIndex))
                }
            }
            assertTrue(tableNames.contains("directory_executions"))
            assertTrue(tableNames.contains("experiment5_executions"))
            assertTrue(tableNames.contains("execution_outbox"))

            val indexNames = migrated.openHelper.readableDatabase.query(
                "SELECT name FROM sqlite_master WHERE type = 'index'"
            ).use { cursor ->
                buildSet {
                    val nameIndex = cursor.getColumnIndexOrThrow("name")
                    while (cursor.moveToNext()) add(cursor.getString(nameIndex))
                }
            }
            assertTrue(indexNames.contains("index_experiment5_executions_state_updatedAtEpochMs"))
            assertTrue(indexNames.contains("index_execution_outbox_executionId_sequence"))
            assertTrue(indexNames.contains("index_execution_outbox_deliveryState_nextAttemptAtEpochMs"))
            assertTrue(indexNames.contains("index_execution_outbox_executionId_deliveryState_sequence"))

            val projection = Experiment5ExecutionEntity(
                executionId = "experiment5-fixture",
                state = Experiment5ExecutionState.DISPATCH_INTENT.name,
                dispatchState = Experiment5DispatchState.DISPATCHING.name,
                createdAtEpochMs = 100L,
                updatedAtEpochMs = 110L,
                revision = 1L
            )
            migrated.experiment5ExecutionDao().insert(projection)
            assertEquals(projection, migrated.experiment5ExecutionDao().get(projection.executionId))

            val outbox = ExecutionOutboxEntity(
                eventId = "event-fixture-1",
                executionId = projection.executionId,
                sequence = 1L,
                occurredAtEpochMs = 110L,
                createdAtEpochMs = 110L,
                encodedEvent = "format=ATLAS_EVENT_V1\\neventId=event-fixture-1"
            )
            migrated.executionOutboxDao().insert(outbox)
            assertEquals(outbox, migrated.executionOutboxDao().get(outbox.eventId))
        } finally {
            migrated.close()
        }
    }

    @Test
    fun blockedHeadPreventsLaterEventsInSameExecutionFromBeingDelivered() {
        val database = Room.inMemoryDatabaseBuilder(
            context,
            AtlasExecutionDatabase::class.java
        ).allowMainThreadQueries().build()

        try {
            val dao = database.executionOutboxDao()
            dao.insert(
                ExecutionOutboxEntity(
                    eventId = "stream-a-event-1",
                    executionId = "stream-a",
                    sequence = 1L,
                    occurredAtEpochMs = 1L,
                    createdAtEpochMs = 1L,
                    encodedEvent = "first",
                    deliveryState = ExecutionOutboxDeliveryState.BLOCKED.name,
                    lastFailureCode = "INVALID_EVENT",
                    blockedAtEpochMs = 2L
                )
            )
            dao.insert(
                ExecutionOutboxEntity(
                    eventId = "stream-a-event-2",
                    executionId = "stream-a",
                    sequence = 2L,
                    occurredAtEpochMs = 2L,
                    createdAtEpochMs = 2L,
                    encodedEvent = "second"
                )
            )
            dao.insert(
                ExecutionOutboxEntity(
                    eventId = "stream-b-event-1",
                    executionId = "stream-b",
                    sequence = 1L,
                    occurredAtEpochMs = 3L,
                    createdAtEpochMs = 3L,
                    encodedEvent = "third"
                )
            )

            val ready = dao.getNextDeliverable(nowEpochMs = 10L, limit = 10)
            assertEquals(listOf("stream-b-event-1"), ready.map { it.eventId })
            assertEquals(3, dao.countAll())
            assertEquals(
                "first".length.toLong() + "second".length + "third".length,
                dao.totalEncodedBytes()
            )
            assertFalse(ready.any { it.executionId == "stream-a" })
        } finally {
            database.close()
        }
    }
}
