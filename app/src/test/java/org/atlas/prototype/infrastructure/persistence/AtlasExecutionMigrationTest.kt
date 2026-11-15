package org.atlas.prototype.infrastructure.persistence

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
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

    /**
     * Creates the exact exported v1 table shape in a disposable SQLite file.
     * This avoids a second Room processor/database definition in the test source set.
     */
    private fun createLegacyV1Database(existing: DirectoryExecutionEntity) {
        val file = context.getDatabasePath(databaseName)
        file.parentFile?.mkdirs()
        val legacy = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            legacy.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `directory_executions` (
                    `executionId` TEXT NOT NULL,
                    `status` TEXT NOT NULL,
                    `createdLocationReference` TEXT,
                    `createdLocationKind` TEXT,
                    `errorCategory` TEXT,
                    `errorSource` TEXT,
                    `errorUserMessage` TEXT,
                    `errorTechnicalDetails` TEXT,
                    `parentReferenceId` TEXT,
                    `parentKind` TEXT,
                    `parentProvenance` TEXT,
                    `directoryName` TEXT,
                    `conflictPolicy` TEXT,
                    `revision` INTEGER NOT NULL,
                    PRIMARY KEY(`executionId`)
                )
                """.trimIndent()
            )
            legacy.execSQL(
                "CREATE TABLE IF NOT EXISTS room_master_table " +
                    "(id INTEGER PRIMARY KEY, identity_hash TEXT)"
            )
            legacy.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id, identity_hash) " +
                    "VALUES (42, '73b9b7d5b672e4b2665a7fb72e3b23b9')"
            )
            legacy.version = 1

            val values = ContentValues().apply {
                put("executionId", existing.executionId)
                put("status", existing.status)
                put("createdLocationReference", existing.createdLocationReference)
                put("createdLocationKind", existing.createdLocationKind)
                put("errorCategory", existing.errorCategory)
                put("errorSource", existing.errorSource)
                put("errorUserMessage", existing.errorUserMessage)
                put("errorTechnicalDetails", existing.errorTechnicalDetails)
                put("parentReferenceId", existing.parentReferenceId)
                put("parentKind", existing.parentKind)
                put("parentProvenance", existing.parentProvenance)
                put("directoryName", existing.directoryName)
                put("conflictPolicy", existing.conflictPolicy)
                put("revision", existing.revision)
            }
            assertTrue(legacy.insertOrThrow("directory_executions", null, values) > 0L)
        } finally {
            legacy.close()
        }
    }

    @Test
    fun migrationPreservesG2RowsAndCreatesExperiment5ProjectionAndOutbox() {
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
        createLegacyV1Database(existingG2)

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
