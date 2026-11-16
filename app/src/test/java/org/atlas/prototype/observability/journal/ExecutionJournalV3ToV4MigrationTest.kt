package org.atlas.prototype.observability.journal

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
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
class ExecutionJournalV3ToV4MigrationTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun createV3(file: File, collision: Boolean = false): Pair<String, String> {
        val eventId = UUID.randomUUID().toString()
        val executionId = UUID.randomUUID().toString()
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        db.execSQL("""
            CREATE TABLE observability_journal_events (
                eventId TEXT NOT NULL,
                streamType TEXT NOT NULL,
                streamId TEXT NOT NULL,
                sequence INTEGER NOT NULL,
                actionId TEXT,
                occurredAtEpochMs INTEGER NOT NULL,
                storedAtEpochMs INTEGER NOT NULL DEFAULT 0,
                encodedEvent TEXT NOT NULL,
                PRIMARY KEY(eventId)
            )
        """.trimIndent())
        db.execSQL("""
            CREATE UNIQUE INDEX index_observability_journal_events_streamType_streamId_sequence
            ON observability_journal_events (streamType, streamId, sequence)
        """.trimIndent())
        db.execSQL("""
            CREATE INDEX index_observability_journal_events_actionId
            ON observability_journal_events (actionId)
        """.trimIndent())
        db.execSQL("""
            CREATE INDEX index_observability_journal_events_storedAtEpochMs
            ON observability_journal_events (storedAtEpochMs)
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE observability_journal_stream_state (
                streamType TEXT NOT NULL,
                streamId TEXT NOT NULL,
                lastSequence INTEGER NOT NULL,
                lastAppendedAtEpochMs INTEGER NOT NULL,
                PRIMARY KEY(streamType, streamId)
            )
        """.trimIndent())
        db.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
        db.execSQL("""
            INSERT OR REPLACE INTO room_master_table (id, identity_hash)
            VALUES (42, 'd5684f963ce32044fbab30da02d34a5d')
        """.trimIndent())
        db.execSQL("""
            INSERT INTO observability_journal_events
                (eventId, streamType, streamId, sequence, actionId,
                 occurredAtEpochMs, storedAtEpochMs, encodedEvent)
            VALUES (?, 'EXECUTION', ?, 7, NULL, 1000, 1000, 'legacy-payload')
        """.trimIndent(), arrayOf(eventId, executionId))
        db.execSQL("""
            INSERT INTO observability_journal_stream_state
                (streamType, streamId, lastSequence, lastAppendedAtEpochMs)
            VALUES ('EXECUTION', ?, 7, 1000)
        """.trimIndent(), arrayOf(executionId))
        if (collision) {
            db.execSQL("CREATE TABLE migration_collision (id INTEGER NOT NULL)")
            db.execSQL("""
                CREATE INDEX index_observability_journal_outbox_receipts_executionId_outboxSequence
                ON migration_collision (id)
            """.trimIndent())
        }
        db.execSQL("PRAGMA user_version = 3")
        db.close()
        return eventId to executionId
    }

    private fun openV3(file: File) = Room.databaseBuilder(
        context,
        ExecutionJournalDatabase::class.java,
        file.absolutePath
    ).addMigrations(ExecutionJournalMigrations.MIGRATION_3_4)
        .allowMainThreadQueries().build()

    @Test fun migrationAddsReceiptTableAndPreservesExistingJournalRowsAndCheckpoints() = runBlocking {
        val dir = Files.createTempDirectory("atlas-journal-v3-v4").toFile()
        try {
            val file = File(dir, "isolated-journal-test.db")
            val (eventId, executionId) = createV3(file)
            val database = openV3(file)
            try {
                assertEquals(4, database.openHelper.writableDatabase.version)
                val row = database.executionJournalDao().findByEventId(eventId)!!
                assertEquals(JournalStreamType.EXECUTION, row.streamType)
                assertEquals(executionId, row.streamId)
                assertEquals(7L, row.sequence)
                assertEquals("legacy-payload", row.encodedEvent)
                val state = database.executionJournalDao()
                    .findStreamState(JournalStreamType.EXECUTION, executionId)!!
                assertEquals(7L, state.lastSequence)
                assertEquals(1000L, state.lastAppendedAtEpochMs)
                assertTrue(database.executionJournalDao().getAllOutboxReceipts().isEmpty())
            } finally {
                database.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun failedMigrationRollsBackAndLeavesVersion3DataIntact() {
        val dir = Files.createTempDirectory("atlas-journal-v3-v4-rollback").toFile()
        try {
            val file = File(dir, "isolated-journal-test.db")
            val (eventId, _) = createV3(file, collision = true)
            val candidate = openV3(file)
            try {
                candidate.openHelper.writableDatabase
                fail("Expected v3→v4 migration to fail on the injected index-name collision")
            } catch (_: Exception) {
                // Room's migration transaction must leave the v3 database untouched.
            } finally {
                candidate.close()
            }

            val legacy = SQLiteDatabase.openDatabase(
                file.absolutePath, null, SQLiteDatabase.OPEN_READONLY
            )
            try {
                assertEquals(3, legacy.version)
                legacy.rawQuery(
                    "SELECT COUNT(*) FROM observability_journal_events WHERE eventId = ?",
                    arrayOf(eventId)
                ).use {
                    assertTrue(it.moveToFirst())
                    assertEquals(1, it.getInt(0))
                }
                legacy.rawQuery(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type='table' " +
                        "AND name='observability_journal_outbox_receipts'",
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
