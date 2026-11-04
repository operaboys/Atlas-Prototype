package org.atlas.prototype.infrastructure.persistence

import android.content.ContentValues
import android.content.Context
import android.util.Log
import android.database.sqlite.SQLiteDatabase as AndroidSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.zetetic.database.sqlcipher.SQLiteDatabase as SQLCipherDatabase
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.atlas.prototype.infrastructure.persistence.migration.DatabaseMetadataInventory
import org.atlas.prototype.infrastructure.persistence.migration.EncryptedTempTarget
import org.atlas.prototype.infrastructure.persistence.migration.MigrationPassphraseLease
import org.atlas.prototype.infrastructure.persistence.migration.SnapshotArtifact
import org.atlas.prototype.infrastructure.persistence.migration.SnapshotManifest
import org.atlas.prototype.infrastructure.persistence.migration.SqlCipherExportAdapter
import org.atlas.prototype.infrastructure.persistence.migration.WorkingSnapshot
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

/**
 * Characterizes which SQLite database-level PRAGMA values survive the pinned
 * SQLCipher 4.15.0 sqlcipher_export path. This is a fixture-only test: it never
 * opens Atlas's active Room database or uses persistent key metadata.
 */
@RunWith(AndroidJUnit4::class)
class SqlCipherExportMetadataContractInstrumentedTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val workingDirectory = File(context.cacheDir, WORKING_DIRECTORY_NAME)
    private val source = File(workingDirectory, SOURCE_NAME)
    private val target = File(context.cacheDir, TARGET_NAME)
    private val passphrase = ByteArray(32) { index -> (index * 11 + 5).toByte() }

    @Before
    fun setUp() {
        workingDirectory.deleteRecursively()
        deleteDatabaseFiles(target)
        assertTrue("Unable to create isolated working directory", workingDirectory.mkdir())
    }

    @After
    fun tearDown() {
        passphrase.fill(0)
        workingDirectory.deleteRecursively()
        deleteDatabaseFiles(target)
    }

    @Test
    fun adapterExportsAndPreservesDatabaseMetadataInventory() {
        createPlaintextFixture()
        val sourceMetadata = readPlaintextMetadata()
        assertEquals(1, sourceMetadata.autoVacuum)
        assertEquals(APPLICATION_ID, sourceMetadata.applicationId)
        assertEquals(USER_VERSION, sourceMetadata.userVersion)

        val normalizedTarget = target.absoluteFile.toPath().toAbsolutePath().normalize().toFile()
        val normalizedParent = normalizedTarget.parentFile
            ?: throw AssertionError("Normalized target has no parent: ${normalizedTarget.path}")
        val canonicalParent = target.parentFile?.canonicalFile
            ?: throw AssertionError("Target has no parent: ${target.path}")
        val targetExistsNoFollow = Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)
        val targetIsSymbolicLink = Files.isSymbolicLink(target.toPath())
        Log.i(
            "AtlasSqlCipherExportDiag",
            "target=${target.absolutePath}; normalizedTarget=${normalizedTarget.path}; " +
                "normalizedParent=${normalizedParent.path}; canonicalParent=${canonicalParent.path}; " +
                "parentsEqual=${normalizedParent == canonicalParent}; " +
                "targetExistsNoFollow=$targetExistsNoFollow; targetIsSymbolicLink=$targetIsSymbolicLink"
        )
        assertFalse("Target unexpectedly exists immediately before adapter invocation: ${target.absolutePath}", targetExistsNoFollow)
        assertFalse("Target is a symbolic link immediately before adapter invocation: ${target.absolutePath}", targetIsSymbolicLink)
        assertEquals(
            "Adapter parent comparison would fail: normalizedParent=${normalizedParent.path}, canonicalParent=${canonicalParent.path}",
            canonicalParent,
            normalizedParent
        )
        val lease = MigrationPassphraseLease(passphrase)
        try {
            val result = SqlCipherExportAdapter().export(
                source = workingSnapshot(),
                encryptedTarget = EncryptedTempTarget(target),
                passphrase = lease
            )

            assertTrue("Encrypted target must exist after export", result.file.isFile)
            assertTrue("Encrypted target must be non-empty", result.fingerprint.length > 0L)
            assertEquals(sourceMetadata, result.metadata.toTestInventory())

            val reopened = SQLCipherDatabase.openDatabase(
                target.absolutePath,
                passphrase,
                null,
                SQLCipherDatabase.OPEN_READWRITE,
                null
            )
            try {
                assertEquals(sourceMetadata, readCipherMetadata(reopened))
                reopened.rawQuery(
                    "SELECT id, value FROM metadata_payload WHERE id = 1",
                    emptyArray<String>()
                ).use { cursor ->
                    assertTrue("Exported fixture row must exist", cursor.moveToFirst())
                    assertEquals(1, cursor.getInt(0))
                    assertEquals("metadata-contract-fixture", cursor.getString(1))
                }
            } finally {
                reopened.close()
            }
        } finally {
            lease.close()
        }
        assertArrayEquals(ByteArray(32), passphrase)
    }

    private fun workingSnapshot(): WorkingSnapshot {
        val artifact = SnapshotArtifact(
            fileName = source.name,
            length = source.length(),
            sha256 = sha256(source.readBytes())
        )
        val canonical = artifact.fileName + "\u0000" + artifact.length + "\u0000" + artifact.sha256
        val manifest = SnapshotManifest(
            formatVersion = 1,
            runId = "metadata-fixture",
            artifacts = listOf(artifact),
            fingerprint = sha256(canonical.toByteArray(Charsets.UTF_8))
        )
        return WorkingSnapshot(workingDirectory, source, emptyList(), manifest)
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

    private fun DatabaseMetadataInventory.toTestInventory() = MetadataInventory(
        pageSize, encoding, autoVacuum, journalMode, userVersion, applicationId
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

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            "%02x".format(it.toInt() and 0xff)
        }

    private fun deleteDatabaseFiles(file: File) {
        listOf(file, File(file.path + "-wal"), File(file.path + "-shm"), File(file.path + "-journal"))
            .forEach { candidate ->
                Files.deleteIfExists(candidate.toPath())
                assertFalse(
                    "Test fixture artifact must be absent without following links: " + candidate.name,
                    Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)
                )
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
        const val WORKING_DIRECTORY_NAME = "atlas-export-working-fixture"
        const val SOURCE_NAME = "atlas-export-metadata-source.db"
        const val TARGET_NAME = "atlas-export-metadata-target.db"
        const val APPLICATION_ID = 1096043603
        const val USER_VERSION = 17
    }
}
