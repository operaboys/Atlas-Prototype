package org.atlas.prototype.infrastructure.persistence.migration

import org.atlas.prototype.infrastructure.persistence.DatabasePassphraseProvider

/**
 * Owns the exact provider-returned 32-byte SQLCipher passphrase array for one migration run.
 *
 * The coordinator must close every SQLCipher/Room handle that may retain [bytes] before
 * calling [close]. Closing this lease zeroes that same array; it does not make outstanding
 * references safe to use after close.
 */
class MigrationPassphraseLease internal constructor(
    private val passphrase: ByteArray
) : AutoCloseable {

    private val lock = Any()
    private var closed = false

    init {
        if (passphrase.size != PASSPHRASE_LENGTH_BYTES) {
            passphrase.fill(0)
            throw IllegalArgumentException("Migration passphrase must contain exactly 32 bytes.")
        }
    }

    /**
     * Returns the original provider-owned array, without copying or changing its format.
     * Callers must not retain or use it beyond the lease lifetime.
     */
    val bytes: ByteArray
        get() = synchronized(lock) {
            check(!closed) { "Migration passphrase lease is closed." }
            passphrase
        }

    /**
     * Zeroes the original array. Idempotent; the coordinator owns the timing of this call.
     */
    override fun close() {
        synchronized(lock) {
            if (!closed) {
                passphrase.fill(0)
                closed = true
            }
        }
    }

    companion object {
        private const val PASSPHRASE_LENGTH_BYTES = 32

        /** Acquires and takes ownership of the exact array returned by the provider. */
        fun acquire(provider: DatabasePassphraseProvider): MigrationPassphraseLease =
            MigrationPassphraseLease(provider.getOrCreatePassphrase())
    }
}
