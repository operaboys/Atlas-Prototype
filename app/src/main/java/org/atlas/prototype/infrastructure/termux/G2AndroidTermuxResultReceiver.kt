package org.atlas.prototype.infrastructure.termux

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.concurrent.Executor
import java.util.concurrent.Executors

fun interface G2AndroidCallbackDispatcher {
    fun dispatch(callback: G2TermuxCallbackEnvelope): G2CallbackDisposition
}

/**
 * C2-C installs the application-scoped factory. Keeping that wiring out of C2-B means the
 * manifest receiver is present and testable, but cannot open the G2 database by itself yet.
 */
object G2AndroidCallbackReceiverRegistry {
    @Volatile
    var dispatcherFactory: ((Context) -> G2AndroidCallbackDispatcher)? = null

    @Volatile
    var executor: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "atlas-g2-callback").apply { isDaemon = true }
    }
}

class G2AndroidTermuxResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        enqueue(context.applicationContext, intent) { pending.finish() }
    }

    internal fun enqueue(
        context: Context,
        intent: Intent,
        onComplete: () -> Unit
    ) {
        val factory = G2AndroidCallbackReceiverRegistry.dispatcherFactory
        if (factory == null) {
            onComplete()
            return
        }

        val callback = G2TermuxCallbackEnvelope(
            action = intent.action,
            executionId = intent.getStringExtra(G2AndroidCallbackExtras.EXECUTION_ID),
            phase = intent.getStringExtra(G2AndroidCallbackExtras.PHASE),
            resultDirectoryId = intent.getStringExtra(G2AndroidCallbackExtras.RESULT_DIRECTORY_ID)
        )

        try {
            G2AndroidCallbackReceiverRegistry.executor.execute {
                try {
                    factory(context)?.dispatch(callback)
                } catch (_: Exception) {
                    // The durable phase intent remains unresolved and will be UNKNOWN on recovery.
                } finally {
                    onComplete()
                }
            }
        } catch (_: Exception) {
            onComplete()
        }
    }
}
