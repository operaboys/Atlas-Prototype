package org.atlas.prototype.infrastructure.persistence

import org.junit.Assert.assertEquals
import org.junit.Test

class ExecutionOutboxDeliveryWorkerTest {
    @Test
    fun retryDelayIsExponentialAndBounded() {
        assertEquals(30_000L, ExecutionOutboxDeliveryWorker.retryDelayMs(0))
        assertEquals(60_000L, ExecutionOutboxDeliveryWorker.retryDelayMs(1))
        assertEquals(120_000L, ExecutionOutboxDeliveryWorker.retryDelayMs(2))
        assertEquals(960_000L, ExecutionOutboxDeliveryWorker.retryDelayMs(5))
        assertEquals(960_000L, ExecutionOutboxDeliveryWorker.retryDelayMs(99))
        assertEquals(30_000L, ExecutionOutboxDeliveryWorker.retryDelayMs(-1))
    }
}
