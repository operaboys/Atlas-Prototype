package org.atlas.prototype.infrastructure.persistence

import org.atlas.prototype.observability.journal.JournalAppendResult
import org.atlas.prototype.observability.journal.JournalRejection
import org.junit.Assert.assertEquals
import org.junit.Test

class ExecutionOutboxDeliveryWorkerTest {
    @Test
    fun deliveryResultsMapToAckBlockOrRetryWithoutAmbiguity() {
        assertEquals(
            OutboxDeliveryDecision.Acknowledge,
            decideOutboxDelivery(JournalAppendResult.Appended(1L))
        )
        assertEquals(
            OutboxDeliveryDecision.Acknowledge,
            decideOutboxDelivery(JournalAppendResult.Duplicate(1L))
        )
        assertEquals(
            OutboxDeliveryDecision.Block("JOURNAL_IDENTITY_CONFLICT"),
            decideOutboxDelivery(JournalAppendResult.Conflict)
        )
        assertEquals(
            OutboxDeliveryDecision.Block("JOURNAL_REJECTED_INVALID_EVENT"),
            decideOutboxDelivery(JournalAppendResult.Rejected(JournalRejection.INVALID_EVENT))
        )
        assertEquals(
            OutboxDeliveryDecision.Retry,
            decideOutboxDelivery(JournalAppendResult.Failed)
        )
    }

    @Test
    fun retryDelayIsExponentialAndBounded() {
        assertEquals(30_000L, ExecutionOutboxDeliveryWorker.retryDelayMs(0))
        assertEquals(60_000L, ExecutionOutboxDeliveryWorker.retryDelayMs(1))
        assertEquals(120_000L, ExecutionOutboxDeliveryWorker.retryDelayMs(2))
        assertEquals(900_000L, ExecutionOutboxDeliveryWorker.retryDelayMs(5))
        assertEquals(900_000L, ExecutionOutboxDeliveryWorker.retryDelayMs(99))
        assertEquals(30_000L, ExecutionOutboxDeliveryWorker.retryDelayMs(-1))
    }
}
