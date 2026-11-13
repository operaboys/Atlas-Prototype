package org.atlas.prototype

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AtlasLogger {
    private const val FILE_NAME = "atlas-debug.log"
    private val sensitiveAssignment = Regex(
        """(?i)\\b(stdout|stderr|errmsg|errValue|errorMessage|error|exception|uri|path|candidatePath|resultDirectory|workdir|arguments|args|command|stdin|payload|token|password|secret|credential)\\s*=\\s*[^;\\r\\n]*"""
    )
    private val privatePath = Regex(
        """(?i)(?:content://|file://|/data/(?:data|user/\\d+)|/storage/emulated/)[^\\s;]*"""
    )

    internal fun sanitizeMessage(message: String): String {
        val singleLine = message.replace('\\n', ' ').replace('\\r', ' ')
        val assignmentsRedacted = sensitiveAssignment.replace(singleLine) { match ->
            "${match.groupValues[1]}=<redacted>"
        }
        return privatePath.replace(assignmentsRedacted, "<redacted-path>")
    }
    @Volatile private var appContext: Context? = null

    fun initialize(context: Context) {
        appContext = context.applicationContext
        log("app", "Atlas Prototype started")
    }

    fun initializeIfNeeded(context: Context) {
        if (appContext == null) {
            synchronized(this) {
                if (appContext == null) {
                    appContext = context.applicationContext
                    log("logger", "Initialized from non-Activity component")
                }
            }
        }
    }

    @Synchronized
    fun log(stage: String, message: String) {
        val context = appContext ?: return
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val safeMessage = message.replace('\n', ' ').replace('\r', ' ')
        runCatching {
            File(context.filesDir, FILE_NAME).appendText("[$timestamp] [$stage] $safeMessage\n")
        }
    }

    fun readAll(): String {
        val context = appContext ?: return "Logger is not initialized."
        return runCatching {
            val file = File(context.filesDir, FILE_NAME)
            if (file.exists()) file.readText() else "No log entries yet."
        }.getOrElse { "Could not read debug log: ${it.javaClass.simpleName}: ${it.message}" }
    }

    fun clear() {
        val context = appContext ?: return
        runCatching { File(context.filesDir, FILE_NAME).writeText("") }
        log("log", "Debug log cleared")
    }
}
