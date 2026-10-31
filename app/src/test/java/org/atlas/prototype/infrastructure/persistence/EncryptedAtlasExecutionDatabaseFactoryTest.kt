package org.atlas.prototype.infrastructure.persistence

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.atlas.prototype.domain.files.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EncryptedAtlasExecutionDatabaseFactoryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val databaseName = "atlas-encrypted-factory-test.db"
    private lateinit var database: AtlasExecutionDatabase

    private class TestProtector : PassphraseProtector {
        override fun encrypt(passphrase: ByteArray) = ProtectedPassphrase(
            passphrase.map { (it.toInt() xor 0x5A).toByte() }.toByteArray(),
            ByteArray(12) { 9 }
        )
        override fun decrypt(protected: ProtectedPassphrase) = protected.ciphertext.map {
            (it.toInt() xor 0x5A).toByte()
        }.toByteArray()
    }

    private fun provider() = DatabasePassphraseProvider(context, TestProtector())

    private fun openDatabase() = EncryptedAtlasExecutionDatabaseFactory.create(
        context,
        databaseName,
        provider()
    ).also {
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

    @Test fun encryptedRoomDatabaseCreatesPersistsAndReopens() {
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

    @Test fun databaseNameMustBeSimpleFilename() {
        try {
            EncryptedAtlasExecutionDatabaseFactory.create(
                context,
                "../outside.db",
                provider()
            )
            fail("Path traversal database name must be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected before opening or creating any database.
        }
    }
}
