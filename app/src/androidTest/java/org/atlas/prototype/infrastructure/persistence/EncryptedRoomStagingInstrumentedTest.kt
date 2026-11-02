package org.atlas.prototype.infrastructure.persistence

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase as AndroidSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.zetetic.database.sqlcipher.SQLiteDatabase as SQLCipherDatabase
import org.atlas.prototype.domain.files.ExecutionId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Isolated proof of encrypted Room staging and the existing 1->2 migration. */
@RunWith(AndroidJUnit4::class)
class EncryptedRoomStagingInstrumentedTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val plaintext = File(context.cacheDir, SOURCE_NAME)
    private val stagingName = "atlas-room-staging-v1-to-v2.db"
    private val stagingFile: File get() = context.getDatabasePath(stagingName)

    @Before fun setUp() {
        context.deleteDatabase(stagingName)
        deleteDatabaseFiles(plaintext)
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After fun tearDown() {
        deleteDatabaseFiles(plaintext)
        context.deleteDatabase(stagingName)
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun encryptedRoomStagingOpensAndMigratesLegacyV1FixtureToV2() {
        val provider = DatabasePassphraseProvider(context, XorTestProtector())
        // Export and Room must use the exact same provider-owned key.
        val passphrase = provider.getOrCreatePassphrase()
        try {
            createVersionOnePlaintextFixture()
            exportFixtureToEncryptedStaging(passphrase)
            assertTrue("Encrypted staging file must exist", stagingFile.isFile)
            assertTrue("Encrypted staging file must be non-empty", stagingFile.length() > 0L)
            val staging = EncryptedAtlasExecutionDatabaseFactory.create(context, stagingName, provider)
            try {
                val database = staging.openHelper.writableDatabase
                assertEquals(2, database.version)
                val migrated = RoomDirectoryExecutionRepository(staging).get(ExecutionId(EXECUTION_ID))
                assertNotNull("The v1 execution row must survive export and Room migration", migrated)
                assertEquals("UNKNOWN", migrated?.status?.name)
                assertEquals("legacy-parent", migrated?.request?.parentReferenceId)
                assertEquals("legacy-child", migrated?.request?.directoryName)
                assertTrue("The migration must create execution_events", database.query(
                    "SELECT name FROM sqlite_master WHERE type='table' AND name='execution_events'"
                ).use { it.moveToFirst() })
                assertTrue("The v2 unique journal index must exist", database.query(
                    "SELECT name FROM sqlite_master WHERE type='index' " +
                        "AND name='index_execution_events_executionId_sequence'"
                ).use { it.moveToFirst() })
                assertTrue("The migrated journal must be queryable and empty",
                    staging.directoryExecutionDao().getEvents(EXECUTION_ID).isEmpty())
            } finally {
                staging.close()
            }
        } finally {
            passphrase.fill(0)
        }
    }

    private fun createVersionOnePlaintextFixture() {
        AndroidSQLiteDatabase.openOrCreateDatabase(plaintext, null).use { db ->
            db.execSQL("""
                CREATE TABLE directory_executions (
                    executionId TEXT NOT NULL, status TEXT NOT NULL,
                    createdLocationReference TEXT, createdLocationKind TEXT,
                    errorCategory TEXT, errorSource TEXT, errorUserMessage TEXT,
                    errorTechnicalDetails TEXT, parentReferenceId TEXT, parentKind TEXT,
                    parentProvenance TEXT, directoryName TEXT, conflictPolicy TEXT,
                    revision INTEGER NOT NULL, PRIMARY KEY(executionId)
                )
            """.trimIndent())
            db.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
            db.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES(42, ?)",
                arrayOf("73b9b7d5b672e4b2665a7fb72e3b23b9")
            )
            val row = ContentValues().apply {
                put("executionId", EXECUTION_ID)
                put("status", "UNKNOWN")
                put("parentReferenceId", "legacy-parent")
                put("parentKind", "TERMUX_PATH")
                put("parentProvenance", "EXPLICIT_SELECTION")
                put("directoryName", "legacy-child")
                put("conflictPolicy", "CREATE_ONLY")
                put("revision", 0)
            }
            assertEquals(1L, db.insertOrThrow("directory_executions", null, row))
            db.execSQL("PRAGMA user_version = 1")
        }
    }

    private fun exportFixtureToEncryptedStaging(passphrase: ByteArray) {
        stagingFile.parentFile?.let { parent ->
            check(parent.isDirectory || parent.mkdirs()) { "Unable to create app database directory." }
        }
        check(stagingFile.createNewFile()) { "Unable to pre-create encrypted staging file." }
        System.loadLibrary("sqlcipher")
        val source = SQLCipherDatabase.openDatabase(
            plaintext.absolutePath, null as SQLCipherDatabase.CursorFactory?,
            SQLCipherDatabase.OPEN_READWRITE
        )
        try {
            source.execSQL(
                "ATTACH DATABASE ? AS encrypted KEY ?",
                arrayOf<Any>(stagingFile.absolutePath, passphrase)
            )
            source.rawQuery("SELECT sqlcipher_export('encrypted')", emptyArray<String>()).use {
                check(it.moveToFirst()) { "sqlcipher_export returned no result row." }
            }
            source.execSQL("DETACH DATABASE encrypted")
        } finally {
            source.close()
        }
    }

    private fun deleteDatabaseFiles(file: File) {
        listOf(file, File(file.path + "-wal"), File(file.path + "-shm"), File(file.path + "-journal"))
            .forEach { if (it.exists()) check(it.delete()) { "Unable to delete " + it.name } }
    }

    private class XorTestProtector : PassphraseProtector {
        override fun encrypt(passphrase: ByteArray) = ProtectedPassphrase(
            passphrase.map { (it.toInt() xor MASK).toByte() }.toByteArray(), ByteArray(12) { 7 }
        )
        override fun decrypt(protected: ProtectedPassphrase) = protected.ciphertext.map {
            (it.toInt() xor MASK).toByte()
        }.toByteArray()
        companion object { private const val MASK = 0x5A }
    }

    companion object {
        private const val SOURCE_NAME = "atlas-room-staging-source-v1.db"
        private const val EXECUTION_ID = "room-staging-legacy-v1"
        private const val PREFERENCES_NAME = "atlas_database_key"
    }
}
