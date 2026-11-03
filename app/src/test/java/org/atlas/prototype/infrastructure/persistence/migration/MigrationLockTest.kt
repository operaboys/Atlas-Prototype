package org.atlas.prototype.infrastructure.persistence.migration

import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MigrationLockTest {
    private fun lockFile(): File {
        val directory = Files.createTempDirectory("atlas-migration-lock").toFile()
        return File(directory, "migration.lock")
    }

    @Test
    fun persistentStaleLockFileDoesNotPreventAcquisition() {
        val file = lockFile()
        file.writeText("stale marker from an earlier process")

        val lease = FileSystemMigrationLock(file).acquire("run-001", 100)
        assertEquals("run-001", lease.runId)
        lease.close()
        file.parentFile?.deleteRecursively()
    }

    @Test
    fun separateLockInstancesCannotOwnTheSameFileConcurrently() {
        val file = lockFile()
        val first = FileSystemMigrationLock(file).acquire("run-first", 100)
        try {
            val second = FileSystemMigrationLock(file)
            val failure = try {
                second.acquire("run-second", 40)
                null
            } catch (error: MigrationLockException) {
                error
            }
            assertEquals(MigrationLockFailureCode.LOCK_UNAVAILABLE, failure?.code)
        } finally {
            first.close()
            file.parentFile?.deleteRecursively()
        }
    }

    @Test
    fun differentThreadContendingForLeaseGetsBoundedFailure() {
        val file = lockFile()
        val first = FileSystemMigrationLock(file).acquire("run-main", 100)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<MigrationLockFailureCode> {
                try {
                    FileSystemMigrationLock(file).acquire("run-worker", 60).close()
                    error("Expected lock contention")
                } catch (failure: MigrationLockException) {
                    failure.code
                }
            }.get(2, TimeUnit.SECONDS)
            assertEquals(MigrationLockFailureCode.LOCK_UNAVAILABLE, result)
        } finally {
            first.close()
            executor.shutdownNow()
            file.parentFile?.deleteRecursively()
        }
    }

    @Test
    fun doubleCloseIsIdempotentAndAllowsSubsequentAcquisition() {
        val file = lockFile()
        val lock = FileSystemMigrationLock(file)
        val lease = lock.acquire("run-close", 100)

        lease.close()
        lease.close()

        val next = lock.acquire("run-next", 100)
        assertEquals("run-next", next.runId)
        next.close()
        file.parentFile?.deleteRecursively()
    }

    @Test
    fun failedContenderDoesNotLeaveProcessMutexHeld() {
        val file = lockFile()
        val lock = FileSystemMigrationLock(file)
        val first = lock.acquire("run-held", 100)
        try {
            try {
                lock.acquire("run-timeout", 20)
                error("Expected timeout")
            } catch (failure: MigrationLockException) {
                assertEquals(MigrationLockFailureCode.LOCK_UNAVAILABLE, failure.code)
            }
        } finally {
            first.close()
        }

        val recovered = lock.acquire("run-recovered", 100)
        assertEquals("run-recovered", recovered.runId)
        recovered.close()
        file.parentFile?.deleteRecursively()
    }

    @Test
    fun leaseCanBeClosedByAnotherThread() {
        val file = lockFile()
        val lease = FileSystemMigrationLock(file).acquire("run-transfer", 100)
        val executor = Executors.newSingleThreadExecutor()
        try {
            executor.submit { lease.close() }.get(2, TimeUnit.SECONDS)
            val next = FileSystemMigrationLock(file).acquire("run-after-transfer", 100)
            assertEquals("run-after-transfer", next.runId)
            next.close()
        } finally {
            executor.shutdownNow()
            file.parentFile?.deleteRecursively()
        }
    }

    @Test
    fun invalidRunIdAndNegativeTimeoutAreRejectedBeforeAcquisition() {
        val file = lockFile()
        val lock = FileSystemMigrationLock(file)

        val invalidIdRejected = runCatching { lock.acquire("../unsafe", 10) }.isFailure
        val negativeTimeoutRejected = runCatching { lock.acquire("run-valid", -1) }.isFailure

        assertTrue(invalidIdRejected)
        assertTrue(negativeTimeoutRejected)
        assertFalse(file.exists())
        file.parentFile?.deleteRecursively()
    }
}
