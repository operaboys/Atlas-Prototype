package org.atlas.prototype

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle

class TermuxResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        AtlasLogger.log("callback", "Received Termux result callback")
        val root = intent.extras
        if (root == null) {
            AtlasLogger.log("callback", "Callback has no extras bundle")
            PrototypeResultStore.publish("Termux callback received without result data. Tap Copy debug log and share it for diagnosis.")
            return
        }

        AtlasLogger.log("callback", "Top-level result keys: ${root.keySet().sorted().joinToString(",")}")
        val bundles = mutableListOf<Bundle>()
        bundles.add(root)
        for (key in root.keySet()) {
            val value = runCatching { root.get(key) }.getOrNull()
            if (value is Bundle) {
                AtlasLogger.log("callback", "Nested bundle '$key' keys: ${value.keySet().sorted().joinToString(",")}")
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
        val exitCode = findInt("com.termux.plugin_result_bundle_exit_code", "exitCode", "exit_code")

        AtlasLogger.log(
            "callback",
            "Parsed result: stdoutPresent=${stdout != null}, stdoutLength=${stdout?.length ?: 0}, stderrPresent=${!stderr.isNullOrBlank()}, exitCode=${exitCode ?: "missing"}, errmsgType=${errorMessage?.let { "String" } ?: "missing"}, errmsgPresent=${!errorMessage.isNullOrBlank()}, errType=${errorCodeValue?.javaClass?.simpleName ?: "missing"}, errValue=${errorCodeValue ?: "missing"}"
        )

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
        }

        PrototypeResultStore.publish(display)
    }
}

object PrototypeResultStore {
    @Volatile
    var onResult: ((String) -> Unit)? = null

    fun publish(value: String) {
        onResult?.invoke(value)
    }
}
