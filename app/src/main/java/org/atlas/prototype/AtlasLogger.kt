package org.atlas.prototype

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Temporary privacy-safe diagnostic recorder for the prototype.
 *
 * The legacy log(stage, message) API is retained for source compatibility,
 * but message is NEVER persisted. Only allow-listed stage IDs and timestamps
 * reach disk. This is not yet the durable semantic ActionEvent journal.
 */
object AtlasLogger {
    private const val FILE_NAME = "atlas-diagnostics-safe.log"
    private const val LEGACY_FILE_NAME = "atlas-debug.log"
    private val allowedStages = setOf(
        "app", "logger", "lifecycle", "result_files", "ui", "callback",
        "g2_callback", "command", "timeout", "dispatch_error",
        "integration_check", "dispatch_rejection_simulated", "diagnostics",
        "execution_recovery", "other"
    )

    @Volatile private var appContext: Context? = null
    @Volatile private var initialized = false

    fun initialize(context: Context) {
        val app = context.applicationContext
        synchronized(this) {
            appContext = app
            if (!initialized) {
                // The legacy free-form log may contain private output, paths or exception text.
                runCatching { File(app.filesDir, LEGACY_FILE_NAME).delete() }
                initialized = true
            }
        }
        log("app", "Atlas Prototype started")
    }

    fun initializeIfNeeded(context: Context) {
        if (appContext == null) initialize(context)
    }

    /** Compatibility shim: message is deliberately discarded and never written. */
    @Synchronized
    fun log(stage: String, @Suppress("UNUSED_PARAMETER") message: String) {
        val context = appContext ?: return
        val safeStage = stage.takeIf { it in allowedStages } ?: "other"
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        runCatching {
            File(context.filesDir, FILE_NAME).appendText("[$timestamp] [$safeStage]\n")
        }
    }

    fun readAll(): String {
        val context = appContext ?: return "Diagnostics are not initialized."
        return runCatching {
            val file = File(context.filesDir, FILE_NAME)
            if (file.exists()) file.readText() else "No privacy-safe diagnostic events yet."
        }.getOrElse { "Could not read diagnostics (${it.javaClass.simpleName})." }
    }

    fun clear() {
        val context = appContext ?: return
        runCatching { File(context.filesDir, FILE_NAME).writeText("") }
    }
}
