package org.atlas.prototype.infrastructure.termux

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import org.atlas.prototype.TermuxResultFiles
import org.atlas.prototype.TermuxResultReceiver
import org.atlas.prototype.observability.SafeExecutionEventEmitter
import org.atlas.prototype.observability.model.*
import org.atlas.prototype.domain.files.*
import java.util.UUID

/**
 * First, deliberately narrow RUN_COMMAND adapter for the G2 disposable Termux fixture.
 * It accepts only the stable opaque fixture reference; callers never supply a path or command.
 */
internal enum class TermuxCreateDirectoryPhase { PARENT_CANONICAL, PARENT_DIRECTORY, PARENT_WRITABLE, CREATE, VERIFY, CLASSIFY_CREATE_FAILURE }

class TermuxCreateDirectoryAdapter(
    private val context: Context
) : AsyncDirectoryCreationPort {
    @Suppress("UNUSED_PARAMETER")
    override fun dispatch(
        request: DirectoryCreationRequest,
        eventSink: DirectoryExecutionEventSink
    ): DirectoryDispatchReceipt {
        if (request.parent.referenceId != FIXTURE_REFERENCE_ID ||
            request.parent.kind != LocationKind.TERMUX_PATH ||
            request.parent.provenance != ContextProvenance.EXPLICIT_SELECTION
        ) {
            return rejected(ActionErrorCategory.INVALID_INPUT, "Choose the approved G2 fixture parent explicitly.", "Unsupported or non-explicit Termux parent reference.")
        }
        if (request.conflictPolicy != ConflictPolicy.CREATE_ONLY) {
            return rejected(ActionErrorCategory.INVALID_INPUT, "Only CREATE_ONLY is supported.", "Unsupported conflict policy.")
        }
        if (!isSingleDirectoryName(request.directoryName)) {
            return rejected(ActionErrorCategory.INVALID_INPUT, "Enter one valid directory name without separators.", "The directory name is not one safe path segment.")
        }
        val service = Intent(RUN_COMMAND_ACTION).setClassName(TERMUX_PACKAGE, RUN_COMMAND_SERVICE)
        if (packageInfoOrNull(context.packageManager, TERMUX_PACKAGE) == null ||
            resolveServiceOrNull(context.packageManager, service) == null
        ) {
            return rejected(ActionErrorCategory.CAPABILITY_UNAVAILABLE, "Termux RUN_COMMAND is unavailable.", "Termux package or RUN_COMMAND service could not be resolved.")
        }
        if (context.checkSelfPermission(RUN_COMMAND_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            return rejected(ActionErrorCategory.PERMISSION_DENIED, "Atlas does not have Termux RUN_COMMAND permission.", "RUN_COMMAND permission check failed before dispatch.")
        }

        val app = context.applicationContext as? org.atlas.prototype.AtlasPrototypeApplication
            ?: return rejected(ActionErrorCategory.CAPABILITY_UNAVAILABLE, "Atlas execution services are unavailable.", "Atlas application runtime is unavailable.")
        val snapshot = DirectoryExecutionRequestSnapshot(
            request.parent.referenceId,
            request.parent.kind,
            request.parent.provenance,
            request.directoryName,
            request.conflictPolicy
        )
        // The coordinator is invoked on the application's serialized executor, so SAF and
        // service dispatch stay off the UI thread and Accepted means Android accepted the start call.
        return try {
            dispatchPhase(context, request.executionId, TermuxCreateDirectoryPhase.PARENT_CANONICAL, snapshot)
            DirectoryDispatchReceipt.Accepted
        } catch (error: SecurityException) {
            rejected(ActionErrorCategory.PERMISSION_DENIED, "Android denied Termux command execution.", "Android rejected the Termux dispatch: ${error.javaClass.simpleName}")
        } catch (error: Exception) {
            rejected(ActionErrorCategory.CAPABILITY_UNAVAILABLE, "The Termux result channel could not be started.", "Termux dispatch could not be started: ${error.javaClass.simpleName}")
        }
    }

    private fun rejected(category: ActionErrorCategory, message: String, details: String) =
        DirectoryDispatchReceipt.Rejected(
            reason = details,
            error = ActionError(category, ActionErrorSource.ADAPTER, message, details)
        )

    companion object {
        const val FIXTURE_REFERENCE_ID = "termux:g2-createdirectory-fixture:v1"
        const val FIXTURE_PARENT_PATH = "/data/data/com.termux/files/home/atlas-g2-createdirectory-fixture"

        private const val TERMUX_PACKAGE = "com.termux"
        private const val RUN_COMMAND_ACTION = "com.termux.RUN_COMMAND"
        private const val RUN_COMMAND_SERVICE = "com.termux.app.RunCommandService"
        private const val RUN_COMMAND_PERMISSION = "com.termux.permission.RUN_COMMAND"


        internal fun dispatchPhase(context: Context, executionId: ExecutionId, phase: TermuxCreateDirectoryPhase, suppliedSnapshot: DirectoryExecutionRequestSnapshot? = null) {
            val snapshot = suppliedSnapshot ?: run {
                val execution = (context.applicationContext as? org.atlas.prototype.AtlasPrototypeApplication)
                    ?.executionRepository?.get(executionId)
                    ?: throw IllegalStateException("Execution record is unavailable.")
                execution.request ?: throw IllegalStateException("Execution request snapshot is missing.")
            }
            if (snapshot.parentReferenceId != FIXTURE_REFERENCE_ID ||
                snapshot.parentKind != LocationKind.TERMUX_PATH ||
                snapshot.parentProvenance != ContextProvenance.EXPLICIT_SELECTION ||
                snapshot.conflictPolicy != ConflictPolicy.CREATE_ONLY ||
                !isSingleDirectoryName(snapshot.directoryName)
            ) throw IllegalArgumentException("Execution snapshot is outside the supported G2 fixture contract.")

            val parent = FIXTURE_PARENT_PATH
            val target = "$parent/${snapshot.directoryName}"
            val (binary, args) = when (phase) {
                TermuxCreateDirectoryPhase.PARENT_CANONICAL -> "/data/data/com.termux/files/usr/bin/realpath" to arrayOf("-e", "--", parent)
                TermuxCreateDirectoryPhase.PARENT_DIRECTORY -> "/data/data/com.termux/files/usr/bin/test" to arrayOf("-d", parent)
                TermuxCreateDirectoryPhase.PARENT_WRITABLE -> "/data/data/com.termux/files/usr/bin/test" to arrayOf("-w", parent)
                TermuxCreateDirectoryPhase.CREATE -> "/data/data/com.termux/files/usr/bin/mkdir" to arrayOf("--", target)
                TermuxCreateDirectoryPhase.VERIFY, TermuxCreateDirectoryPhase.CLASSIFY_CREATE_FAILURE -> "/data/data/com.termux/files/usr/bin/stat" to arrayOf("-c", "%F", "--", target)
            }

            val journalApp = context.applicationContext as? org.atlas.prototype.AtlasPrototypeApplication
                ?: throw IllegalStateException("Atlas application runtime is unavailable.")
            journalApp.executionRepository.recordPhaseEvent(executionId, ExecutionJournalPhase.valueOf(phase.name), ExecutionJournalOutcome.DISPATCH_ATTEMPTED)
            SafeExecutionEventEmitter(journalApp.executionEventObserver).emit(
                executionId.value, EventType.EXECUTION_PHASE_CHANGED, ComponentCode.TERMUX_ADAPTER,
                EventPhase.DISPATCHING, executionPhase = ExecutionPhase.DISPATCHING,
                dispatchState = DispatchState.NOT_STARTED
            )
            val resultDirectoryId = UUID.randomUUID().toString()
            val resultDirectory = TermuxResultFiles.createExecutionDirectory(context, resultDirectoryId)
            val callbackIntent = Intent(context, TermuxResultReceiver::class.java)
                .setAction(ACTION_G2_RESULT)
                .setData(Uri.parse("atlas-prototype://g2/${executionId.value}/${phase.name}/$resultDirectoryId"))
                .putExtra(EXTRA_G2_EXECUTION_ID, executionId.value)
                .putExtra(EXTRA_G2_PHASE, phase.name)
                .putExtra(EXTRA_G2_RESULT_DIRECTORY_ID, resultDirectoryId)
            val flags = PendingIntent.FLAG_ONE_SHOT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val callback = PendingIntent.getBroadcast(
                context,
                (executionId.value + phase.name + resultDirectoryId).hashCode(),
                callbackIntent,
                flags
            )

            val command = Intent(RUN_COMMAND_ACTION).apply {
                setClassName(TERMUX_PACKAGE, RUN_COMMAND_SERVICE)
                putExtra("com.termux.RUN_COMMAND_PATH", binary)
                putExtra("com.termux.RUN_COMMAND_ARGUMENTS", args)
                putExtra("com.termux.RUN_COMMAND_WORKDIR", "/data/data/com.termux/files/home")
                putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", callback)
                putExtra("com.termux.RUN_COMMAND_RESULT_DIRECTORY", resultDirectory)
                putExtra("com.termux.RUN_COMMAND_COMMAND_LABEL", "Atlas G2 CreateDirectory")
                putExtra("com.termux.RUN_COMMAND_COMMAND_DESCRIPTION", "Verifies and creates one child in the Atlas G2 disposable fixture.")
            }
            if (resolveServiceOrNull(context.packageManager, command) == null) {
                throw IllegalStateException("Termux RUN_COMMAND service no longer resolves.")
            }
            if (context.checkSelfPermission(RUN_COMMAND_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("RUN_COMMAND permission is no longer granted.")
            }
            val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(command)
            else context.startService(command)
            if (started == null) throw IllegalStateException("Android did not start the Termux RUN_COMMAND service.")
            val app = context.applicationContext as? org.atlas.prototype.AtlasPrototypeApplication
                ?: throw IllegalStateException("Atlas application runtime is unavailable.")
            SafeExecutionEventEmitter(app.executionEventObserver).emit(
                executionId.value, EventType.EXECUTION_PHASE_CHANGED, ComponentCode.TERMUX_ADAPTER,
                EventPhase.ACCEPTED, executionPhase = ExecutionPhase.WAITING_CALLBACK,
                dispatchState = DispatchState.DISPATCHED
            )
            app.armTermuxStageTimeout(executionId)
        }

        internal fun parseResult(raw: String, expectedResultDirectoryId: String): ParsedCommandResult? =
            TermuxCommandResultParser.parse(raw, expectedResultDirectoryId)

        internal fun handlePhaseResult(
            context: Context,
            executionId: ExecutionId,
            phase: TermuxCreateDirectoryPhase,
            result: ParsedCommandResult
        ) {
            val app = context.applicationContext as? org.atlas.prototype.AtlasPrototypeApplication ?: return
            val repository = app.executionRepository
            val current = repository.get(executionId) ?: return
            if (current.status == DirectoryExecutionStatus.SUCCEEDED || current.status == DirectoryExecutionStatus.FAILED) return
            if (current.request == null) {
                markUnknown(repository, executionId, "The durable execution request snapshot is missing.", app.executionEventObserver)
                return
            }

            if (current.status == DirectoryExecutionStatus.PREPARED) {
                val accepted = DirectoryExecutionReducer.apply(current, DirectoryExecutionEvent.DispatchAccepted(executionId))
                if (accepted != current && !repository.update(accepted)) return
            }

            fun dispatchNext(next: TermuxCreateDirectoryPhase) {
                try {
                    dispatchPhase(context, executionId, next)
                } catch (error: Exception) {
                    markUnknown(repository, executionId, "Could not continue ${next.name}: ${error.javaClass.simpleName}", app.executionEventObserver)
                }
            }

            when (phase) {
                TermuxCreateDirectoryPhase.PARENT_CANONICAL -> {
                    if (result.exitCode == 0 && result.stdout.trim() == FIXTURE_PARENT_PATH) dispatchNext(TermuxCreateDirectoryPhase.PARENT_DIRECTORY)
                    else fail(repository, executionId, ActionErrorCategory.FILESYSTEM_FAILURE, "The selected fixture parent could not be canonicalized safely.", app.executionEventObserver)
                }
                TermuxCreateDirectoryPhase.PARENT_DIRECTORY -> {
                    if (result.exitCode == 0) dispatchNext(TermuxCreateDirectoryPhase.PARENT_WRITABLE)
                    else fail(repository, executionId, ActionErrorCategory.FILESYSTEM_FAILURE, "The selected fixture parent is not a directory.", app.executionEventObserver)
                }
                TermuxCreateDirectoryPhase.PARENT_WRITABLE -> {
                    if (result.exitCode == 0) dispatchNext(TermuxCreateDirectoryPhase.CREATE)
                    else fail(repository, executionId, ActionErrorCategory.PERMISSION_DENIED, "The selected fixture parent is not writable by Termux.", app.executionEventObserver)
                }
                TermuxCreateDirectoryPhase.CREATE -> {
                    if (result.exitCode == 0) dispatchNext(TermuxCreateDirectoryPhase.VERIFY)
                    else dispatchNext(TermuxCreateDirectoryPhase.CLASSIFY_CREATE_FAILURE)
                }
                TermuxCreateDirectoryPhase.VERIFY -> {
                    if (result.exitCode == 0 && result.stdout.trim() == "directory") {
                        val latest = repository.get(executionId) ?: return
                        val location = CreatedLocationRef(
                            "termux-g2:${current.request?.parentReferenceId}/${current.request?.directoryName}",
                            LocationKind.TERMUX_PATH
                        )
                        val next = DirectoryExecutionReducer.apply(latest, DirectoryExecutionEvent.CompletionVerified(executionId, location))
                        if (next != latest && repository.update(next)) {
                            SafeExecutionEventEmitter(app.executionEventObserver).emit(
                                executionId.value, EventType.EXECUTION_COMPLETED, ComponentCode.TERMUX_ADAPTER,
                                EventPhase.COMPLETED, EventOutcome.SUCCESS, ExecutionPhase.TERMINAL,
                                DispatchState.ACKNOWLEDGED
                            )
                        }
                    } else {
                        fail(repository, executionId, ActionErrorCategory.FILESYSTEM_FAILURE, "The exact target did not verify as a directory after creation.", app.executionEventObserver)
                    }
                }
                TermuxCreateDirectoryPhase.CLASSIFY_CREATE_FAILURE -> {
                    val type = result.stdout.trim()
                    if (result.exitCode == 0 && type.isNotBlank()) {
                        fail(repository, executionId, ActionErrorCategory.CONFLICT, "A filesystem object already exists at the requested target.", app.executionEventObserver)
                    } else {
                        fail(repository, executionId, ActionErrorCategory.FILESYSTEM_FAILURE, "Termux could not create the requested directory.", app.executionEventObserver)
                    }
                }
            }
        }

        internal fun markUnknown(
            repository: DirectoryExecutionRepository,
            id: ExecutionId,
            reason: String,
            eventObserver: org.atlas.prototype.observability.ExecutionEventObserver = org.atlas.prototype.observability.NoOpExecutionEventObserver,
            dispatchState: DispatchState = DispatchState.ACKNOWLEDGED
        ) {
            val current = repository.get(id) ?: return
            val next = DirectoryExecutionReducer.apply(current, DirectoryExecutionEvent.OutcomeUncertain(id, reason))
            if (next != current && repository.update(next)) {
                SafeExecutionEventEmitter(eventObserver).emit(
                    id.value, EventType.EXECUTION_PHASE_CHANGED, ComponentCode.TERMUX_ADAPTER,
                    EventPhase.UNKNOWN, EventOutcome.UNKNOWN, ExecutionPhase.TERMINAL,
                    dispatchState, EventSeverity.WARNING
                )
            }
        }

        private fun isSingleDirectoryName(name: String): Boolean =
            name.isNotBlank() && name != "." && name != ".." &&
                name.none { it == '/' || it == '\\' || it.isISOControl() }

        private fun fail(
            repository: DirectoryExecutionRepository,
            id: ExecutionId,
            category: ActionErrorCategory,
            message: String,
            eventObserver: org.atlas.prototype.observability.ExecutionEventObserver = org.atlas.prototype.observability.NoOpExecutionEventObserver
        ) {
            val current = repository.get(id) ?: return
            val next = DirectoryExecutionReducer.apply(
                current,
                DirectoryExecutionEvent.CompletionFailed(
                    id,
                    ActionError(category, ActionErrorSource.RUNTIME, message)
                )
            )
            if (next != current && repository.update(next)) {
                SafeExecutionEventEmitter(eventObserver).emit(
                    id.value, EventType.EXECUTION_FAILED, ComponentCode.TERMUX_ADAPTER,
                    EventPhase.FAILED, EventOutcome.FAILURE, ExecutionPhase.TERMINAL,
                    DispatchState.ACKNOWLEDGED, EventSeverity.ERROR
                )
            }
        }

        @Suppress("DEPRECATION")
        private fun packageInfoOrNull(pm: PackageManager, packageName: String) = try {
            if (Build.VERSION.SDK_INT >= 33) pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            else pm.getPackageInfo(packageName, 0)
        } catch (_: PackageManager.NameNotFoundException) { null }

        @Suppress("DEPRECATION")
        private fun resolveServiceOrNull(pm: PackageManager, intent: Intent) =
            if (Build.VERSION.SDK_INT >= 33) pm.resolveService(intent, PackageManager.ResolveInfoFlags.of(0))
            else pm.resolveService(intent, 0)

        const val ACTION_G2_RESULT = "org.atlas.prototype.action.G2_TERMUX_RESULT"
        const val EXTRA_G2_EXECUTION_ID = "org.atlas.prototype.extra.G2_EXECUTION_ID"
        const val EXTRA_G2_PHASE = "org.atlas.prototype.extra.G2_PHASE"
        const val EXTRA_G2_RESULT_DIRECTORY_ID = "org.atlas.prototype.extra.G2_RESULT_DIRECTORY_ID"
    }
}

internal data class ParsedCommandResult(val exitCode: Int, val stdout: String)

internal object TermuxCommandResultParser {
    fun parse(raw: String, expectedResultDirectoryId: String? = null): ParsedCommandResult? {
        if (expectedResultDirectoryId != null) {
            val actualId = Regex("(?m)^Execution ID: ([0-9a-fA-F-]{36})\\s*$")
                .find(raw)?.groupValues?.get(1)
            if (actualId != expectedResultDirectoryId) return null
        }
        val exit = Regex("(?m)^Exit code: (-?\\d+)\\s*$").find(raw)?.groupValues?.get(1)?.toIntOrNull()
            ?: return null
        val stdoutMarker = Regex("(?m)^\\n?stdout:\\n").find(raw)
        val stderrMarker = Regex("(?m)^\\n?stderr:\\n").find(raw)
        val messageMarker = Regex("(?m)^\\nTermux message:").find(raw)
        val start = stdoutMarker?.range?.last?.plus(1)
        val end = listOfNotNull(stderrMarker?.range?.first, messageMarker?.range?.first)
            .filter { marker -> start != null && marker >= start }
            .minOrNull() ?: raw.length
        val stdout = if (start != null && end >= start) raw.substring(start, end).trimEnd() else ""
        return ParsedCommandResult(exit, stdout)
    }
}
