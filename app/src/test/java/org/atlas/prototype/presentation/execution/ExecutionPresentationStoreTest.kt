package org.atlas.prototype.presentation.execution

import org.junit.Assert.*
import org.junit.Test

class ExecutionPresentationStoreTest {
    @Test
    fun reverseCallbackOrderUpdatesOnlyTheMatchingExecution() {
        val store = ExecutionPresentationStore()
        store.apply(ExecutionPresentationEvent.Started("execution-a", "A started"))
        store.apply(ExecutionPresentationEvent.Started("execution-b", "B started"))

        store.apply(ExecutionPresentationEvent.CallbackReceived("execution-b", "B callback"))
        store.apply(ExecutionPresentationEvent.CallbackReceived("execution-a", "A callback"))

        assertEquals("A callback", store.get("execution-a")?.message)
        assertEquals("B callback", store.get("execution-b")?.message)
        assertEquals(
            listOf("execution-a", "execution-b"),
            store.snapshot().map { it.executionId }
        )
    }

    @Test
    fun lateLowerConfidenceTimeoutCannotDowngradeCallbackResult() {
        val store = ExecutionPresentationStore()
        store.apply(ExecutionPresentationEvent.CallbackReceived("execution-a", "callback"))
        val before = store.get("execution-a")

        val after = store.apply(ExecutionPresentationEvent.TimedOut("execution-a", "late timeout"))

        assertEquals(before, after)
        assertEquals(ExecutionPresentationStatus.CALLBACK_RECEIVED, after.status)
    }

    @Test
    fun recoveryResultHasHigherConfidenceThanCallback() {
        val store = ExecutionPresentationStore()
        store.apply(ExecutionPresentationEvent.CallbackReceived("execution-a", "callback"))
        val recovered = store.apply(
            ExecutionPresentationEvent.ResultRecovered("execution-a", "verified result file")
        )

        assertEquals(ExecutionPresentationStatus.RESULT_RECOVERED, recovered.status)
        assertEquals("verified result file", recovered.message)
    }

    @Test
    fun executionsRemainIndependentlyAddressable() {
        val store = ExecutionPresentationStore()
        store.apply(ExecutionPresentationEvent.Started("execution-a", "A"))
        store.apply(ExecutionPresentationEvent.Started("execution-b", "B"))

        assertEquals(2, store.snapshot().size)
        assertNull(store.get("missing"))
    }
}
