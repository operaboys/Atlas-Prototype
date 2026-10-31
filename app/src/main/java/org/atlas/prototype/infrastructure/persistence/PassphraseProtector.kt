package org.atlas.prototype.infrastructure.persistence

/** Ciphertext and nonce produced by an authenticated passphrase wrapper. */
data class ProtectedPassphrase(
    val ciphertext: ByteArray,
    val iv: ByteArray
)

/** Abstraction keeps passphrase lifecycle tests independent from Android Keystore. */
interface PassphraseProtector {
    fun encrypt(passphrase: ByteArray): ProtectedPassphrase
    fun decrypt(protected: ProtectedPassphrase): ByteArray
}
