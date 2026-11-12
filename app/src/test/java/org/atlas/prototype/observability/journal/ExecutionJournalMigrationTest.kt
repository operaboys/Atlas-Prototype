package org.atlas.prototype.observability.journal

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.atlas.prototype.observability.codec.AtlasEventCodec
import org.atlas.prototype.observability.codec.SafeEventSnapshot
import org.atlas.prototype.observability.codec.SnapshotResult
import org.atlas.prototype.observability.model.*
import org.atlas.prototype.observability.taxonomy.DiagnosticCode
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExecutionJournalMigrationTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun execution(id: UUID = UUID.randomUUID()): SafeEventSnapshot {
        val event = AtlasEvent(
            eventId = UUID.randomUUID(),
            occurredAtEpochMs = 1_700_000_000_000L,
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

    private fun createV1(
        file: File,
        rows: List<Pair<SafeEventSnapshot, Long>>,
        failMigration: Boolean = false
    ) {
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        db.execSQL("""
            CREATE TABLE observability_execution_events (
                eventId TEXT NOT NULL,
                executionId TEXT NOT NULL,
                sequence INTEGER NOT NULL,
                occurredAtEpochMs INTEGER NOT NULL,
                encodedEvent TEXT NOT NULL,
                PRIMARY KEY(eventId)
            )
        """.trimIndent())
        db.execSQL(
            "CREATE UNIQUE INDEX index_observability_execution_events_executionId_sequence " +
                "ON observability_execution_events (executionId, sequence)"
        )
        db.execSQL(
            "CREATE INDEX index_observability_execution_events_executionId_occurredAtEpochMs " +
                "ON observability_execution_events (executionId, occurredAtEpochMs)"
        )
        db.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
        db.execSQL(
            "INSERT OR REPLACE INTO room_master_table (id, identity_hash) " +
                "VALUES (42, '895f0daa700e841b094052e9d18e7918')"
        )
        rows.forEach { (snapshot, sequence) ->
            val event = snapshot.event
            val values = ContentValues().apply {
                put("eventId", event.eventId.toString())
                put("executionId", event.executionId!!.toString())
                put("sequence", sequence)
                put("occurredAtEpochMs", event.occurredAtEpochMs)
                put("encodedEvent", AtlasEventCodec.encode(snapshot))
            }
            db.insertOrThrow("observability_execution_events", null, values)
        }
        if (failMigration) {
            db.execSQL("CREATE TABLE migration_collision (id INTEGER NOT NULL)")
            db.execSQL(
                "CREATE INDEX index_observability_journal_events_actionId ON migration_collision (id)"
            )
        }
        db.execSQL("PRAGMA user_version = 1")
        db.close()
    }

    @Test fun migrationPreservesLegacyPayloadIdentityAndSequence() = runBlocking {
        val dir = Files.createTempDirectory("atlas-journal-v1-v2").toFile()
        try {
            val file = File(dir, "isolated-journal-test.db")
            val id = UUID.randomUUID()
            val first = execution(id)
            val second = execution(id)
            val firstPayload = AtlasEventCodec.encode(first)
            val secondPayload = AtlasEventCodec.encode(second)
            createV1(file, listOf(first to 2L, second to 5L))

            val db = Room.databaseBuilder(
                context, ExecutionJournalDatabase::class.java, file.absolutePath
            ).addMigrations(ExecutionJournalMigrations.MIGRATION_1_2)
                .allowMainThreadQueries().build()
            try {
                val repository = ExecutionJournalRepository(db)
                val rows = (repository.readExecution(id) as JournalReadResult.Success).records
                assertEquals(listOf(2L, 5L), rows.map { it.sequence })
                val firstRow = db.executionJournalDao().findByEventId(first.event.eventId.toString())!!
                val secondRow = db.executionJournalDao().findByEventId(second.event.eventId.toString())!!
                assertEquals(JournalStreamType.EXECUTION, firstRow.streamType)
                assertEquals(id.toString(), firstRow.streamId)
                assertNull(firstRow.actionId)
                assertEquals(firstPayload, firstRow.encodedEvent)
                assertEquals(secondPayload, secondRow.encodedEvent)
                assertEquals(JournalAppendResult.Appended(6L), repository.append(execution(id)))
            } finally {
                db.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun failedMigrationRollsBackWithoutDroppingLegacyRows() {
        val dir = Files.createTempDirectory("atlas-journal-v1-v2-rollback").toFile()
        try {
            val file = File(dir, "isolated-journal-test.db")
            val snapshot = execution()
            createV1(file, listOf(snapshot to 7L), failMigration = true)
            val candidate = Room.databaseBuilder(
                context, ExecutionJournalDatabase::class.java, file.absolutePath
            ).addMigrations(ExecutionJournalMigrations.MIGRATION_1_2)
                .allowMainThreadQueries().build()
            try {
                candidate.openHelper.writableDatabase
                fail("Expected migration to fail on the injected index-name collision")
            } catch (_: Exception) {
                // The Room migration transaction must roll back to the original v1 file.
            } finally {
                candidate.close()
            }

            val legacy = SQLiteDatabase.openDatabase(
                file.absolutePath, null, SQLiteDatabase.OPEN_READONLY
            )
            try {
                assertEquals(1, legacy.version)
                legacy.rawQuery(
                    "SELECT COUNT(*) FROM observability_execution_events WHERE eventId = ?",
                    arrayOf(snapshot.event.eventId.toString())
                ).use {
                    assertTrue(it.moveToFirst())
                    assertEquals(1, it.getInt(0))
                }
                legacy.rawQuery(
                    "SELECT COUNT(*) FROM sqlite_master " +
                        "WHERE type='table' AND name='observability_journal_events'",
                    null
                ).use {
                    assertTrue(it.moveToFirst())
                    assertEquals(0, it.getInt(0))
                }
            } finally {
                legacy.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
