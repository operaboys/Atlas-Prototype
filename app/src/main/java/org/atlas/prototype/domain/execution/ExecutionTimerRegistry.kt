package org.atlas.prototype.domain.execution

fun interface ExecutionTimerCancellation {
    fun cancel()
}

/**
 * Scheduling port kept independent from Android Handler/Looper for deterministic tests.
 * Implementations must not retain work after the returned cancellation is invoked.
 */
fun interface ExecutionTimerScheduler {
    fun schedule(delayMillis: Long, task: () -> Unit): ExecutionTimerCancellation
}

/**
 * Process-local timeout registry keyed by execution ID.
 *
 * Replacing or cancelling one execution's timer never affects another execution. Timer
 * callbacks are invoked only if their token is still the current entry for that ID.
 */
class ExecutionTimerRegistry(
    private val scheduler: ExecutionTimerScheduler
) {
    private data class Entry(
        val token: Any,
        var cancellation: ExecutionTimerCancellation?
    )

    private val lock = Any()
    private val entries = mutableMapOf<String, Entry>()

    fun schedule(
        executionId: String,
        delayMillis: Long,
        onTimeout: (String) -> Unit
    ) {
        require(executionId.isNotBlank()) { "Execution ID must not be blank." }
        require(delayMillis > 0L) { "Timeout delay must be positive." }

        val token = Any()
        val previous = synchronized(lock) {
            entries.remove(executionId).also {
                entries[executionId] = Entry(token, null)
            }
        }
        previous?.cancellation?.cancel()

        val cancellation = try {
            scheduler.schedule(delayMillis) {
                val isCurrent = synchronized(lock) {
                    val current = entries[executionId]
                    if (current?.token === token) {
                        entries.remove(executionId)
                        true
                    } else {
                        false
                    }
                }
                if (isCurrent) onTimeout(executionId)
            }
        } catch (error: Throwable) {
            synchronized(lock) {
                if (entries[executionId]?.token === token) entries.remove(executionId)
            }
            throw error
        }

        val stillCurrent = synchronized(lock) {
            val current = entries[executionId]
            if (current?.token === token) {
                current.cancellation = cancellation
                true
            } else {
                false
            }
        }
        if (!stillCurrent) cancellation.cancel()
    }

    fun cancel(executionId: String): Boolean {
        val removed = synchronized(lock) { entries.remove(executionId) }
        removed?.cancellation?.cancel()
        return removed != null
    }

    fun cancelAll() {
        val removed = synchronized(lock) {
            entries.values.toList().also { entries.clear() }
        }
        removed.forEach { it.cancellation?.cancel() }
    }

    fun activeExecutionIds(): Set<String> =
        synchronized(lock) { entries.keys.toSet() }
}
