package org.atlas.prototype.infrastructure.termux

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri

object G2AndroidCallbackExtras {
    const val EXECUTION_ID = "org.atlas.prototype.EXTRA_G2_EXECUTION_ID"
    const val PHASE = "org.atlas.prototype.EXTRA_G2_PHASE"
    const val RESULT_DIRECTORY_ID = "org.atlas.prototype.EXTRA_G2_RESULT_DIRECTORY_ID"
}

/**
 * Termux must be able to add its result bundle to this callback, so the PendingIntent is mutable.
 * Its target, action and tuple identity are fixed and explicit; ONE_SHOT prevents replay.
 */
class AndroidG2ResultPendingIntentFactory(
    context: Context
) : G2AndroidResultPendingIntentFactory {
    private val appContext = context.applicationContext

    override fun create(command: G2TermuxCommand): PendingIntent? {
        val intent = buildCallbackIntent(command) ?: return null
        return runCatching {
            PendingIntent.getBroadcast(
                appContext,
                identity(command).hashCode(),
                intent,
                pendingIntentFlags()
            )
        }.getOrNull()
    }

    internal fun buildCallbackIntent(command: G2TermuxCommand): Intent? {
        if (!isValid(command)) return null
        return Intent(command.callbackAction).apply {
            component = ComponentName(appContext, G2AndroidTermuxResultReceiver::class.java)
            data = Uri.Builder()
                .scheme("atlas-g2")
                .authority("callback")
                .appendPath(command.executionId)
                .appendPath(command.phase)
                .appendPath(command.resultDirectoryId)
                .build()
            putExtra(G2AndroidCallbackExtras.EXECUTION_ID, command.executionId)
            putExtra(G2AndroidCallbackExtras.PHASE, command.phase)
            putExtra(G2AndroidCallbackExtras.RESULT_DIRECTORY_ID, command.resultDirectoryId)
        }
    }

    internal fun pendingIntentFlags(): Int =
        PendingIntent.FLAG_CANCEL_CURRENT or
            PendingIntent.FLAG_ONE_SHOT or
            PendingIntent.FLAG_MUTABLE

    private fun identity(command: G2TermuxCommand) =
        "${command.executionId}|${command.phase}|${command.resultDirectoryId}"

    private fun isValid(command: G2TermuxCommand): Boolean =
        command.executionId.matches(IDENTITY_PATTERN) &&
            command.phase in ALLOWED_PHASES &&
            command.resultDirectoryId.matches(IDENTITY_PATTERN) &&
            command.callbackAction == G2TermuxProtocol.CALLBACK_ACTION

    private companion object {
        val IDENTITY_PATTERN = Regex("[A-Za-z0-9._-]{8,160}")
        val ALLOWED_PHASES = setOf(
            G2TermuxProtocol.PARENT_PREFLIGHT,
            G2TermuxProtocol.CREATE,
            G2TermuxProtocol.VERIFY
        )
    }
}
