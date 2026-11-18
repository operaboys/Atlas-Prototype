package org.atlas.prototype

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle

class TermuxResultReceiver : BroadcastReceiver() {

    private fun parseG2CallbackResult(intent: Intent): org.atlas.prototype.infrastructure.termux.ParsedCommandResult? {
        val root = intent.extras ?: return null
        val bundles = mutableListOf(root)
        root.keySet().forEach { key ->
            val value = runCatching { root.get(key) }.getOrNull()
            if (value is Bundle) bundles += value
        }
        fun value(vararg keys: String): Any? {
            for (bundle in bundles) for (key in keys) {
                val found = runCatching { bundle.get(key) }.getOrNull()
                if (found != null) return found
            }
            return null
        }
        val exitCode = value("com.termux.plugin_result_bundle_exit_code", "exitCode", "exit_code") as? Int
            ?: return null
        val stdout = value("com.termux.plugin_result_bundle_stdout", "stdout") as? String ?: ""
        return org.atlas.prototype.infrastructure.termux.ParsedCommandResult(exitCode, stdout)
    }

    private fun handleG2Result(context: Context, intent: Intent) {
        val executionId = intent.getStringExtra(
            org.atlas.prototype.infrastructure.termux.TermuxCreateDirectoryAdapter.EXTRA_G2_EXECUTION_ID
        ) ?: return
        val phaseName = intent.getStringExtra(
            org.atlas.prototype.infrastructure.termux.TermuxCreateDirectoryAdapter.EXTRA_G2_PHASE
        ) ?: return
        val resultDirectoryId = intent.getStringExtra(
            org.atlas.prototype.infrastructure.termux.TermuxCreateDirectoryAdapter.EXTRA_G2_RESULT_DIRECTORY_ID
        ) ?: return
        val phase = runCatching {
            org.atlas.prototype.infrastructure.termux.TermuxCreateDirectoryPhase.valueOf(phaseName)
        }.getOrNull() ?: return
        val id = org.atlas.prototype.domain.files.ExecutionId(executionId)
        val app = context.applicationContext as? AtlasPrototypeApplication ?: return
        app.clearTermuxStageTimeout(id)
        val pending = goAsync()
        app.executeDatabaseTask {
            try {
                // Prefer callback data, but require stdout for phases whose evidence is the command output.
                val callbackResult = parseG2CallbackResult(intent)
                val callbackHasRequiredEvidence = callbackResult != null && (
                    callbackResult.exitCode != 0 ||
                        phase == org.atlas.prototype.infrastructure.termux.TermuxCreateDirectoryPhase.PARENT_DIRECTORY ||
                        phase == org.atlas.prototype.infrastructure.termux.TermuxCreateDirectoryPhase.PARENT_WRITABLE ||
                        phase == org.atlas.prototype.infrastructure.termux.TermuxCreateDirectoryPhase.CREATE ||
                        callbackResult.stdout.isNotBlank()
                    )
                val parsed = if (callbackHasRequiredEvidence) callbackResult else
                    TermuxResultFiles.readCompleted(context, resultDirectoryId)?.let {
                        org.atlas.prototype.infrastructure.termux.TermuxCreateDirectoryAdapter.parseResult(it, resultDirectoryId)
                    }
                if (parsed == null) {
                    org.atlas.prototype.infrastructure.termux.TermuxCreateDirectoryAdapter.markUnknown(
                        app.executionRepository, id, "Termux callback arrived without a complete, parseable result record."
                    )
                } else {
                    org.atlas.prototype.infrastructure.termux.TermuxCreateDirectoryAdapter.handlePhaseResult(
                        context, id, phase, parsed
                    )
                }
            } catch (error: Exception) {
                org.atlas.prototype.infrastructure.termux.TermuxCreateDirectoryAdapter.markUnknown(
                    app.executionRepository, id,
                    "Termux result processing failed: ${error.javaClass.simpleName}"
                )
                AtlasLogger.log("g2_callback", "Result processing failed; executionId=$executionId; phase=$phaseName; error=${error.javaClass.simpleName}")
            } finally {
                pending.finish()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == org.atlas.prototype.infrastructure.termux.TermuxCreateDirectoryAdapter.ACTION_G2_RESULT) {
            handleG2Result(context, intent)
            return
        }
        AtlasLogger.initializeIfNeeded(context)
        val executionId = intent.getStringExtra("org.atlas.prototype.EXTRA_EXECUTION_ID") ?: "missing"
        AtlasLogger.log("callback", "Receiver entered; executionId=$executionId; elapsedSinceRequestMs=${PrototypeResultStore.elapsedSinceRequest()}; action=${intent.action}; extrasPresent=${intent.extras != null}")
        val root = intent.extras
        if (root == null) {
            AtlasLogger.log("callback", "Callback has no extras bundle")
            PrototypeResultStore.publish("Termux callback received without result data. Tap Copy debug log and share it for diagnosis.")
            return
        }

        AtlasLogger.log("callback", "Callback extras received; executionId=$executionId; topLevelKeys=${root.keySet().sorted().joinToString(",")}")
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
            "Parsed result; executionId=$executionId; stdout=${stdout?.take(1200) ?: "<null>"}; stderr=${stderr?.take(1200) ?: "<null>"}; exitCode=${exitCode ?: "missing"}; errmsg=${errorMessage?.take(1200) ?: "<null>"}; errType=${errorCodeValue?.javaClass?.simpleName ?: "missing"}; errValue=${errorCodeValue ?: "missing"}"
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

        AtlasLogger.log("callback", "Result parsed and ready for in-memory UI publication; executionId=$executionId; displayLength=${display.length}")
        PrototypeResultStore.publish(display)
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
