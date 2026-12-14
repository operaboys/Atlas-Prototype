package org.atlas.prototype.infrastructure.termux

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class G2AndroidPhaseTimeoutControllerTest {
    @Test
    fun timeoutFiresForItsExecutionAndPhase() {
        val controller = G2AndroidPhaseTimeoutController(timeoutMillis = 40)
        val fired = CountDownLatch(1)
        try {
            assertTrue(controller.arm("g2-execution-0001", G2TermuxProtocol.CREATE) { fired.countDown() })
            assertTrue(fired.await(2, TimeUnit.SECONDS))
        } finally {
            controller.close()
        }
    }

    @Test
    fun acceptedCallbackCancellationPreventsTimeout() {
        val controller = G2AndroidPhaseTimeoutController(timeoutMillis = 150)
        val fired = CountDownLatch(1)
        try {
            assertTrue(controller.arm("g2-execution-0001", G2TermuxProtocol.CREATE) { fired.countDown() })
            controller.cancel("g2-execution-0001", G2TermuxProtocol.CREATE)
            assertFalse(fired.await(300, TimeUnit.MILLISECONDS))
        } finally {
            controller.close()
        }
    }

    @Test
    fun duplicateArmIsRejectedAndPhasesRemainIndependent() {
        val controller = G2AndroidPhaseTimeoutController(timeoutMillis = 80)
        val createFired = CountDownLatch(1)
        val verifyFired = CountDownLatch(1)
        try {
            assertTrue(controller.arm("g2-execution-0001", G2TermuxProtocol.CREATE) { createFired.countDown() })
            assertFalse(controller.arm("g2-execution-0001", G2TermuxProtocol.CREATE) { fail("Duplicate timer fired.") })
            assertTrue(controller.arm("g2-execution-0001", G2TermuxProtocol.VERIFY) { verifyFired.countDown() })
            controller.cancel("g2-execution-0001", G2TermuxProtocol.CREATE)
            assertTrue(verifyFired.await(2, TimeUnit.SECONDS))
            assertEquals(1L, createFired.count)
        } finally {
            controller.close()
        }
    }
}
