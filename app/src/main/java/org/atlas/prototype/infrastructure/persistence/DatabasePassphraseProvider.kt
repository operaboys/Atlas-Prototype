package org.atlas.prototype.infrastructure.persistence

import android.content.Context
import android.util.Base64
import java.security.SecureRandom

/**
 * Owns the random SQLCipher passphrase lifecycle.
 *
 * Only the wrapped passphrase and GCM IV are persisted. A partially present or
 * undecryptable record is a hard failure: this provider never silently rotates keys.
 */
class DatabasePassphraseProvider(
    context: Context,
    private val protector: PassphraseProtector = AndroidKeystoreAesGcmProtector()
) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE
    )

    fun getOrCreatePassphrase(): ByteArray = synchronized(PROCESS_LOCK) {
        val encodedCiphertext = preferences.getString(KEY_CIPHERTEXT, null)
        val encodedIv = preferences.getString(KEY_IV, null)

        if (encodedCiphertext != null || encodedIv != null) {
            check(!encodedCiphertext.isNullOrBlank() && !encodedIv.isNullOrBlank()) {
                "Database key metadata is incomplete."
            }
            val ciphertext = decode(encodedCiphertext)
            val iv = decode(encodedIv)
            check(ciphertext.isNotEmpty() && iv.size == GCM_IV_LENGTH_BYTES) {
                "Database key metadata is invalid."
            }
            val unwrapped = protector.decrypt(ProtectedPassphrase(ciphertext, iv))
            if (unwrapped.size != PASSPHRASE_LENGTH_BYTES) {
                // The returned plaintext is sensitive even when malformed.
                unwrapped.fill(0)
                throw IllegalStateException("Unwrapped database passphrase has an invalid length.")
            }
            return unwrapped
        }

        check(!protector.hasWrappingKey()) {
            "Database wrapping key exists but its metadata is missing."
        }

        val passphrase = ByteArray(PASSPHRASE_LENGTH_BYTES).also(random::nextBytes)
        try {
            val protected = protector.encrypt(passphrase)
            check(protected.iv.size == GCM_IV_LENGTH_BYTES && protected.ciphertext.isNotEmpty()) {
                "Passphrase protector returned invalid encrypted metadata."
            }
            val saved = preferences.edit()
                .putString(KEY_CIPHERTEXT, Base64.encodeToString(protected.ciphertext, Base64.NO_WRAP))
                .putString(KEY_IV, Base64.encodeToString(protected.iv, Base64.NO_WRAP))
                .commit()
            check(saved) { "Unable to persist wrapped database passphrase." }
            return passphrase.copyOf()
        } finally {
            passphrase.fill(0)
        }
    }

    private fun decode(value: String): ByteArray = try {
        Base64.decode(value, Base64.NO_WRAP)
    } catch (error: IllegalArgumentException) {
        throw IllegalStateException("Database key metadata is not valid Base64.", error)
    }

    companion object {
        private const val PREFERENCES_NAME = "atlas_database_key"
        private const val KEY_CIPHERTEXT = "wrapped_passphrase"
        private const val KEY_IV = "gcm_iv"
        private const val PASSPHRASE_LENGTH_BYTES = 32
        private const val GCM_IV_LENGTH_BYTES = 12
        private val random = SecureRandom()
        // Shared across provider instances in this process; instance-level locking is insufficient.
        private val PROCESS_LOCK = Any()
    }
}
