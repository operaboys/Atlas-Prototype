package org.atlas.prototype.infrastructure.termux

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Process-local phase timeout. Process death is handled by the separate G2 startup recovery gate. */
class G2AndroidPhaseTimeoutController(
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "atlas-g2-timeouts").apply { isDaemon = true }
    }
) : G2PhaseTimeoutScheduler, AutoCloseable {

    private data class Key(val executionId: String, val phase: String)

    private val lock = Any()
    private val pending = mutableMapOf<Key, ScheduledFuture<*>>()

    init {
        require(timeoutMillis > 0) { "Timeout must be positive." }
    }

    override fun arm(executionId: String, phase: String, onTimeout: () -> Unit): Boolean {
        if (executionId.isBlank() || phase !in ALLOWED_PHASES) return false
        val key = Key(executionId, phase)
        synchronized(lock) {
            if (pending.containsKey(key)) return false
            val future = runCatching {
                scheduler.schedule({
                    val shouldFire = synchronized(lock) { pending.remove(key) != null }
                    if (shouldFire) runCatching(onTimeout)
                }, timeoutMillis, TimeUnit.MILLISECONDS)
            }.getOrNull() ?: return false
            pending[key] = future
            return true
        }
    }

    override fun cancel(executionId: String, phase: String) {
        val future = synchronized(lock) { pending.remove(Key(executionId, phase)) }
        future?.cancel(false)
    }

    override fun close() {
        val futures = synchronized(lock) {
            pending.values.toList().also { pending.clear() }
        }
        futures.forEach { it.cancel(false) }
        scheduler.shutdownNow()
    }

    private companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 120_000L
        val ALLOWED_PHASES = setOf(
            G2TermuxProtocol.PARENT_PREFLIGHT,
            G2TermuxProtocol.CREATE,
            G2TermuxProtocol.VERIFY
        )
    }
}
