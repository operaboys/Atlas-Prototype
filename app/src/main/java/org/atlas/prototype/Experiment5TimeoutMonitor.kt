package org.atlas.prototype

import android.os.Handler
import android.os.Looper
import org.atlas.prototype.observability.producer.Experiment5Telemetry
import java.util.UUID

/**
 * Process-scoped timeout observation. The timer is not owned by an Activity,
 * so configuration changes detach only the UI observer, not the pending timer.
 * A process death still ends this in-memory timer; startup recovery remains the
 * separate mechanism for that case.
 */
internal object Experiment5TimeoutMonitor {
    private val handler = Handler(Looper.getMainLooper())
    private var pendingExecutionId: UUID? = null
    private var pendingRunnable: Runnable? = null
    private var timeoutObserver: ((UUID) -> Boolean)? = null
    private var timeoutRecorder: ((UUID, Long) -> Unit)? = null

    fun attach(observer: (UUID) -> Boolean) {
        attach(observer, null)
    }

    fun attach(
        observer: (UUID) -> Boolean,
        onTimeout: ((UUID, Long) -> Unit)?
    ) {
        timeoutObserver = observer
        timeoutRecorder = onTimeout
    }

    fun detach() {
        timeoutObserver = null
        timeoutRecorder = null
    }

    fun schedule(executionId: UUID, timeoutMs: Long) {
        cancelPending()
        pendingExecutionId = executionId
        val runnable = Runnable {
            if (pendingExecutionId != executionId) return@Runnable
            pendingExecutionId = null
            pendingRunnable = null
            val recovered = runCatching { timeoutObserver?.invoke(executionId) ?: false }
                .getOrDefault(false)
            if (!recovered) {
                val recorder = timeoutRecorder
                if (recorder != null) {
                    runCatching { recorder(executionId, timeoutMs) }
                } else {
                    Experiment5Telemetry.producer.timedOut(executionId, timeoutMs)
                }
            }
        }
        pendingRunnable = runnable
        handler.postDelayed(runnable, timeoutMs)
    }

    fun cancel(executionId: UUID) {
        if (pendingExecutionId == executionId) cancelPending()
    }

    internal fun hasPendingExecution(executionId: UUID): Boolean =
        pendingExecutionId == executionId

    internal fun pendingExecutionId(): UUID? = pendingExecutionId

    internal fun cancelPending() {
        pendingRunnable?.let(handler::removeCallbacks)
        pendingRunnable = null
        pendingExecutionId = null
    }
}
