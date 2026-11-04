package org.atlas.prototype.infrastructure.persistence

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase as AndroidSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.zetetic.database.sqlcipher.SQLiteDatabase as SQLCipherDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.atlas.prototype.infrastructure.persistence.migration.SqlCipherExportMetadataRestorer
import java.io.File

/**
 * Characterizes which SQLite database-level PRAGMA values survive the pinned
 * SQLCipher 4.15.0 sqlcipher_export path. This is a fixture-only test: it never
 * opens Atlas's active Room database or uses persistent key metadata.
 */
@RunWith(AndroidJUnit4::class)
class SqlCipherExportMetadataContractInstrumentedTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val source = File(context.cacheDir, SOURCE_NAME)
    private val target = File(context.cacheDir, TARGET_NAME)
    private val passphrase = ByteArray(32) { index -> (index * 11 + 5).toByte() }

    @Before
    fun setUp() {
        deleteDatabaseFiles(source)
        deleteDatabaseFiles(target)
    }

    @After
    fun tearDown() {
        passphrase.fill(0)
        deleteDatabaseFiles(source)
        deleteDatabaseFiles(target)
    }

    @Test
    fun exportPreservesDatabaseMetadataInventory() {
        System.loadLibrary("sqlcipher")
        createPlaintextFixture()

        val sourceMetadata = readPlaintextMetadata()
        assertEquals("Fixture must use the intended non-default auto_vacuum mode", 1, sourceMetadata.autoVacuum)
        assertEquals("Fixture application_id must be non-zero", APPLICATION_ID, sourceMetadata.applicationId)
        assertEquals("Fixture user_version must be non-zero", USER_VERSION, sourceMetadata.userVersion)

        assertTrue("Encrypted target must be exclusively created", target.createNewFile())

        val sourceDb = SQLCipherDatabase.openDatabase(
            source.absolutePath,
            null as SQLCipherDatabase.CursorFactory?,
            SQLCipherDatabase.OPEN_READWRITE
        )
        var attached = false
        try {
            sourceDb.execSQL(
                "ATTACH DATABASE ? AS encrypted KEY ?",
                arrayOf<Any>(target.absolutePath, passphrase)
            )
            attached = true
            sourceDb.rawQuery("SELECT sqlcipher_export('encrypted')", emptyArray<String>()).use {
                assertTrue("sqlcipher_export must return a result row", it.moveToFirst())
            }
            sourceDb.execSQL("DETACH DATABASE encrypted")
            attached = false
        } finally {
            try {
                if (attached) sourceDb.execSQL("DETACH DATABASE encrypted")
            } finally {
                sourceDb.close()
            }
        }

        val encryptedDb = SQLCipherDatabase.openDatabase(
            target.absolutePath,
            passphrase,
            null,
            SQLCipherDatabase.OPEN_READWRITE,
            null
        )
        val targetMetadata = try {
            SqlCipherExportMetadataRestorer.restore(
                database = encryptedDb,
                autoVacuum = sourceMetadata.autoVacuum,
                userVersion = sourceMetadata.userVersion,
                applicationId = sourceMetadata.applicationId
            )
            readCipherMetadata(encryptedDb)
        } finally {
            encryptedDb.close()
        }

        assertEquals(
            "SQLite metadata changed during sqlcipher_export. Source=$sourceMetadata; target=$targetMetadata",
            sourceMetadata,
            targetMetadata
        )
    }

    private fun createPlaintextFixture() {
        val openParams = AndroidSQLiteDatabase.OpenParams.Builder()
            .setOpenFlags(
                AndroidSQLiteDatabase.OPEN_READWRITE or
                    AndroidSQLiteDatabase.CREATE_IF_NECESSARY
            )
            .setJournalMode(AndroidSQLiteDatabase.JOURNAL_MODE_DELETE)
            .build()

        AndroidSQLiteDatabase.openDatabase(source, openParams).use { db ->
            db.execSQL("PRAGMA page_size = 4096")
            db.execSQL("PRAGMA auto_vacuum = FULL")
            db.execSQL("VACUUM")
            db.execSQL("PRAGMA application_id = $APPLICATION_ID")
            db.execSQL("PRAGMA user_version = $USER_VERSION")
            assertTrue(
                "Fixture must open in DELETE journal mode",
                pragmaString(db, "journal_mode").equals(
                    AndroidSQLiteDatabase.JOURNAL_MODE_DELETE,
                    ignoreCase = true
                )
            )
            db.execSQL("CREATE TABLE metadata_payload (id INTEGER PRIMARY KEY, value TEXT NOT NULL)")
            val values = ContentValues().apply {
                put("id", 1)
                put("value", "metadata-contract-fixture")
            }
            assertEquals(1L, db.insertOrThrow("metadata_payload", null, values))
        }
    }
    private fun readPlaintextMetadata(): MetadataInventory =
        AndroidSQLiteDatabase.openDatabase(
            source.absolutePath,
            null,
            AndroidSQLiteDatabase.OPEN_READONLY
        ).use { db ->
            MetadataInventory(
                pageSize = pragmaInt(db, "page_size"),
                encoding = pragmaString(db, "encoding"),
                autoVacuum = pragmaInt(db, "auto_vacuum"),
                journalMode = pragmaString(db, "journal_mode"),
                userVersion = pragmaInt(db, "user_version"),
                applicationId = pragmaInt(db, "application_id")
            )
        }

    private fun readCipherMetadata(db: SQLCipherDatabase): MetadataInventory =
        MetadataInventory(
            pageSize = pragmaInt(db, "page_size"),
            encoding = pragmaString(db, "encoding"),
            autoVacuum = pragmaInt(db, "auto_vacuum"),
            journalMode = pragmaString(db, "journal_mode"),
            userVersion = pragmaInt(db, "user_version"),
            applicationId = pragmaInt(db, "application_id")
        )

    private fun pragmaInt(db: AndroidSQLiteDatabase, name: String): Int =
        db.rawQuery("PRAGMA $name", null).use { cursor ->
            check(cursor.moveToFirst()) { "PRAGMA $name returned no row" }
            cursor.getInt(0)
        }

    private fun pragmaString(db: AndroidSQLiteDatabase, name: String): String =
        db.rawQuery("PRAGMA $name", null).use { cursor ->
            check(cursor.moveToFirst()) { "PRAGMA $name returned no row" }
            cursor.getString(0)
        }

    private fun pragmaInt(db: SQLCipherDatabase, name: String): Int =
        db.rawQuery("PRAGMA $name", emptyArray<String>()).use { cursor ->
            check(cursor.moveToFirst()) { "PRAGMA $name returned no row" }
            cursor.getInt(0)
        }

    private fun pragmaString(db: SQLCipherDatabase, name: String): String =
        db.rawQuery("PRAGMA $name", emptyArray<String>()).use { cursor ->
            check(cursor.moveToFirst()) { "PRAGMA $name returned no row" }
            cursor.getString(0)
        }

    private fun deleteDatabaseFiles(file: File) {
        listOf(
            file,
            File(file.path + "-wal"),
            File(file.path + "-shm"),
            File(file.path + "-journal")
        ).forEach { candidate ->
            if (candidate.exists()) {
                assertTrue("Unable to remove test fixture artifact: ${candidate.name}", candidate.delete())
            }
        }
    }

    private data class MetadataInventory(
        val pageSize: Int,
        val encoding: String,
        val autoVacuum: Int,
        val journalMode: String,
        val userVersion: Int,
        val applicationId: Int
    )

    private companion object {
        const val SOURCE_NAME = "atlas-export-metadata-source.db"
        const val TARGET_NAME = "atlas-export-metadata-target.db"
        const val APPLICATION_ID = 1096043603
        const val USER_VERSION = 17
    }
}
