package org.atlas.prototype.infrastructure.termux

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class G2AndroidTermuxResultReceiverTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun receiverForwardsTheActionAndCompletePersistedCorrelationTuple() {
        val oldFactory = G2AndroidCallbackReceiverRegistry.dispatcherFactory
        val oldExecutor = G2AndroidCallbackReceiverRegistry.executor
        var received: G2TermuxCallbackEnvelope? = null
        var completed = false

        G2AndroidCallbackReceiverRegistry.dispatcherFactory = {
            G2AndroidCallbackDispatcher { callback ->
                received = callback
                G2CallbackDisposition.REJECTED_CORRELATION
            }
        }
        G2AndroidCallbackReceiverRegistry.executor = Executor { it.run() }

        try {
            val intent = Intent(G2TermuxProtocol.CALLBACK_ACTION)
                .putExtra(G2AndroidCallbackExtras.EXECUTION_ID, "g2-execution-0001")
                .putExtra(G2AndroidCallbackExtras.PHASE, G2TermuxProtocol.CREATE)
                .putExtra(G2AndroidCallbackExtras.RESULT_DIRECTORY_ID, "result-create-0001")

            G2AndroidTermuxResultReceiver().enqueue(context, intent) { completed = true }

            assertEquals(G2TermuxProtocol.CALLBACK_ACTION, received?.action)
            assertEquals("g2-execution-0001", received?.executionId)
            assertEquals(G2TermuxProtocol.CREATE, received?.phase)
            assertEquals("result-create-0001", received?.resultDirectoryId)
            assertTrue(completed)
        } finally {
            G2AndroidCallbackReceiverRegistry.dispatcherFactory = oldFactory
            G2AndroidCallbackReceiverRegistry.executor = oldExecutor
        }
    }

    @Test
    fun absentApplicationWiringFinishesWithoutOpeningAnyDatabase() {
        val oldFactory = G2AndroidCallbackReceiverRegistry.dispatcherFactory
        val oldExecutor = G2AndroidCallbackReceiverRegistry.executor
        var completed = false
        G2AndroidCallbackReceiverRegistry.dispatcherFactory = null
        G2AndroidCallbackReceiverRegistry.executor = Executor { it.run() }

        try {
            G2AndroidTermuxResultReceiver().enqueue(
                context,
                Intent(G2TermuxProtocol.CALLBACK_ACTION)
            ) { completed = true }
            assertTrue(completed)
        } finally {
            G2AndroidCallbackReceiverRegistry.dispatcherFactory = oldFactory
            G2AndroidCallbackReceiverRegistry.executor = oldExecutor
        }
    }
}
