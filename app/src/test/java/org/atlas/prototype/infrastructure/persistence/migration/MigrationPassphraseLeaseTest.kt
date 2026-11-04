package org.atlas.prototype.infrastructure.persistence.migration

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test

class MigrationPassphraseLeaseTest {

    @Test
    fun exposesTheExactOriginalArrayWithoutCopying() {
        val original = ByteArray(32) { (it + 1).toByte() }
        val lease = MigrationPassphraseLease(original)

        assertSame(original, lease.bytes)
        assertSame(original, lease.bytes)
        assertEquals(32, lease.bytes.size)

        lease.close()
    }

    @Test
    fun closeZeroesTheOriginalArray() {
        val original = ByteArray(32) { 0x5A.toByte() }
        val lease = MigrationPassphraseLease(original)

        lease.close()

        assertArrayEquals(ByteArray(32), original)
    }

    @Test
    fun closeIsIdempotent() {
        val original = ByteArray(32) { 0x33.toByte() }
        val lease = MigrationPassphraseLease(original)

        lease.close()
        lease.close()

        assertArrayEquals(ByteArray(32), original)
    }

    @Test
    fun accessAfterCloseIsRejected() {
        val lease = MigrationPassphraseLease(ByteArray(32) { 1 })

        lease.close()
        try {
            lease.bytes
            fail("A closed lease must not expose the passphrase.")
        } catch (_: IllegalStateException) {
            // Expected.
        }
    }

    @Test
    fun invalidLengthIsRejectedAndSuppliedBufferIsZeroed() {
        val malformed = byteArrayOf(1, 2, 3)

        try {
            MigrationPassphraseLease(malformed)
            fail("A passphrase with an invalid length must be rejected.")
        } catch (_: IllegalArgumentException) {
            // Expected.
        }

        assertArrayEquals(ByteArray(3), malformed)
    }
}
