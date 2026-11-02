package org.atlas.prototype.infrastructure.persistence

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DatabasePassphraseProviderTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before fun clearKeyMetadata() {
        context.getSharedPreferences("atlas_database_key", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private class TestProtector : PassphraseProtector {
        var failDecrypt = false
        var encryptCalls = 0
        var wrappingKeyExists = false
        override fun hasWrappingKey(): Boolean = wrappingKeyExists
        override fun encrypt(passphrase: ByteArray): ProtectedPassphrase {
            encryptCalls++
            return ProtectedPassphrase(
                passphrase.map { byte -> (byte.toInt() xor 0x5A).toByte() }.toByteArray(),
                ByteArray(12) { 7 }
            )
        }
        override fun decrypt(protected: ProtectedPassphrase): ByteArray {
            check(!failDecrypt) { "simulated authentication failure" }
            return protected.ciphertext.map { byte ->
                (byte.toInt() xor 0x5A).toByte()
            }.toByteArray()
        }
    }

    @Test fun createsRandomPassphraseAndReusesWrappedValue() {
        val protector = TestProtector()
        val first = DatabasePassphraseProvider(context, protector).getOrCreatePassphrase()
        val second = DatabasePassphraseProvider(context, protector).getOrCreatePassphrase()

        assertEquals(32, first.size)
        assertArrayEquals(first, second)
        assertEquals(1, protector.encryptCalls)
        assertFalse(first.all { it == 0.toByte() })
    }

    @Test fun authenticationFailureDoesNotRotateOrReplaceKey() {
        val protector = TestProtector()
        val first = DatabasePassphraseProvider(context, protector).getOrCreatePassphrase()
        protector.failDecrypt = true

        try {
            DatabasePassphraseProvider(context, protector).getOrCreatePassphrase()
            fail("Authentication failure must be propagated")
        } catch (_: IllegalStateException) {
            // Expected. No new key is generated on unwrap failure.
        }
        assertEquals(1, protector.encryptCalls)
        assertEquals(32, first.size)
    }

    @Test fun incompleteMetadataFailsClosed() {
        context.getSharedPreferences("atlas_database_key", Context.MODE_PRIVATE)
            .edit().putString("wrapped_passphrase", "partial").commit()

        try {
            DatabasePassphraseProvider(context, TestProtector()).getOrCreatePassphrase()
            fail("Incomplete metadata must be rejected")
        } catch (_: IllegalStateException) {
            // Expected. The provider must not generate a replacement passphrase.
        }
    }

    @Test fun missingMetadataWithExistingWrappingKeyFailsClosed() {
        val protector = TestProtector()
        protector.wrappingKeyExists = true

        try {
            DatabasePassphraseProvider(context, protector).getOrCreatePassphrase()
            fail("Existing wrapping key with missing metadata must not create a replacement")
        } catch (_: IllegalStateException) {
            // Expected. A missing wrapped record may indicate data loss or tampering.
        }
        assertEquals(0, protector.encryptCalls)
    }

    @Test fun invalidWrappedPassphraseLengthFailsClosedAndClearsPlaintextBuffer() {
        val protector = object : PassphraseProtector {
            var returnedPlaintext: ByteArray? = null

            override fun encrypt(passphrase: ByteArray) =
                ProtectedPassphrase(byteArrayOf(1), ByteArray(12))

            override fun decrypt(protected: ProtectedPassphrase): ByteArray =
                byteArrayOf(1, 2, 3).also { returnedPlaintext = it }
        }

        // Persist wrapped metadata using the normal creation path, then exercise decrypt.
        DatabasePassphraseProvider(context, protector).getOrCreatePassphrase()
        try {
            DatabasePassphraseProvider(context, protector).getOrCreatePassphrase()
            fail("Invalid unwrapped length must be rejected")
        } catch (_: IllegalStateException) {
            // Expected.
        }

        assertArrayEquals(byteArrayOf(0, 0, 0), protector.returnedPlaintext)
    }
}
