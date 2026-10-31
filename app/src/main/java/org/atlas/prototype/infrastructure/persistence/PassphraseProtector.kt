package org.atlas.prototype.infrastructure.persistence

/** Ciphertext and nonce produced by an authenticated passphrase wrapper. */
data class ProtectedPassphrase(
    val ciphertext: ByteArray,
    val iv: ByteArray
)

/** Abstraction keeps passphrase lifecycle tests independent from Android Keystore. */
interface PassphraseProtector {
    /** True when a wrapping key already exists, even if its metadata was lost. */
    fun hasWrappingKey(): Boolean = false

    fun encrypt(passphrase: ByteArray): ProtectedPassphrase
    fun decrypt(protected: ProtectedPassphrase): ByteArray
}
