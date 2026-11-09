package org.atlas.prototype

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Android-boundary tests for synthetic Termux callback payloads.
 *
 * These tests exercise Android Intent/Bundle behavior under Robolectric only;
 * they do not start Termux, dispatch RUN_COMMAND, or touch the app database.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Experiment5TermuxResultReceiverTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @After
    fun clearResultObserver() {
        PrototypeResultStore.onResult = null
    }

    @Test
    fun callbackWithNoResultFieldsPublishesUnknownResultMessage() {
        val published = mutableListOf<String>()
        PrototypeResultStore.onResult = published::add
        val intent = callbackIntent(UUID.randomUUID())

        TermuxResultReceiver().onReceive(context, intent)

        assertEquals(1, published.size)
        assertTrue(published.single().contains("output fields were not recognized"))
    }

    @Test
    fun rootBundleFieldsPreserveOutputAndAuthoritativeExitCodeForPresentation() {
        val published = mutableListOf<String>()
        PrototypeResultStore.onResult = published::add
        val intent = callbackIntent(UUID.randomUUID())
            .putExtra("stdout", "Atlas synthetic callback")
            .putExtra("stderr", "synthetic warning")
            .putExtra("exitCode", 23)

        TermuxResultReceiver().onReceive(context, intent)

        val result = published.single()
        assertTrue(result.contains("Atlas synthetic callback"))
        assertTrue(result.contains("stderr:"))
        assertTrue(result.contains("synthetic warning"))
        assertTrue(result.contains("Exit code: 23"))
    }

    @Test
    fun nestedTermuxResultBundleIsParsed() {
        val published = mutableListOf<String>()
        PrototypeResultStore.onResult = published::add
        val nested = Bundle().apply {
            putString("com.termux.plugin_result_bundle_stdout", "Nested Atlas result")
            putInt("com.termux.plugin_result_bundle_exit_code", 0)
        }
        val intent = callbackIntent(UUID.randomUUID())
            .putExtra("com.termux.plugin_result_bundle", nested)

        TermuxResultReceiver().onReceive(context, intent)

        val result = published.single()
        assertTrue(result.contains("Nested Atlas result"))
        assertTrue(result.contains("Exit code: 0"))
    }

    @Test
    fun callbackWithoutValidExecutionIdDoesNotExposePayloadFields() {
        val published = mutableListOf<String>()
        PrototypeResultStore.onResult = published::add
        val intent = Intent()
            .putExtra("stdout", "must not be surfaced without execution identity")

        TermuxResultReceiver().onReceive(context, intent)

        assertEquals(1, published.size)
        assertTrue(published.single().contains("without a valid execution identifier"))
        assertTrue(!published.single().contains("must not be surfaced"))
    }

    private fun callbackIntent(executionId: UUID): Intent =
        Intent().putExtra("org.atlas.prototype.EXTRA_EXECUTION_ID", executionId.toString())
}
