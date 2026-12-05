package org.atlas.prototype.domain.execution

import org.junit.Assert.*
import org.junit.Test

class ExecutionTimerRegistryTest {
    private class FakeScheduler : ExecutionTimerScheduler {
        data class Task(
            val delayMillis: Long,
            val action: () -> Unit,
            var cancelled: Boolean = false
        )

        val tasks = mutableListOf<Task>()

        override fun schedule(
            delayMillis: Long,
            task: () -> Unit
        ): ExecutionTimerCancellation {
            val scheduled = Task(delayMillis, task)
            tasks += scheduled
            return ExecutionTimerCancellation { scheduled.cancelled = true }
        }

        fun fire(task: Task) {
            if (!task.cancelled) task.action()
        }
    }

    @Test
    fun twoExecutionTimersRemainActiveAndFireIndependently() {
        val scheduler = FakeScheduler()
        val registry = ExecutionTimerRegistry(scheduler)
        val timedOut = mutableListOf<String>()

        registry.schedule("execution-a", 1_000L) { timedOut += it }
        registry.schedule("execution-b", 2_000L) { timedOut += it }

        assertEquals(setOf("execution-a", "execution-b"), registry.activeExecutionIds())
        scheduler.fire(scheduler.tasks[1])
        assertEquals(listOf("execution-b"), timedOut)
        assertEquals(setOf("execution-a"), registry.activeExecutionIds())
        scheduler.fire(scheduler.tasks[0])
        assertEquals(listOf("execution-b", "execution-a"), timedOut)
        assertTrue(registry.activeExecutionIds().isEmpty())
    }

    @Test
    fun cancellingOneExecutionDoesNotCancelAnotherTimer() {
        val scheduler = FakeScheduler()
        val registry = ExecutionTimerRegistry(scheduler)
        val timedOut = mutableListOf<String>()

        registry.schedule("execution-a", 1_000L) { timedOut += it }
        registry.schedule("execution-b", 1_000L) { timedOut += it }

        assertTrue(registry.cancel("execution-a"))
        assertFalse(registry.cancel("execution-a"))
        assertTrue(scheduler.tasks[0].cancelled)
        assertFalse(scheduler.tasks[1].cancelled)

        scheduler.fire(scheduler.tasks[0])
        scheduler.fire(scheduler.tasks[1])
        assertEquals(listOf("execution-b"), timedOut)
    }

    @Test
    fun replacingTimerForSameExecutionDoesNotAffectOtherExecution() {
        val scheduler = FakeScheduler()
        val registry = ExecutionTimerRegistry(scheduler)
        val timedOut = mutableListOf<String>()

        registry.schedule("execution-a", 1_000L) { timedOut += "old-$it" }
        registry.schedule("execution-b", 1_000L) { timedOut += "other-$it" }
        registry.schedule("execution-a", 2_000L) { timedOut += "new-$it" }

        assertTrue(scheduler.tasks[0].cancelled)
        assertFalse(scheduler.tasks[1].cancelled)
        scheduler.tasks[0].action()
        scheduler.fire(scheduler.tasks[1])
        scheduler.fire(scheduler.tasks[2])

        assertEquals(listOf("other-execution-b", "new-execution-a"), timedOut)
        assertTrue(registry.activeExecutionIds().isEmpty())
    }

    @Test
    fun cancelAllClearsEveryTimer() {
        val scheduler = FakeScheduler()
        val registry = ExecutionTimerRegistry(scheduler)
        registry.schedule("a", 1L) {}
        registry.schedule("b", 1L) {}

        registry.cancelAll()

        assertTrue(registry.activeExecutionIds().isEmpty())
        assertTrue(scheduler.tasks.all { it.cancelled })
    }
}
