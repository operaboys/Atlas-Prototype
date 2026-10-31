package org.atlas.prototype.infrastructure.persistence

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.atlas.prototype.domain.files.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EncryptedAtlasExecutionDatabaseFactoryInstrumentedTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val databaseName = "atlas-encrypted-instrumented-test.db"
    private lateinit var database: AtlasExecutionDatabase

    private class TestProtector(private val mask: Int = 0x5A) : PassphraseProtector {
        override fun encrypt(passphrase: ByteArray) = ProtectedPassphrase(
            passphrase.map { (it.toInt() xor mask).toByte() }.toByteArray(),
            ByteArray(12) { 9 }
        )
        override fun decrypt(protected: ProtectedPassphrase) = protected.ciphertext.map {
            (it.toInt() xor mask).toByte()
        }.toByteArray()
    }

    private fun provider(mask: Int = 0x5A) =
        DatabasePassphraseProvider(context, TestProtector(mask))

    private fun openDatabase(mask: Int = 0x5A): AtlasExecutionDatabase =
        EncryptedAtlasExecutionDatabaseFactory.create(context, databaseName, provider(mask))
            .also {
                it.openHelper.writableDatabase
                database = it
            }

    private fun record(id: String) = DirectoryExecution(
        executionId = ExecutionId(id),
        status = DirectoryExecutionStatus.UNKNOWN,
        request = DirectoryExecutionRequestSnapshot(
            "parent-ref",
            LocationKind.TERMUX_PATH,
            ContextProvenance.EXPLICIT_SELECTION,
            "child",
            ConflictPolicy.CREATE_ONLY
        )
    )

    @Before fun setUp() {
        context.deleteDatabase(databaseName)
        context.getSharedPreferences("atlas_database_key", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @After fun tearDown() {
        if (::database.isInitialized) database.close()
        context.deleteDatabase(databaseName)
        context.getSharedPreferences("atlas_database_key", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test fun encryptedDatabasePersistsAndReopensWithSamePassphrase() {
        val first = openDatabase()
        val firstRepository = RoomDirectoryExecutionRepository(first)
        val value = record("encrypted-reopen")
        assertTrue(firstRepository.insertIfAbsent(value))
        assertEquals(value, firstRepository.get(value.executionId))
        first.close()

        val reopened = openDatabase()
        val reopenedRepository = RoomDirectoryExecutionRepository(reopened)
        assertEquals(value, reopenedRepository.get(value.executionId))
        assertEquals(1, reopenedRepository.getJournal(value.executionId).size)
    }

    @Test fun encryptedDatabaseRejectsIncorrectPassphrase() {
        val first = openDatabase()
        assertTrue(RoomDirectoryExecutionRepository(first).insertIfAbsent(record("wrong-key")))
        first.close()

        try {
            val wrongKeyDatabase = openDatabase(mask = 0x5B)
            wrongKeyDatabase.openHelper.writableDatabase
            wrongKeyDatabase.close()
            fail("SQLCipher must reject a database opened with the wrong passphrase.")
        } catch (_: Exception) {
            // Expected: wrong key must fail rather than opening or replacing the database.
        }
    }
}
