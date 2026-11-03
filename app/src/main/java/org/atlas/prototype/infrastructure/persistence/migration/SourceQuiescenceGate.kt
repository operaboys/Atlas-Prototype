package org.atlas.prototype.infrastructure.persistence.migration

import java.util.IdentityHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock

/**
 * Fair admission barrier for database-source access.
 *
 * Normal source operations must hold an access lease for the complete lifetime of every
 * Room/SQLite operation they perform. Migration must hold the exclusive quiescence lease
 * before inspecting or snapshotting source files. This class deliberately knows nothing
 * about Room, SQLite, files, Android, or database lifecycle.
 *
 * Leases are transferable and idempotent. Nested acquisition on the same thread is rejected
 * to avoid self-deadlock when an exclusive waiter has closed admission to new readers.
 */
interface SourceQuiescenceGate {
    fun acquireAccess(timeoutMillis: Long): SourceDatabaseAccessLease
    fun acquire(timeoutMillis: Long): SourceQuiescenceLease
}

interface SourceDatabaseAccessLease : AutoCloseable

interface SourceQuiescenceLease : AutoCloseable

enum class SourceQuiescenceFailureCode {
    TIMEOUT,
    INTERRUPTED,
    REENTRANT_ACQUISITION
}

class SourceQuiescenceException(
    val code: SourceQuiescenceFailureCode
) : Exception("Source quiescence acquisition failed: $code")

/**
 * A writer-preferring, fair shared/exclusive barrier.
 *
 * Once an exclusive acquisition is queued, later readers wait behind it. Existing readers
 * may finish; the exclusive lease is granted only after they have all released their leases.
 * A single timeout budget covers both lock admission and condition waiting.
 */
class FairSourceQuiescenceGate : SourceQuiescenceGate {
    private val lock = ReentrantLock(true)
    private val changed: Condition = lock.newCondition()
    private var activeReaders = 0
    private val readersByThread = IdentityHashMap<Thread, Int>()
    private var waitingWriters = 0
    private var writerActive = false
    private var writerOwner: Thread? = null

    override fun acquireAccess(timeoutMillis: Long): SourceDatabaseAccessLease {
        val budget = timeoutBudget(timeoutMillis)
        lockForBudget(budget)
        try {
            rejectReentrantAcquisition()
            while (writerActive || waitingWriters > 0) {
                awaitChange(budget)
            }
            val owner = Thread.currentThread()
            activeReaders += 1
            readersByThread[owner] = (readersByThread[owner] ?: 0) + 1
            return IdempotentLease { releaseReader(owner) }
        } finally {
            lock.unlock()
        }
    }

    override fun acquire(timeoutMillis: Long): SourceQuiescenceLease {
        val budget = timeoutBudget(timeoutMillis)
        lockForBudget(budget)
        var registeredWaiter = false
        var ownershipTransferred = false
        try {
            rejectReentrantAcquisition()
            waitingWriters += 1
            registeredWaiter = true
            changed.signalAll()

            while (writerActive || activeReaders > 0) {
                awaitChange(budget)
            }

            writerActive = true
            writerOwner = Thread.currentThread()
            ownershipTransferred = true
            return IdempotentLease { releaseWriter() }
        } finally {
            if (registeredWaiter) {
                waitingWriters -= 1
                changed.signalAll()
            }
            // A successful lease owns the writer state until its close callback runs.
            if (!ownershipTransferred) {
                // No writer state was transferred; all waiter bookkeeping is complete.
            }
            lock.unlock()
        }
    }

    private fun rejectReentrantAcquisition() {
        val current = Thread.currentThread()
        if (writerOwner === current || readersByThread.containsKey(current)) {
            throw SourceQuiescenceException(
                SourceQuiescenceFailureCode.REENTRANT_ACQUISITION
            )
        }
    }

    private fun lockForBudget(budget: TimeoutBudget) {
        try {
            if (!lock.tryLock(budget.remainingNanos(), TimeUnit.NANOSECONDS)) {
                throw SourceQuiescenceException(SourceQuiescenceFailureCode.TIMEOUT)
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw SourceQuiescenceException(SourceQuiescenceFailureCode.INTERRUPTED)
        }
    }

    private fun awaitChange(budget: TimeoutBudget) {
        val remaining = budget.remainingNanos()
        if (remaining <= 0L) {
            throw SourceQuiescenceException(SourceQuiescenceFailureCode.TIMEOUT)
        }
        try {
            changed.awaitNanos(remaining)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw SourceQuiescenceException(SourceQuiescenceFailureCode.INTERRUPTED)
        }
    }

    private fun releaseReader(owner: Thread) {
        lock.lock()
        try {
            val count = readersByThread[owner]
                ?: error("Source access lease released more than once")
            if (count == 1) readersByThread.remove(owner) else readersByThread[owner] = count - 1
            activeReaders -= 1
            check(activeReaders >= 0) { "Negative active source-reader count" }
            if (activeReaders == 0) changed.signalAll()
        } finally {
            lock.unlock()
        }
    }

    private fun releaseWriter() {
        lock.lock()
        try {
            check(writerActive) { "Source quiescence lease released more than once" }
            writerActive = false
            writerOwner = null
            changed.signalAll()
        } finally {
            lock.unlock()
        }
    }

    private class TimeoutBudget(timeoutMillis: Long) {
        private val startedAt = System.nanoTime()
        private val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis)

        fun remainingNanos(): Long =
            (timeoutNanos - (System.nanoTime() - startedAt)).coerceAtLeast(0L)
    }

    private fun timeoutBudget(timeoutMillis: Long): TimeoutBudget {
        require(timeoutMillis >= 0L) { "timeoutMillis must not be negative" }
        return TimeoutBudget(timeoutMillis)
    }

    private class IdempotentLease(
        private val release: () -> Unit
    ) : SourceDatabaseAccessLease, SourceQuiescenceLease {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (closed.compareAndSet(false, true)) release()
        }
    }
}
