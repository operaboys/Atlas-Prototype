package org.atlas.prototype

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class TermuxResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val result = intent.getBundleExtra("com.termux.plugin_result_bundle") ?: intent.extras

        val output = result?.getString("com.termux.plugin_result_bundle_stdout")
            ?: result?.getString("stdout")
            ?: "Termux returned a result, but no stdout field was found."
        val stderr = result?.getString("com.termux.plugin_result_bundle_stderr")
            ?: result?.getString("stderr")
        val exitCode = result?.getInt("com.termux.plugin_result_bundle_exit_code", Int.MIN_VALUE)
            ?.takeIf { it != Int.MIN_VALUE }
            ?: result?.getInt("exitCode", Int.MIN_VALUE)
        val errorMessage = result?.getString("com.termux.plugin_result_bundle_errmsg")

        val display = buildString {
            append(output.trimEnd())
            if (!stderr.isNullOrBlank()) {
                append("\n\nstderr:\n")
                append(stderr.trimEnd())
            }
            if (exitCode != Int.MIN_VALUE) {
                append("\n\nExit code: ")
                append(exitCode)
            }
            if (!errorMessage.isNullOrBlank()) {
                append("\n\nTermux error: ")
                append(errorMessage)
            }
        }.ifBlank { "Command completed, but returned no output." }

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
