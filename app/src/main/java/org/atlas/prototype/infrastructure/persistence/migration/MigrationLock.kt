package org.atlas.prototype.infrastructure.persistence.migration

import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

enum class MigrationLockFailureCode {
    LOCK_UNAVAILABLE,
    IO_FAILURE
}

class MigrationLockException(
    val code: MigrationLockFailureCode,
    message: String,
    cause: Throwable? = null
) : IllegalStateException(message, cause)

interface MigrationLock {
    fun acquire(runId: String, timeoutMillis: Long): MigrationLockLease
}

interface MigrationLockLease : AutoCloseable {
    val runId: String
    override fun close()
}

/**
 * Standalone exclusive lock. The parent directory must already exist and be app-private.
 * The lock file is intentionally persistent: kernel lock ownership, not file existence,
 * determines whether another migration is active.
 */
class FileSystemMigrationLock(private val lockFile: File) : MigrationLock {
    override fun acquire(runId: String, timeoutMillis: Long): MigrationLockLease {
        require(RUN_ID_PATTERN.matches(runId)) { "Invalid migration run ID" }
        require(timeoutMillis >= 0) { "Lock timeout must not be negative" }

        val canonicalFile = lockFile.canonicalFile
        val parent = canonicalFile.parentFile
        require(parent != null && parent.isDirectory) {
            "Lock parent directory must already exist"
        }
        require(!Files.isSymbolicLink(lockFile.toPath())) { "Lock file must not be a symlink" }
        require(!canonicalFile.exists() || canonicalFile.isFile) {
            "Lock path must be a regular file"
        }

        val key = canonicalFile.path
        val processLock = ProcessLocks.forPath(key)
        val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val startedAt = System.nanoTime()
        val processAcquired = try {
            processLock.tryLock(timeoutNanos, TimeUnit.NANOSECONDS)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw MigrationLockException(
                MigrationLockFailureCode.LOCK_UNAVAILABLE,
                "Interrupted while waiting for migration ownership",
                interrupted
            )
        }
        if (!processAcquired) unavailable()

        var channel: FileChannel? = null
        var osLock: FileLock? = null
        try {
            channel = FileChannel.open(
                canonicalFile.toPath(),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE
            )
            while (true) {
                try {
                    osLock = channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    osLock = null
                }
                if (osLock != null) {
                    return Lease(runId, processLock, channel, osLock)
                }

                val elapsed = System.nanoTime() - startedAt
                val remaining = timeoutNanos - elapsed
                if (remaining <= 0L) unavailable()
                TimeUnit.NANOSECONDS.sleep(minOf(RETRY_NANOS, remaining))
            }
        } catch (failure: MigrationLockException) {
            runCatching { osLock?.release() }
            runCatching { channel?.close() }
            processLock.unlock()
            throw failure
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            runCatching { osLock?.release() }
            runCatching { channel?.close() }
            processLock.unlock()
            throw MigrationLockException(
                MigrationLockFailureCode.LOCK_UNAVAILABLE,
                "Interrupted while waiting for OS migration lock",
                interrupted
            )
        } catch (failure: Exception) {
            runCatching { osLock?.release() }
            runCatching { channel?.close() }
            processLock.unlock()
            throw MigrationLockException(
                MigrationLockFailureCode.IO_FAILURE,
                "Unable to acquire migration lock",
                failure
            )
        }
    }

    private class Lease(
        override val runId: String,
        private val processLock: ReentrantLock,
        private val channel: FileChannel,
        private val osLock: FileLock
    ) : MigrationLockLease {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return

            var failure: IOException? = null
            try {
                osLock.release()
            } catch (error: IOException) {
                failure = error
            }
            try {
                channel.close()
            } catch (error: IOException) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            } finally {
                processLock.unlock()
            }
            failure?.let {
                throw MigrationLockException(
                    MigrationLockFailureCode.IO_FAILURE,
                    "Unable to release migration lock cleanly",
                    it
                )
            }
        }
    }

    private fun unavailable(): Nothing = throw MigrationLockException(
        MigrationLockFailureCode.LOCK_UNAVAILABLE,
        "Migration lock is already owned"
    )

    private companion object {
        const val RETRY_NANOS = 10_000_000L
        val RUN_ID_PATTERN = Regex("^[A-Za-z0-9._-]{1,80}$")
    }
}

private object ProcessLocks {
    private val locks = java.util.concurrent.ConcurrentHashMap<String, ReentrantLock>()

    fun forPath(path: String): ReentrantLock =
        locks.computeIfAbsent(path) { ReentrantLock() }
}
