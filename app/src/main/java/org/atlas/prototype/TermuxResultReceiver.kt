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

        fun findString(vararg candidates: String): String? {
            for (bundle in bundles) {
                for (candidate in candidates) {
                    val value = runCatching { bundle.get(candidate) }.getOrNull()
                    if (value is String) return value
                }
                for (key in bundle.keySet()) {
                    if (key.lowercase().contains("stdout")) {
                        val value = runCatching { bundle.get(key) }.getOrNull()
                        if (value is String) return value
                    }
                }
            }
            return null
        }

        fun findInt(vararg candidates: String): Int? {
            for (bundle in bundles) {
                for (candidate in candidates) {
                    val value = runCatching { bundle.get(candidate) }.getOrNull()
                    if (value is Int) return value
                }
                for (key in bundle.keySet()) {
                    if (key.lowercase().contains("exit_code")) {
                        val value = runCatching { bundle.get(key) }.getOrNull()
                        if (value is Int) return value
                    }
                }
            }
            return null
        }

        val stdout = findString("com.termux.plugin_result_bundle_stdout", "stdout")
        val stderr = findString("com.termux.plugin_result_bundle_stderr", "stderr")
        val error = findString("com.termux.plugin_result_bundle_errmsg", "errmsg", "err", "error")
        val exitCode = findInt("com.termux.plugin_result_bundle_exit_code", "exitCode", "exit_code")

        AtlasLogger.log(
            "callback",
            "Parsed result: stdoutPresent=${stdout != null}, stdoutLength=${stdout?.length ?: 0}, stderrPresent=${!stderr.isNullOrBlank()}, exitCode=${exitCode ?: "missing"}, errorPresent=${!error.isNullOrBlank()}"
        )

        val display = buildString {
            if (!stdout.isNullOrBlank()) append(stdout.trimEnd())
            if (!stderr.isNullOrBlank()) {
                if (isNotEmpty()) append("\n\n")
                append("stderr:\n").append(stderr.trimEnd())
            }
            if (exitCode != null) append("\n\nExit code: ").append(exitCode)
            if (!error.isNullOrBlank()) {
                if (isNotEmpty()) append("\n\n")
                append("Termux error: ").append(error)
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
