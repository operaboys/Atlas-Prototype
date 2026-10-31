package org.atlas.prototype.infrastructure.persistence

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EncryptedAtlasExecutionDatabaseFactoryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private class TestProtector : PassphraseProtector {
        override fun encrypt(passphrase: ByteArray) = ProtectedPassphrase(
            passphrase.map { (it.toInt() xor 0x5A).toByte() }.toByteArray(),
            ByteArray(12) { 9 }
        )
        override fun decrypt(protected: ProtectedPassphrase) = protected.ciphertext.map {
            (it.toInt() xor 0x5A).toByte()
        }.toByteArray()
    }

    @Before fun clearKeyMetadata() {
        context.getSharedPreferences("atlas_database_key", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test fun databaseNameMustBeSimpleFilename() {
        try {
            EncryptedAtlasExecutionDatabaseFactory.create(
                context,
                "../outside.db",
                DatabasePassphraseProvider(context, TestProtector())
            )
            fail("Path traversal database name must be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected before loading SQLCipher or creating a database.
        }
    }
}
