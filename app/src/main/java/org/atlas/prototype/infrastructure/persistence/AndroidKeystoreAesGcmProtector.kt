package org.atlas.prototype.infrastructure.persistence

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Wraps the database passphrase with an AES-256-GCM key held by Android Keystore.
 * The key is non-exportable; only authenticated ciphertext and its IV leave Keystore.
 */
class AndroidKeystoreAesGcmProtector : PassphraseProtector {
    override fun hasWrappingKey(): Boolean = getExistingKey() != null

    override fun encrypt(passphrase: ByteArray): ProtectedPassphrase {
        require(passphrase.isNotEmpty()) { "Passphrase must not be empty." }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val ciphertext = cipher.doFinal(passphrase)
        return ProtectedPassphrase(ciphertext, cipher.iv)
    }

    override fun decrypt(protected: ProtectedPassphrase): ByteArray {
        require(protected.iv.size == GCM_IV_LENGTH_BYTES) { "Invalid AES-GCM IV." }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            getExistingKey() ?: throw IllegalStateException("Database wrapping key is missing."),
            GCMParameterSpec(GCM_TAG_LENGTH_BITS, protected.iv)
        )
        return try {
            cipher.doFinal(protected.ciphertext)
        } catch (error: Exception) {
            throw IllegalStateException("Unable to authenticate wrapped database passphrase.", error)
        }
    }

    private fun getOrCreateKey(): SecretKey {
        getExistingKey()?.let { return it }
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setKeySize(KEY_SIZE_BITS)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private fun getExistingKey(): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "org.atlas.prototype.database.passphrase.v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_SIZE_BITS = 256
        private const val GCM_TAG_LENGTH_BITS = 128
        private const val GCM_IV_LENGTH_BYTES = 12
    }
}
