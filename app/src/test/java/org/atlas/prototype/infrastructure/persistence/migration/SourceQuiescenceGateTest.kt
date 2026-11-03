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
        try {
            failure(SourceQuiescenceFailureCode.TIMEOUT) { gate.acquireAccess(20) }
        } finally {
            exclusive.close()
        }
        gate.acquireAccess(100).close()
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

    @Test fun negativeTimeoutIsRejected() {
        val gate = FairSourceQuiescenceGate()
        assertTrue(runCatching { gate.acquireAccess(-1) }.isFailure)
        assertTrue(runCatching { gate.acquire(-1) }.isFailure)
    }
}
