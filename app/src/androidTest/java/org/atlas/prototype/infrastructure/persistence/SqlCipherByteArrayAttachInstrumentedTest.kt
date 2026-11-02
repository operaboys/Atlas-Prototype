package org.atlas.prototype.infrastructure.persistence

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase as AndroidSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.zetetic.database.sqlcipher.SQLiteDatabase as SQLCipherDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Isolated API spike for the exact SQLCipher Android 4.15.0 ATTACH/export path.
 *
 * This deliberately does not use Atlas's production database, Room composition root,
 * or the active database filename. It proves whether the current 32-byte passphrase
 * can be bound as a byte[] and reopened through the same SQLCipher byte[] API.
 */
@RunWith(AndroidJUnit4::class)
class SqlCipherByteArrayAttachInstrumentedTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun boundByteArrayPassphraseExportsPlaintextAndReopensWithSameBytes() {
        System.loadLibrary("sqlcipher")

        val cacheDir = context.cacheDir
        assertTrue("Instrumentation cache directory must exist: ${cacheDir.absolutePath}", cacheDir.isDirectory)
        assertTrue("Instrumentation cache directory must be writable: ${cacheDir.absolutePath}", cacheDir.canWrite())

        val plaintext = File(cacheDir, "sqlcipher-attach-source.db")
        val encrypted = File(cacheDir, "sqlcipher-attach-output.db")
        deleteDatabaseFiles(plaintext)
        deleteDatabaseFiles(encrypted)

        // Match the existing provider's key material shape without touching its
        // persistent SharedPreferences or Android Keystore alias.
        val passphrase = ByteArray(32) { index -> (index * 7 + 3).toByte() }
        val wrongPassphrase = ByteArray(32) { index -> (index * 7 + 4).toByte() }

        try {
            AndroidSQLiteDatabase.openOrCreateDatabase(plaintext, null).use { plainDb ->
                plainDb.execSQL("CREATE TABLE payload (id INTEGER PRIMARY KEY, value TEXT NOT NULL)")
                val values = ContentValues().apply {
                    put("id", 7)
                    put("value", "atlas-attach-spike")
                }
                assertEquals(7L, plainDb.insertOrThrow("payload", null, values))
            }

            // Experiment: ATTACH was failing with ENOENT on a not-yet-created target.
            // Pre-create the empty target and verify its parent/file state before ATTACH.
            assertTrue(
                "Encrypted output parent must be the cache directory: ${encrypted.parentFile?.absolutePath}",
                encrypted.parentFile == cacheDir
            )
            assertTrue("Unable to pre-create encrypted output file: ${encrypted.absolutePath}", encrypted.createNewFile())
            assertTrue("Encrypted output must exist before ATTACH: ${encrypted.absolutePath}", encrypted.isFile)
            assertTrue("Encrypted output must be writable before ATTACH: ${encrypted.absolutePath}", encrypted.canWrite())

            val source = SQLCipherDatabase.openDatabase(
                plaintext.absolutePath,
                null as SQLCipherDatabase.CursorFactory?,
                SQLCipherDatabase.OPEN_READWRITE
            )
            try {
                source.execSQL(
                    "ATTACH DATABASE ? AS encrypted KEY ?",
                    arrayOf<Any>(encrypted.absolutePath, passphrase)
                )

                // SQLCipher may return a NULL status value for this export call.
                // The meaningful proof is reopening the output and verifying its data below.
                source.rawQuery("SELECT sqlcipher_export('encrypted')", emptyArray<String>()).use { cursor ->
                    assertTrue("sqlcipher_export must return a result row", cursor.moveToFirst())
                }

                source.execSQL("DETACH DATABASE encrypted")
            } finally {
                source.close()
            }

            assertTrue("Encrypted output file must exist after export", encrypted.isFile)
            val reopened = SQLCipherDatabase.openDatabase(
                encrypted.absolutePath,
                passphrase,
                null,
                SQLCipherDatabase.OPEN_READWRITE,
                null
            )
            try {
                reopened.rawQuery(
                    "SELECT id, value FROM payload WHERE id = 7",
                    emptyArray<String>()
                ).use { cursor ->
                    assertTrue("Exported row must exist", cursor.moveToFirst())
                    assertEquals(7, cursor.getInt(0))
                    assertEquals("atlas-attach-spike", cursor.getString(1))
                }
            } finally {
                reopened.close()
            }

            var wrongKeyRejected = false
            try {
                val wrong = SQLCipherDatabase.openDatabase(
                    encrypted.absolutePath,
                    wrongPassphrase,
                    null,
                    SQLCipherDatabase.OPEN_READWRITE,
                    null
                )
                wrong.close()
            } catch (_: Exception) {
                wrongKeyRejected = true
            }
            assertTrue("Exported database must reject a different byte-array passphrase", wrongKeyRejected)
        } finally {
            passphrase.fill(0)
            wrongPassphrase.fill(0)
            deleteDatabaseFiles(plaintext)
            deleteDatabaseFiles(encrypted)
        }
    }

    private fun deleteDatabaseFiles(file: File) {
        listOf(
            file,
            File(file.path + "-wal"),
            File(file.path + "-shm"),
            File(file.path + "-journal")
        ).forEach { candidate ->
            if (candidate.exists()) assertTrue("Unable to remove test artifact: ${candidate.name}", candidate.delete())
        }
    }
}
