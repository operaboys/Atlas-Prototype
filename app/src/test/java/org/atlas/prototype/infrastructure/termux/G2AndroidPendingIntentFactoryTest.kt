package org.atlas.prototype.infrastructure.termux

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class G2AndroidPendingIntentFactoryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun command(
        phase: String = G2TermuxProtocol.PARENT_PREFLIGHT,
        resultId: String = "result-preflight-0001"
    ) = G2TermuxCommand(
        executionId = "g2-execution-0001",
        phase = phase,
        resultDirectoryId = resultId,
        resultDirectoryPath = G2TermuxProtocol.RESULTS_ROOT_PATH + "/" + resultId,
        callbackAction = G2TermuxProtocol.CALLBACK_ACTION,
        executable = G2TermuxProtocol.TERMUX_BASH,
        arguments = emptyList(),
        workingDirectory = G2TermuxProtocol.FIXTURE_PARENT_PATH
    )

    @Test
    fun callbackIntentIsExplicitAndCarriesTheFullImmutableIdentityTuple() {
        val factory = AndroidG2ResultPendingIntentFactory(context)
        val intent = requireNotNull(factory.buildCallbackIntent(command()))

        assertEquals(G2TermuxProtocol.CALLBACK_ACTION, intent.action)
        assertEquals(context.packageName, intent.component?.packageName)
        assertEquals(G2AndroidTermuxResultReceiver::class.java.name, intent.component?.className)
        assertEquals("g2-execution-0001", intent.getStringExtra(G2AndroidCallbackExtras.EXECUTION_ID))
        assertEquals(G2TermuxProtocol.PARENT_PREFLIGHT, intent.getStringExtra(G2AndroidCallbackExtras.PHASE))
        assertEquals("result-preflight-0001", intent.getStringExtra(G2AndroidCallbackExtras.RESULT_DIRECTORY_ID))
        assertEquals("atlas-g2", intent.data?.scheme)
        assertTrue(intent.data.toString().contains("g2-execution-0001"))
        assertTrue(intent.data.toString().contains("result-preflight-0001"))
    }

    @Test
    fun pendingIntentsAreMutableOneShotAndUniquePerPhaseTuple() {
        val factory = AndroidG2ResultPendingIntentFactory(context)
        val first = requireNotNull(factory.create(command()))
        val second = requireNotNull(factory.create(command(
            phase = G2TermuxProtocol.CREATE,
            resultId = "result-create-0001"
        )))

        assertFalse(first.isImmutable)
        assertFalse(second.isImmutable)
        assertNotEquals(first, second)
        assertEquals(
            PendingIntentFlags.EXPECTED,
            factory.pendingIntentFlags()
        )
    }

    @Test
    fun unsupportedPhaseOrMalformedIdentityIsRejected() {
        val factory = AndroidG2ResultPendingIntentFactory(context)
        assertNull(factory.buildCallbackIntent(command(phase = "OTHER")))
        assertNull(factory.buildCallbackIntent(command(resultId = "../escape")))
    }

    private object PendingIntentFlags {
        const val EXPECTED =
            android.app.PendingIntent.FLAG_CANCEL_CURRENT or
                android.app.PendingIntent.FLAG_ONE_SHOT or
                android.app.PendingIntent.FLAG_MUTABLE
    }
}
