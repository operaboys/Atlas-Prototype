package org.atlas.prototype

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.atlas.prototype.observability.producer.Experiment5Telemetry
import org.atlas.prototype.observability.producer.isTermuxExternalAppsPolicyRejection
import java.util.UUID

class TermuxResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val executionId = intent.getStringExtra("org.atlas.prototype.EXTRA_EXECUTION_ID")
            ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        if (executionId == null) {
            PrototypeResultStore.publish("Termux callback received without a valid execution identifier.")
            return
        }
        val app = context.applicationContext as? AtlasPrototypeApplication
        val root = intent.extras
        if (root == null) {
            if (app == null) {
                // Direct Robolectric invocation has no framework PendingResult.
                Experiment5Telemetry.producer.callbackReceived(executionId, false, null)
                Experiment5Telemetry.producer.executionFinished(executionId, null)
            } else {
                val pendingResult = goAsync()
                persistCallback(app, pendingResult, executionId, exitCode = null)
            }
            PrototypeResultStore.publish("Termux callback received without result data. Tap Copy debug log and share it for diagnosis.")
            return
        }

        val bundles = mutableListOf<Bundle>()
        bundles.add(root)
        for (key in root.keySet()) {
            val value = runCatching { root.get(key) }.getOrNull()
            if (value is Bundle) {
                bundles.add(value)
            }
        }

        fun findValue(vararg candidates: String): Any? {
            for (bundle in bundles) {
                for (candidate in candidates) {
                    val value = runCatching { bundle.get(candidate) }.getOrNull()
                    if (value != null) return value
                }
            }
            return null
        }

        fun findString(vararg candidates: String): String? {
            val value = findValue(*candidates)
            return value as? String
        }

        fun findInt(vararg candidates: String): Int? {
            val value = findValue(*candidates)
            return value as? Int
        }

        val stdout = findString("com.termux.plugin_result_bundle_stdout", "stdout")
        val stderr = findString("com.termux.plugin_result_bundle_stderr", "stderr")
        val errorMessage = findString("com.termux.plugin_result_bundle_errmsg", "errmsg", "error")
        val errorCodeValue = findValue("com.termux.plugin_result_bundle_err", "err")
        val termuxErrorCode = errorCodeValue as? Int
        val termuxPolicyRejected =
            isTermuxExternalAppsPolicyRejection(termuxErrorCode, errorMessage)
        val exitCode = findInt("com.termux.plugin_result_bundle_exit_code", "exitCode", "exit_code")

        val display = buildString {
            if (!stdout.isNullOrBlank()) append(stdout.trimEnd())
            if (!stderr.isNullOrBlank()) {
                if (isNotEmpty()) append("\n\n")
                append("stderr:\n").append(stderr.trimEnd())
            }
            if (exitCode != null) append("\n\nExit code: ").append(exitCode)

            // Termux's "err" field is not the same as its human-readable "errmsg".
            // Do not label a successful process as failed merely because "err" is nonzero.
            if (!errorMessage.isNullOrBlank()) {
                if (isNotEmpty()) append("\n\n")
                append("Termux message: ").append(errorMessage)
            } else if (exitCode != null && exitCode != 0 && errorCodeValue != null) {
                if (isNotEmpty()) append("\n\n")
                append("Termux error code: ").append(errorCodeValue)
            }

            if (isBlank()) {
                append("Termux callback received, but output fields were not recognized. Tap Copy debug log and share it for diagnosis.")
            }
            if (isNotEmpty()) append("\n")
            append("Outcome: ").append(
                if (termuxPolicyRejected) "REJECTED (Termux policy)"
                else TermuxResultOutcome.fromExitCode(exitCode)
            )
        }

        val resultRecognized = !stdout.isNullOrBlank() || !stderr.isNullOrBlank() ||
            !errorMessage.isNullOrBlank() || errorCodeValue != null || exitCode != null
        // A callback receipt without an authoritative exit code is not terminal.
        // Keep timeout observation alive so its recovery attempt still runs.
        if (exitCode != null || termuxPolicyRejected) Experiment5TimeoutMonitor.cancel(executionId)
        if (app == null) {
            // Direct Robolectric invocation has no framework PendingResult.
            // Preserve the legacy telemetry fallback without entering the async receiver lifecycle.
            Experiment5Telemetry.producer.callbackReceived(executionId, resultRecognized, exitCode)
            Experiment5Telemetry.producer.executionFinished(executionId, exitCode)
        } else {
            val pendingResult = goAsync()
            persistCallback(
                app, pendingResult, executionId, exitCode, termuxErrorCode, errorMessage
            )
        }
        PrototypeResultStore.publish(display)
    }

    private fun persistCallback(
        app: AtlasPrototypeApplication,
        pendingResult: BroadcastReceiver.PendingResult,
        executionId: UUID,
        exitCode: Int?,
        termuxErrorCode: Int? = null,
        termuxErrorMessage: String? = null
    ) {
        app.persistenceScope.launch {
            try {
                app.experiment5DurableDispatchGate.callbackReceived(
                    executionId, exitCode, termuxErrorCode, termuxErrorMessage
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                app.observabilityRuntime?.producer?.diagnosticError(
                    executionId,
                    org.atlas.prototype.observability.model.ComponentCode.RECOVERY,
                    error,
                    org.atlas.prototype.observability.taxonomy.DiagnosticCode.STORAGE_WRITE_FAILED,
                    retryable = true
                )
            } finally {
                pendingResult.finish()
            }
        }
    }
}

object PrototypeResultStore {
    @Volatile
    var onResult: ((String) -> Unit)? = null

    @Volatile
    var requestStartedAtMs: Long = 0L

    fun elapsedSinceRequest(): Long =
        if (requestStartedAtMs == 0L) -1L
        else android.os.SystemClock.elapsedRealtime() - requestStartedAtMs

    fun publish(value: String) {
        onResult?.invoke(value)
    }
}
