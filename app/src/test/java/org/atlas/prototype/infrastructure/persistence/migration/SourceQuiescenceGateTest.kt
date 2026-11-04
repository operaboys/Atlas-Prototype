package org.atlas.prototype.infrastructure.persistence.migration

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceQuiescenceGateTest {
    private fun failure(code: SourceQuiescenceFailureCode, action: () -> Unit) {
        val error = runCatching(action).exceptionOrNull()
        assertTrue(error is SourceQuiescenceException)
        assertEquals(code, (error as SourceQuiescenceException).code)
    }

    @Test fun exclusiveLeaseBlocksReadersUntilClosed() {
        val gate = FairSourceQuiescenceGate()
        val exclusive = gate.acquire(100)
        val readerStarted = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val blockedReader = executor.submit<SourceQuiescenceFailureCode> {
                readerStarted.countDown()
                try {
                    gate.acquireAccess(20).close()
                    error("Expected reader acquisition to time out while the writer is active")
                } catch (failure: SourceQuiescenceException) {
                    failure.code
                }
            }
            assertTrue(readerStarted.await(1, TimeUnit.SECONDS))
            assertEquals(
                SourceQuiescenceFailureCode.TIMEOUT,
                blockedReader.get(1, TimeUnit.SECONDS)
            )

            exclusive.close()
            executor.submit { gate.acquireAccess(100).close() }.get(1, TimeUnit.SECONDS)
        } finally {
            exclusive.close()
            executor.shutdownNow()
        }
    }

    @Test fun exclusiveWaitsForExistingReaderAndThenAcquires() {
        val gate = FairSourceQuiescenceGate()
        val reader = gate.acquireAccess(100)
        val entered = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val writer = executor.submit {
                entered.countDown()
                gate.acquire(1_000).close()
            }
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            reader.close()
            writer.get(2, TimeUnit.SECONDS)
        } finally {
            reader.close()
            executor.shutdownNow()
        }
    }

    @Test fun queuedWriterPreventsLaterReadersFromOvertaking() {
        val gate = FairSourceQuiescenceGate()
        val existingReader = gate.acquireAccess(100)
        val writerAcquired = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val writer = executor.submit {
                gate.acquire(2_000).use {
                    writerAcquired.countDown()
                    assertTrue(releaseWriter.await(2, TimeUnit.SECONDS))
                }
            }
            val probe = executor.submit<Boolean> {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
                while (System.nanoTime() < deadline) {
                    try {
                        gate.acquireAccess(20).close()
                    } catch (failure: SourceQuiescenceException) {
                        if (failure.code == SourceQuiescenceFailureCode.TIMEOUT) return@submit true
                    }
                }
                false
            }
            assertTrue("Writer did not close reader admission", probe.get(2, TimeUnit.SECONDS))
            assertEquals(1L, writerAcquired.count)
            existingReader.close()
            assertTrue(writerAcquired.await(1, TimeUnit.SECONDS))
            failure(SourceQuiescenceFailureCode.TIMEOUT) { gate.acquireAccess(30) }
            releaseWriter.countDown()
            writer.get(2, TimeUnit.SECONDS)
            gate.acquireAccess(100).close()
        } finally {
            existingReader.close()
            releaseWriter.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun timedOutWriterLeavesGateUsable() {
        val gate = FairSourceQuiescenceGate()
        val reader = gate.acquireAccess(100)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<SourceQuiescenceFailureCode> {
                try {
                    gate.acquire(30).close()
                    error("Expected timeout")
                } catch (failure: SourceQuiescenceException) {
                    failure.code
                }
            }
            assertEquals(SourceQuiescenceFailureCode.TIMEOUT, result.get(1, TimeUnit.SECONDS))
            reader.close()
            gate.acquire(100).close()
        } finally {
            reader.close()
            executor.shutdownNow()
        }
    }

    @Test fun nestedAcquisitionIsRejectedAndOuterLeaseRemainsValid() {
        val gate = FairSourceQuiescenceGate()
        val reader = gate.acquireAccess(100)
        try {
            failure(SourceQuiescenceFailureCode.REENTRANT_ACQUISITION) { gate.acquireAccess(100) }
            failure(SourceQuiescenceFailureCode.REENTRANT_ACQUISITION) { gate.acquire(100) }
        } finally {
            reader.close()
        }
        gate.acquire(100).close()
    }

    @Test fun leaseCanBeClosedTwiceFromAnotherThread() {
        val gate = FairSourceQuiescenceGate()
        val lease = gate.acquire(100)
        val executor = Executors.newSingleThreadExecutor()
        try {
            executor.submit { lease.close(); lease.close() }.get(1, TimeUnit.SECONDS)
            gate.acquireAccess(100).close()
        } finally {
            lease.close()
            executor.shutdownNow()
        }
    }

    @Test fun preInterruptedAcquisitionReportsInterruptionAndRestoresFlag() {
        val gate = FairSourceQuiescenceGate()
        Thread.currentThread().interrupt()
        try {
            failure(SourceQuiescenceFailureCode.INTERRUPTED) { gate.acquire(100) }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test fun negativeTimeoutIsRejected() {
        val gate = FairSourceQuiescenceGate()
        assertTrue(runCatching { gate.acquireAccess(-1) }.isFailure)
        assertTrue(runCatching { gate.acquire(-1) }.isFailure)
    }
    @Test fun interruptedWriterWaitingForReadersReleasesQueueAndRestoresInterruptFlag() {
        val gate = FairSourceQuiescenceGate()
        val existingReader = gate.acquireAccess(100)
        val writerStarted = CountDownLatch(1)
        val writerThread = java.util.concurrent.atomic.AtomicReference<Thread>()
        val executor = Executors.newFixedThreadPool(3)
        try {
            val writer = executor.submit<Pair<SourceQuiescenceFailureCode, Boolean>> {
                writerThread.set(Thread.currentThread())
                writerStarted.countDown()
                try {
                    gate.acquire(5_000).close()
                    error("Expected writer acquisition to be interrupted")
                } catch (failure: SourceQuiescenceException) {
                    failure.code to Thread.currentThread().isInterrupted
                }
            }
            assertTrue(writerStarted.await(1, TimeUnit.SECONDS))
            val admissionClosed = executor.submit<Boolean> {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
                while (System.nanoTime() < deadline) {
                    try {
                        gate.acquireAccess(20).close()
                    } catch (failure: SourceQuiescenceException) {
                        if (failure.code == SourceQuiescenceFailureCode.TIMEOUT) return@submit true
                    }
                }
                false
            }
            assertTrue("Writer did not close reader admission", admissionClosed.get(2, TimeUnit.SECONDS))
            writerThread.get()?.interrupt()
            val outcome = writer.get(2, TimeUnit.SECONDS)
            assertEquals(SourceQuiescenceFailureCode.INTERRUPTED, outcome.first)
            assertTrue("Interrupted status was not restored", outcome.second)
            executor.submit { gate.acquireAccess(100).close() }.get(1, TimeUnit.SECONDS)
        } finally {
            existingReader.close()
            writerThread.get()?.interrupt()
            executor.shutdownNow()
        }
    }

}
