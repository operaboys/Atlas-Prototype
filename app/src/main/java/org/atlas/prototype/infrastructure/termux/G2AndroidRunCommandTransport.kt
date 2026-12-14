package org.atlas.prototype.infrastructure.termux

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

/**
 * Constants from Termux's documented RUN_COMMAND Intent contract.
 *
 * This small, namespaced subset is centralized here rather than scattered through Android code.
 * Verify every value against upstream TermuxConstants/RUN_COMMAND docs when updating the API range.
 */
object G2AndroidTermuxContract {
    const val PACKAGE_NAME = "com.termux"
    const val RUN_COMMAND_SERVICE_NAME = "com.termux.app.RunCommandService"
    const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
    const val PERMISSION_RUN_COMMAND = "com.termux.permission.RUN_COMMAND"

    const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
    const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
    const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
    const val EXTRA_RUNNER = "com.termux.RUN_COMMAND_RUNNER"
    const val RUNNER_APP_SHELL = "app-shell"
    const val EXTRA_COMMAND_LABEL = "com.termux.RUN_COMMAND_COMMAND_LABEL"
    const val EXTRA_PENDING_INTENT = "com.termux.RUN_COMMAND_PENDING_INTENT"
    const val EXTRA_RESULT_DIRECTORY = "com.termux.RUN_COMMAND_RESULT_DIRECTORY"

    const val MIN_RESULT_DIRECTORY_VERSION = "0.115.0"
    const val COMMAND_LABEL = "Atlas G2 CreateDirectory"
}

/** Result callback creation is supplied by the separately approved C2-B receiver work. */
fun interface G2AndroidResultPendingIntentFactory {
    fun create(command: G2TermuxCommand): PendingIntent?
}

fun interface G2AndroidTermuxServiceStarter {
    fun startService(intent: Intent): ComponentName?
}

sealed interface G2TermuxServiceInspection {
    data object NotInstalled : G2TermuxServiceInspection
    data object RunCommandServiceUnavailable : G2TermuxServiceInspection
    data class Available(
        val versionName: String?,
        val enabled: Boolean,
        val exported: Boolean,
        val permission: String?
    ) : G2TermuxServiceInspection
}

interface G2TermuxPackageInspector {
    fun inspectRunCommandService(): G2TermuxServiceInspection
    fun hasRunCommandPermission(): Boolean
}

/** Android package/permission inspection; does not read or modify Termux-private settings. */
class AndroidG2TermuxPackageInspector(
    private val context: Context
) : G2TermuxPackageInspector {
    override fun inspectRunCommandService(): G2TermuxServiceInspection {
        val packageInfo = try {
            if (Build.VERSION.SDK_INT >= 33) {
                context.packageManager.getPackageInfo(
                    G2AndroidTermuxContract.PACKAGE_NAME,
                    PackageManager.PackageInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(G2AndroidTermuxContract.PACKAGE_NAME, 0)
            }
        } catch (_: PackageManager.NameNotFoundException) {
            return G2TermuxServiceInspection.NotInstalled
        } catch (_: RuntimeException) {
            return G2TermuxServiceInspection.RunCommandServiceUnavailable
        }

        val serviceIntent = Intent(G2AndroidTermuxContract.ACTION_RUN_COMMAND).setClassName(
            G2AndroidTermuxContract.PACKAGE_NAME,
            G2AndroidTermuxContract.RUN_COMMAND_SERVICE_NAME
        )
        val resolved = try {
            context.packageManager.resolveService(serviceIntent, 0)
        } catch (_: RuntimeException) {
            null
        } ?: return G2TermuxServiceInspection.RunCommandServiceUnavailable

        val service = resolved.serviceInfo
            ?: return G2TermuxServiceInspection.RunCommandServiceUnavailable
        if (service.packageName != G2AndroidTermuxContract.PACKAGE_NAME ||
            service.name != G2AndroidTermuxContract.RUN_COMMAND_SERVICE_NAME
        ) return G2TermuxServiceInspection.RunCommandServiceUnavailable

        return G2TermuxServiceInspection.Available(
            versionName = packageInfo.versionName,
            enabled = service.enabled && service.applicationInfo?.enabled != false,
            exported = service.exported,
            permission = service.permission
        )
    }

    override fun hasRunCommandPermission(): Boolean =
        context.checkSelfPermission(G2AndroidTermuxContract.PERMISSION_RUN_COMMAND) ==
            PackageManager.PERMISSION_GRANTED
}

/**
 * Preflight only checks facts Android exposes locally. Termux's allow-external-apps property is
 * checked inside RunCommandService after IPC and is intentionally not guessed or modified here.
 * Termux storage permission for the external result path is also a manual device prerequisite;
 * Atlas must not infer it from its own permission state or change it automatically.
 */
class G2TermuxTransportPreflight(
    private val packageInspector: G2TermuxPackageInspector
) {
    fun check(): G2TermuxTransportPreparation {
        val service = when (val inspection = packageInspector.inspectRunCommandService()) {
            G2TermuxServiceInspection.NotInstalled ->
                return rejected("Termux is not installed.")
            G2TermuxServiceInspection.RunCommandServiceUnavailable ->
                return rejected("Termux RUN_COMMAND service is unavailable.")
            is G2TermuxServiceInspection.Available -> inspection
        }

        if (!service.enabled || !service.exported ||
            service.permission != G2AndroidTermuxContract.PERMISSION_RUN_COMMAND
        ) return rejected("Termux RUN_COMMAND service does not match the required exported permission contract.")

        if (!supportsResultDirectory(service.versionName)) {
            return rejected("Termux version is unknown or does not support RUN_COMMAND result directories (${G2AndroidTermuxContract.MIN_RESULT_DIRECTORY_VERSION}+ required).")
        }

        if (!packageInspector.hasRunCommandPermission()) {
            return rejected("Atlas does not hold com.termux.permission.RUN_COMMAND.")
        }

        return G2TermuxTransportPreparation.Ready
    }

    private fun rejected(reason: String) =
        G2TermuxTransportPreparation.RejectedBeforeIpc(reason)

    private fun supportsResultDirectory(versionName: String?): Boolean {
        val match = VERSION_PATTERN.find(versionName ?: return false) ?: return false
        val current = listOf(
            match.groupValues[1].toIntOrNull() ?: return false,
            match.groupValues[2].toIntOrNull() ?: return false,
            match.groupValues[3].ifEmpty { "0" }.toIntOrNull() ?: return false
        )
        val required = G2AndroidTermuxContract.MIN_RESULT_DIRECTORY_VERSION
            .split('.')
            .map { it.toIntOrNull() ?: return false }
        if (required.size != 3) return false
        for (index in required.indices) {
            if (current[index] != required[index]) return current[index] > required[index]
        }
        return true
    }

    private companion object {
        val VERSION_PATTERN = Regex("""^\s*v?(\d+)\.(\d+)(?:\.(\d+))?.*$""")
    }
}

/**
 * Android RUN_COMMAND transport core. prepare() is side-effect-free with respect to Termux IPC;
 * dispatch() is the only method that calls startService. This class is not wired into Application
 * or UI in C2-A, so no Termux command is sent by this milestone.
 */
class G2AndroidRunCommandTransport(
    context: Context,
    private val pendingIntentFactory: G2AndroidResultPendingIntentFactory,
    packageInspector: G2TermuxPackageInspector = AndroidG2TermuxPackageInspector(context.applicationContext),
    private val serviceStarter: G2AndroidTermuxServiceStarter =
        G2AndroidTermuxServiceStarter { intent -> context.applicationContext.startService(intent) }
) : G2TermuxCommandTransport {
    private data class CommandKey(
        val executionId: String,
        val phase: String,
        val resultDirectoryId: String
    )

    private data class PreparedRequest(
        val intent: Intent,
        val pendingIntent: PendingIntent
    )

    private val preflight = G2TermuxTransportPreflight(packageInspector)
    private val prepared = ConcurrentHashMap<CommandKey, PreparedRequest>()

    override fun prepare(command: G2TermuxCommand): G2TermuxTransportPreparation {
        if (!isApprovedCommandShape(command)) {
            return G2TermuxTransportPreparation.RejectedBeforeIpc(
                "The G2 command does not match the fixed CreateDirectory transport contract."
            )
        }

        val availability = try {
            preflight.check()
        } catch (_: Exception) {
            G2TermuxTransportPreparation.RejectedBeforeIpc(
                "Termux RUN_COMMAND prerequisites could not be verified."
            )
        }
        if (availability !is G2TermuxTransportPreparation.Ready) return availability

        val pendingIntent = try {
            pendingIntentFactory.create(command)
        } catch (_: Exception) {
            null
        } ?: return G2TermuxTransportPreparation.RejectedBeforeIpc(
            "A unique G2 result callback PendingIntent could not be prepared."
        )

        val intent = buildRunCommandIntent(command, pendingIntent)
        val key = command.key()
        if (prepared.putIfAbsent(key, PreparedRequest(intent, pendingIntent)) != null) {
            return G2TermuxTransportPreparation.RejectedBeforeIpc(
                "A transport request for this G2 phase is already prepared."
            )
        }
        return G2TermuxTransportPreparation.Ready
    }

    override fun dispatch(command: G2TermuxCommand): G2TermuxTransportReceipt {
        val request = prepared.remove(command.key()) ?: return G2TermuxTransportReceipt.UNKNOWN
        return try {
            if (serviceStarter.startService(request.intent) != null) {
                // Android accepted the service start; this is not proof the command ran.
                G2TermuxTransportReceipt.ACCEPTED
            } else {
                G2TermuxTransportReceipt.UNKNOWN
            }
        } catch (_: Exception) {
            // Once startService is attempted, conservatively preserve UNKNOWN.
            G2TermuxTransportReceipt.UNKNOWN
        }
    }

    override fun discardPrepared(command: G2TermuxCommand) {
        prepared.remove(command.key())?.pendingIntent?.cancel()
    }

    private fun buildRunCommandIntent(
        command: G2TermuxCommand,
        pendingIntent: PendingIntent
    ): Intent = Intent(G2AndroidTermuxContract.ACTION_RUN_COMMAND)
        .setClassName(
            G2AndroidTermuxContract.PACKAGE_NAME,
            G2AndroidTermuxContract.RUN_COMMAND_SERVICE_NAME
        )
        .putExtra(G2AndroidTermuxContract.EXTRA_COMMAND_PATH, command.executable)
        .putExtra(G2AndroidTermuxContract.EXTRA_ARGUMENTS, command.arguments.toTypedArray())
        .putExtra(G2AndroidTermuxContract.EXTRA_WORKDIR, command.workingDirectory)
        .putExtra(G2AndroidTermuxContract.EXTRA_RUNNER, G2AndroidTermuxContract.RUNNER_APP_SHELL)
        .putExtra(G2AndroidTermuxContract.EXTRA_COMMAND_LABEL, G2AndroidTermuxContract.COMMAND_LABEL)
        .putExtra(G2AndroidTermuxContract.EXTRA_PENDING_INTENT, pendingIntent)
        .putExtra(G2AndroidTermuxContract.EXTRA_RESULT_DIRECTORY, command.resultDirectoryPath)

    private fun isApprovedCommandShape(command: G2TermuxCommand): Boolean {
        if (command.executionId.isBlank() ||
            !command.executionId.matches(IDENTITY_PATTERN) ||
            command.phase !in setOf(
                G2TermuxProtocol.PARENT_PREFLIGHT,
                G2TermuxProtocol.CREATE,
                G2TermuxProtocol.VERIFY
            ) ||
            !command.resultDirectoryId.matches(IDENTITY_PATTERN) ||
            command.callbackAction != G2TermuxProtocol.CALLBACK_ACTION ||
            command.executable != G2TermuxProtocol.TERMUX_BASH ||
            command.workingDirectory != G2TermuxProtocol.FIXTURE_PARENT_PATH
        ) return false

        val root = G2TermuxProtocol.RESULTS_ROOT_PATH.trimEnd('/') + "/"
        if (command.resultDirectoryPath != root + command.resultDirectoryId ||
            command.resultDirectoryPath.contains("/../") ||
            command.resultDirectoryPath.endsWith("/..")
        ) return false

        val args = command.arguments
        if (args.size != 10 || args[0] != "-c" || args[2] != "atlas-g2" ||
            args[3] != G2TermuxProtocol.FIXTURE_PARENT_PATH ||
            args[5] != command.resultDirectoryPath ||
            args[6] != command.executionId ||
            args[7] != command.phase ||
            args[8] != command.resultDirectoryId ||
            args[9] != G2TermuxProtocol.ACTION_TYPE
        ) return false

        val targetPrefix = G2TermuxProtocol.FIXTURE_PARENT_PATH + "/"
        if (!args[4].startsWith(targetPrefix)) return false
        val childName = args[4].removePrefix(targetPrefix)
        if (childName.isBlank() || childName == "." || childName == ".." ||
            childName.contains('/') || childName.any { Character.isISOControl(it) }
        ) return false

        val commandBytes = args.sumOf { it.toByteArray(StandardCharsets.UTF_8).size }
        return commandBytes <= MAX_ARGUMENT_BYTES && args[1].isNotBlank()
    }

    private fun G2TermuxCommand.key() =
        CommandKey(executionId, phase, resultDirectoryId)

    private companion object {
        val IDENTITY_PATTERN = Regex("[A-Za-z0-9._-]{8,160}")
        const val MAX_ARGUMENT_BYTES = 8 * 1024
    }
}
