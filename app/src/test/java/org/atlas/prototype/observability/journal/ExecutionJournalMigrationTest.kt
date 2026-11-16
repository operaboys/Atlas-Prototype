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

    private fun execution(id: UUID = UUID.randomUUID(), occurredAt: Long = 1_700_000_000_000L): SafeEventSnapshot {
        val event = AtlasEvent(
            eventId = UUID.randomUUID(),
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

    private fun createV2(file: File, rows: List<Pair<SafeEventSnapshot, Long>>, failMigration: Boolean = false) {
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        db.execSQL("""
            CREATE TABLE observability_journal_events (
                eventId TEXT NOT NULL,
                streamType TEXT NOT NULL,
                streamId TEXT NOT NULL,
                sequence INTEGER NOT NULL,
                actionId TEXT,
                occurredAtEpochMs INTEGER NOT NULL,
                encodedEvent TEXT NOT NULL,
                PRIMARY KEY(eventId)
            )
        """.trimIndent())
        db.execSQL(
            "CREATE UNIQUE INDEX index_observability_journal_events_streamType_streamId_sequence " +
                "ON observability_journal_events (streamType, streamId, sequence)"
        )
        db.execSQL(
            "CREATE INDEX index_observability_journal_events_actionId " +
                "ON observability_journal_events (actionId)"
        )
        db.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
        db.execSQL(
            "INSERT OR REPLACE INTO room_master_table (id, identity_hash) " +
                "VALUES (42, 'eb371c8b5b7523942f1584400a0ad9c4')"
        )
        rows.forEach { (snapshot, sequence) ->
            val event = snapshot.event
            val values = ContentValues().apply {
                put("eventId", event.eventId.toString())
                put("streamType", JournalStreamType.EXECUTION.name)
                put("streamId", event.executionId!!.toString())
                put("sequence", sequence)
                putNull("actionId")
                put("occurredAtEpochMs", event.occurredAtEpochMs)
                put("encodedEvent", AtlasEventCodec.encode(snapshot))
            }
            db.insertOrThrow("observability_journal_events", null, values)
        }
        if (failMigration) {
            db.execSQL("""
                CREATE TABLE observability_journal_stream_state (
                    streamType TEXT NOT NULL,
                    streamId TEXT NOT NULL,
                    lastSequence INTEGER NOT NULL,
                    lastAppendedAtEpochMs INTEGER NOT NULL,
                    PRIMARY KEY(streamType, streamId)
                )
            """.trimIndent())
        }
        db.execSQL("PRAGMA user_version = 2")
        db.close()
    }

    private fun openDatabase(file: File) =
        Room.databaseBuilder(context, ExecutionJournalDatabase::class.java, file.absolutePath)
            .addMigrations(
                ExecutionJournalMigrations.MIGRATION_1_2,
                ExecutionJournalMigrations.MIGRATION_2_3,
                ExecutionJournalMigrations.MIGRATION_3_4
            )
            .allowMainThreadQueries()
            .build()

    @Test fun migrationPreservesLegacyPayloadIdentityAndSequence() = runBlocking {
        val dir = Files.createTempDirectory("atlas-journal-v1-v3").toFile()
        try {
            val file = File(dir, "isolated-journal-test.db")
            val id = UUID.randomUUID()
            val first = execution(id)
            val second = execution(id, 1_700_000_000_100L)
            val firstPayload = AtlasEventCodec.encode(first)
            val secondPayload = AtlasEventCodec.encode(second)
            createV1(file, listOf(first to 2L, second to 5L))

            val db = openDatabase(file)
            try {
                val firstRow = db.executionJournalDao().findByEventId(first.event.eventId.toString())!!
                val secondRow = db.executionJournalDao().findByEventId(second.event.eventId.toString())!!
                val migratedAt = firstRow.storedAtEpochMs
                val repository = ExecutionJournalRepository(db, clock = { migratedAt })
                val rows = (repository.readExecution(id) as JournalReadResult.Success).records
                assertEquals(listOf(2L, 5L), rows.map { it.sequence })
                assertEquals(JournalStreamType.EXECUTION, firstRow.streamType)
                assertEquals(id.toString(), firstRow.streamId)
                assertNull(firstRow.actionId)
                assertEquals(firstPayload, firstRow.encodedEvent)
                assertEquals(secondPayload, secondRow.encodedEvent)
                assertEquals(firstRow.storedAtEpochMs, secondRow.storedAtEpochMs)
                val state = db.executionJournalDao()
                    .findStreamState(JournalStreamType.EXECUTION, id.toString())!!
                assertEquals(5L, state.lastSequence)
                assertEquals(migratedAt, state.lastAppendedAtEpochMs)
                assertEquals(JournalAppendResult.Appended(6L), repository.append(execution(id)))
            } finally {
                db.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun v2ToV3SeedsCheckpointAndPreservesRows() = runBlocking {
        val dir = Files.createTempDirectory("atlas-journal-v2-v3").toFile()
        try {
            val file = File(dir, "isolated-journal-test.db")
            val id = UUID.randomUUID()
            val first = execution(id, 1_600_000_000_010L)
            val second = execution(id, 1_600_000_000_005L)
            createV2(file, listOf(first to 2L, second to 5L))

            val db = openDatabase(file)
            try {
                assertEquals(4, db.openHelper.writableDatabase.version)
                assertEquals(2, db.executionJournalDao().countAll())
                val firstRow = db.executionJournalDao().findByEventId(first.event.eventId.toString())!!
                val secondRow = db.executionJournalDao().findByEventId(second.event.eventId.toString())!!
                val migratedAt = firstRow.storedAtEpochMs
                assertTrue(migratedAt > first.event.occurredAtEpochMs)
                assertEquals(migratedAt, secondRow.storedAtEpochMs)
                val state = db.executionJournalDao()
                    .findStreamState(JournalStreamType.EXECUTION, id.toString())!!
                assertEquals(5L, state.lastSequence)
                assertEquals(migratedAt, state.lastAppendedAtEpochMs)

                var now = migratedAt
                val repository = ExecutionJournalRepository(db, clock = { now })
                repository.pruneExpired()
                assertEquals("Legacy rows receive a full post-migration retention window", 2, db.executionJournalDao().countAll())

                assertEquals(JournalAppendResult.Appended(6L), repository.append(execution(id)))
                assertEquals(3, db.executionJournalDao().countAll())

                now += JournalRetentionPolicy.DEFAULT_MAX_AGE_MS + 1L
                repository.pruneExpired()
                assertEquals("Migrated rows expire after the full 30-day window", 0, db.executionJournalDao().countAll())
            } finally {
                db.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun failedV2ToV3MigrationRollsBackWithoutChangingV2Rows() {
        val dir = Files.createTempDirectory("atlas-journal-v2-v3-rollback").toFile()
        try {
            val file = File(dir, "isolated-journal-test.db")
            val snapshot = execution()
            createV2(file, listOf(snapshot to 7L), failMigration = true)
            val candidate = openDatabase(file)
            try {
                candidate.openHelper.writableDatabase
                fail("Expected v2→v3 migration to fail on the injected table-name collision")
            } catch (_: Exception) {
                // Room's migration transaction must preserve the original v2 database.
            } finally {
                candidate.close()
            }

            val legacy = SQLiteDatabase.openDatabase(
                file.absolutePath, null, SQLiteDatabase.OPEN_READONLY
            )
            try {
                assertEquals(2, legacy.version)
                legacy.rawQuery(
                    "SELECT COUNT(*) FROM observability_journal_events WHERE eventId = ?",
                    arrayOf(snapshot.event.eventId.toString())
                ).use {
                    assertTrue(it.moveToFirst())
                    assertEquals(1, it.getInt(0))
                }
                legacy.rawQuery(
                    "PRAGMA table_info(observability_journal_events)",
                    null
                ).use { cursor ->
                    var hasStoredAt = false
                    while (cursor.moveToNext()) {
                        if (cursor.getString(cursor.getColumnIndexOrThrow("name")) == "storedAtEpochMs") {
                            hasStoredAt = true
                        }
                    }
                    assertFalse(hasStoredAt)
                }
            } finally {
                legacy.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun failedV1ToV2MigrationRollsBackWithoutDroppingLegacyRows() {
        val dir = Files.createTempDirectory("atlas-journal-v1-v2-rollback").toFile()
        try {
            val file = File(dir, "isolated-journal-test.db")
            val snapshot = execution()
            createV1(file, listOf(snapshot to 7L), failMigration = true)
            val candidate = openDatabase(file)
            try {
                candidate.openHelper.writableDatabase
                fail("Expected v1→v2 migration to fail on the injected index-name collision")
            } catch (_: Exception) {
                // Room's migration transaction must roll back to the original v1 file.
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
