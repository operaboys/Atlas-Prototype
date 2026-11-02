package org.atlas.prototype.infrastructure.persistence

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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
        var lastUnwrappedPassphrase: ByteArray? = null

        override fun encrypt(passphrase: ByteArray) = ProtectedPassphrase(
            passphrase.map { (it.toInt() xor mask).toByte() }.toByteArray(),
            ByteArray(12) { 9 }
        )

        override fun decrypt(protected: ProtectedPassphrase): ByteArray =
            protected.ciphertext.map { (it.toInt() xor mask).toByte() }
                .toByteArray()
                .also { lastUnwrappedPassphrase = it }
    }

    private fun provider(mask: Int = 0x5A) =
        DatabasePassphraseProvider(context, TestProtector(mask))

    private fun keystoreProvider() = DatabasePassphraseProvider(
        context,
        AndroidKeystoreAesGcmProtector()
    )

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

    private fun clearKeystoreAlias() {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS)
    }

    @Before fun setUp() {
        context.deleteDatabase(databaseName)
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        clearKeystoreAlias()
    }

    @After fun tearDown() {
        if (::database.isInitialized) database.close()
        context.deleteDatabase(databaseName)
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        clearKeystoreAlias()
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

    @Test fun passphraseBufferIsClearedWhenRoomDatabaseClosesAndCanBeUnwrappedAgain() {
        // Seed the persisted wrapped passphrase first. The tracked provider below
        // must take the decrypt path so the test can observe its returned byte array.
        val seedPassphrase = provider().getOrCreatePassphrase()
        seedPassphrase.fill(0)

        val protector = TestProtector()
        val trackedProvider = DatabasePassphraseProvider(context, protector)
        val firstDatabase = EncryptedAtlasExecutionDatabaseFactory.create(
            context,
            databaseName,
            trackedProvider
        )
        val firstRepository = RoomDirectoryExecutionRepository(firstDatabase)
        val value = record("passphrase-lifecycle")
        assertTrue(firstRepository.insertIfAbsent(value))

        val retainedPassphrase = requireNotNull(protector.lastUnwrappedPassphrase)
        assertEquals(32, retainedPassphrase.size)
        assertTrue(retainedPassphrase.any { it != 0.toByte() })

        firstDatabase.close()
        assertTrue(
            "The helper-owned passphrase buffer must be zeroed on close",
            retainedPassphrase.all { it == 0.toByte() }
        )

        val reopenedDatabase = openDatabase()
        try {
            assertEquals(value, RoomDirectoryExecutionRepository(reopenedDatabase).get(value.executionId))
        } finally {
            reopenedDatabase.close()
        }
    }

    @Test fun encryptedDatabaseRejectsIncorrectPassphrase() {
        val first = openDatabase()
        assertTrue(RoomDirectoryExecutionRepository(first).insertIfAbsent(record("wrong-key")))
        first.close()

        val wrongKeyDatabase = EncryptedAtlasExecutionDatabaseFactory.create(
            context,
            databaseName,
            provider(mask = 0x5B)
        )
        try {
            wrongKeyDatabase.openHelper.writableDatabase
            fail("SQLCipher must reject a database opened with the wrong passphrase.")
        } catch (_: Exception) {
            // The test protector successfully unwraps 32 bytes, but the bytes are wrong.
            // Therefore this failure occurs while SQLCipher opens the existing database.
        } finally {
            wrongKeyDatabase.close()
        }
    }

    @Test fun androidKeystoreProtectorPersistsAndUnwrapsAcrossProviderInstances() {
        val first = keystoreProvider().getOrCreatePassphrase()
        assertEquals(32, first.size)

        val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        val ciphertext = preferences.getString(KEY_CIPHERTEXT, null)
        val iv = preferences.getString(KEY_IV, null)
        assertFalse(ciphertext.isNullOrBlank())
        assertFalse(iv.isNullOrBlank())
        assertEquals(12, Base64.decode(iv, Base64.NO_WRAP).size)
        assertFalse(ciphertext == Base64.encodeToString(first, Base64.NO_WRAP))

        val second = keystoreProvider().getOrCreatePassphrase()
        try {
            assertArrayEquals(first, second)
        } finally {
            first.fill(0)
            second.fill(0)
        }
    }

    @Test fun concurrentProviderInstancesCreateOneStablePassphrase() {
        val workers = 8
        val ready = CountDownLatch(workers)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(workers)
        val futures = (0 until workers).map {
            executor.submit<ByteArray> {
                ready.countDown()
                check(start.await(10, TimeUnit.SECONDS))
                keystoreProvider().getOrCreatePassphrase()
            }
        }

        assertTrue(ready.await(10, TimeUnit.SECONDS))
        start.countDown()
        val results = try {
            futures.map { it.get(20, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }
        try {
            results.drop(1).forEach { assertArrayEquals(results.first(), it) }
            val persisted = keystoreProvider().getOrCreatePassphrase()
            try {
                assertArrayEquals(results.first(), persisted)
            } finally {
                persisted.fill(0)
            }
        } finally {
            results.forEach { it.fill(0) }
        }
    }

    @Test fun androidKeystoreProtectorRejectsTamperedWrappedPassphrase() {
        val original = keystoreProvider().getOrCreatePassphrase()
        original.fill(0)

        val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        val encoded = requireNotNull(preferences.getString(KEY_CIPHERTEXT, null))
        val ciphertext = Base64.decode(encoded, Base64.NO_WRAP)
        ciphertext[0] = (ciphertext[0].toInt() xor 0x01).toByte()
        assertTrue(
            preferences.edit()
                .putString(KEY_CIPHERTEXT, Base64.encodeToString(ciphertext, Base64.NO_WRAP))
                .commit()
        )

        try {
            keystoreProvider().getOrCreatePassphrase()
            fail("Modified ciphertext must fail AES-GCM authentication.")
        } catch (_: IllegalStateException) {
            // Authenticated decryption must fail closed.
        }
    }

    @Test fun androidKeystoreProtectorFailsClosedWhenWrappedMetadataIsMissing() {
        val passphrase = keystoreProvider().getOrCreatePassphrase()
        passphrase.fill(0)

        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()

        try {
            keystoreProvider().getOrCreatePassphrase()
            fail("An existing Keystore key with missing metadata must not rotate the key.")
        } catch (_: IllegalStateException) {
            // Existing key + missing wrapped metadata is an unrecoverable state.
        }
    }

    companion object {
        private const val PREFERENCES_NAME = "atlas_database_key"
        private const val KEY_CIPHERTEXT = "wrapped_passphrase"
        private const val KEY_IV = "gcm_iv"
        private const val KEY_ALIAS = "org.atlas.prototype.database.passphrase.v1"
    }
}
