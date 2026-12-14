package org.atlas.prototype.infrastructure.termux

import org.atlas.prototype.domain.files.*
import org.atlas.prototype.infrastructure.persistence.*

object G2TermuxProtocol {
    const val CALLBACK_ACTION = "org.atlas.prototype.action.G2_TERMUX_RESULT"
    const val ACTION_TYPE = CREATE_DIRECTORY_ACTION_TYPE
    const val FIXTURE_REFERENCE_ID = "atlas-g2-createdirectory-fixture"
    const val FIXTURE_PARENT_PATH = "/data/data/com.termux/files/home/atlas-g2-createdirectory-fixture"
    const val RESULTS_ROOT_PATH = "/storage/emulated/0/Documents/AtlasResults"
    const val MARKER_FILE = "atlas-g2-result"
    const val MARKER_VERSION = "ATLAS_G2_RESULT_V1"
    const val PARENT_PREFLIGHT = "PARENT_PREFLIGHT"
    const val CREATE = "CREATE"
    const val VERIFY = "VERIFY"
    const val TERMUX_BASH = "/data/data/com.termux/files/usr/bin/bash"
}

data class G2ResultDirectory(val id: String, val absolutePath: String)

fun interface G2ResultDirectoryAllocator {
    fun allocate(executionId: String, phase: String): G2ResultDirectory?
}

data class G2TermuxCommand(
    val executionId: String,
    val phase: String,
    val resultDirectoryId: String,
    val resultDirectoryPath: String,
    val callbackAction: String,
    val executable: String,
    val arguments: List<String>,
    val workingDirectory: String
)

enum class G2TermuxTransportReceipt { ACCEPTED, REJECTED_BEFORE_IPC, UNKNOWN }

sealed interface G2TermuxTransportPreparation {
    data object Ready : G2TermuxTransportPreparation
    data class RejectedBeforeIpc(val reason: String) : G2TermuxTransportPreparation
}

fun interface G2TermuxCommandTransport {
    /**
     * Sends one already-prepared command. Once this method is entered, failures are conservative:
     * the caller must not assume Termux did not receive the request.
     */
    fun dispatch(command: G2TermuxCommand): G2TermuxTransportReceipt

    /**
     * Checks local prerequisites and prepares callback resources without crossing the Termux IPC
     * boundary. A rejection here must prove that no RUN_COMMAND request was sent.
     */
    fun prepare(command: G2TermuxCommand): G2TermuxTransportPreparation =
        G2TermuxTransportPreparation.Ready

    /** Releases an inert prepared callback resource when durable intent registration fails. */
    fun discardPrepared(command: G2TermuxCommand) = Unit
}

fun interface G2TermuxPhaseContinuation {
    fun dispatchNext(executionId: String, phase: String, eventSink: DirectoryExecutionEventSink): Boolean
}

/** Fixed fixture-only adapter. A phase intent is durable before transport; it is never redispatched. */
class G2TermuxCreateDirectoryAdapter(
    private val store: G2ExecutionStore,
    private val resultDirectories: G2ResultDirectoryAllocator,
    private val transport: G2TermuxCommandTransport,
    private val nowEpochMillis: () -> Long = System::currentTimeMillis,
    private val timeoutScheduler: G2PhaseTimeoutScheduler = NoOpG2PhaseTimeoutScheduler
) : AsyncDirectoryCreationPort, G2TermuxPhaseContinuation {

    override fun dispatch(request: DirectoryCreationRequest, eventSink: DirectoryExecutionEventSink): DirectoryDispatchReceipt {
        val execution = store.get(request.executionId)
            ?: return DirectoryDispatchReceipt.Rejected("The durable G2 execution record is missing.")
        val snapshot = DirectoryExecutionRequestSnapshot(
            request.parent.referenceId, request.parent.kind, request.parent.provenance,
            request.directoryName, request.conflictPolicy
        )
        if (execution.request != snapshot || !isApprovedRequest(request)) {
            return DirectoryDispatchReceipt.Rejected("The request does not match the approved G2 fixture contract.")
        }
        return dispatchPhase(request.executionId.value, G2TermuxProtocol.PARENT_PREFLIGHT, eventSink, true)
    }

    override fun dispatchNext(executionId: String, phase: String, eventSink: DirectoryExecutionEventSink): Boolean =
        dispatchPhase(executionId, phase, eventSink, false) == DirectoryDispatchReceipt.Accepted

    private fun dispatchPhase(
        executionId: String,
        phase: String,
        eventSink: DirectoryExecutionEventSink,
        initial: Boolean
    ): DirectoryDispatchReceipt {
        val execution = store.get(ExecutionId(executionId))
            ?: return rejectOrFail(executionId, eventSink, initial, "The durable G2 execution record is missing.")
        val snapshot = execution.request
            ?: return rejectOrFail(executionId, eventSink, initial, "The durable G2 request snapshot is missing.")
        val request = DirectoryCreationRequest(
            execution.executionId,
            ParentLocationRef(snapshot.parentReferenceId, snapshot.parentKind, snapshot.parentProvenance),
            snapshot.directoryName,
            snapshot.conflictPolicy
        )
        if (!isApprovedRequest(request) || phase !in setOf(
                G2TermuxProtocol.PARENT_PREFLIGHT, G2TermuxProtocol.CREATE, G2TermuxProtocol.VERIFY
            )
        ) return rejectOrFail(executionId, eventSink, initial, "Unsupported G2 phase or fixture reference.")

        val resultDirectory = resultDirectories.allocate(executionId, phase)
            ?: return rejectOrFail(executionId, eventSink, initial, "A unique result directory could not be allocated.")
        if (!isSafeResultDirectory(resultDirectory)) {
            return rejectOrFail(executionId, eventSink, initial, "The result directory is outside the approved result root.")
        }

        val command = buildCommand(request, phase, resultDirectory)
        val preparation = try {
            transport.prepare(command)
        } catch (_: Exception) {
            G2TermuxTransportPreparation.RejectedBeforeIpc(
                "Termux transport prerequisites could not be established."
            )
        }
        if (preparation is G2TermuxTransportPreparation.RejectedBeforeIpc) {
            return rejectOrFail(executionId, eventSink, initial, preparation.reason)
        }

        val intent = G2PhaseDispatchIntent(
            executionId, phase, resultDirectory.id, G2TermuxProtocol.CALLBACK_ACTION, nowEpochMillis()
        )
        when (store.recordPhaseDispatchIntent(intent)) {
            G2PhaseIntentRegistration.REGISTERED -> Unit
            G2PhaseIntentRegistration.ALREADY_REGISTERED -> {
                runCatching { transport.discardPrepared(command) }
                eventSink.emit(DirectoryExecutionEvent.OutcomeUncertain(
                    ExecutionId(executionId), "A durable phase intent already exists; redispatch is forbidden."
                ))
                return DirectoryDispatchReceipt.Accepted
            }
            else -> {
                runCatching { transport.discardPrepared(command) }
                return rejectOrFail(executionId, eventSink, initial, "The G2 phase intent was not newly registered.")
            }
        }

        val timeoutArmed = try {
            timeoutScheduler.arm(executionId, phase) {
                val expected = store.getExpectedPhase(executionId)
                val current = store.get(ExecutionId(executionId))
                if (expected?.phase == phase &&
                    expected.resultDirectoryId == resultDirectory.id &&
                    current?.status != DirectoryExecutionStatus.SUCCEEDED &&
                    current?.status != DirectoryExecutionStatus.FAILED
                ) {
                    eventSink.emit(DirectoryExecutionEvent.OutcomeUncertain(
                        ExecutionId(executionId),
                        "G2 phase $phase exceeded its callback timeout; automatic redispatch is forbidden."
                    ))
                }
            }
        } catch (_: Exception) {
            false
        }
        if (!timeoutArmed) {
            runCatching { timeoutScheduler.cancel(executionId, phase) }
            runCatching { transport.discardPrepared(command) }
            eventSink.emit(DirectoryExecutionEvent.OutcomeUncertain(
                ExecutionId(executionId),
                "A durable G2 phase intent exists, but its timeout could not be armed; no transport dispatch was attempted."
            ))
            return DirectoryDispatchReceipt.Accepted
        }

        val receipt = try {
            transport.dispatch(command)
        } catch (_: Exception) {
            G2TermuxTransportReceipt.UNKNOWN
        }
        return when (receipt) {
            G2TermuxTransportReceipt.ACCEPTED -> DirectoryDispatchReceipt.Accepted
            G2TermuxTransportReceipt.REJECTED_BEFORE_IPC -> {
                runCatching { timeoutScheduler.cancel(executionId, phase) }
                if (initial) DirectoryDispatchReceipt.Rejected("Termux rejected the request before IPC dispatch.")
                else {
                    eventSink.emit(DirectoryExecutionEvent.OutcomeUncertain(
                        ExecutionId(executionId),
                        "The next phase was rejected before IPC, but an earlier phase may already have mutated the fixture. G2 phase=$phase"
                    ))
                    DirectoryDispatchReceipt.Accepted
                }
            }
            G2TermuxTransportReceipt.UNKNOWN -> {
                eventSink.emit(DirectoryExecutionEvent.OutcomeUncertain(
                    ExecutionId(executionId), "The RUN_COMMAND dispatch receipt is ambiguous; automatic retry is forbidden."
                ))
                DirectoryDispatchReceipt.Accepted
            }
        }
    }

    private fun rejectOrFail(id: String, sink: DirectoryExecutionEventSink, initial: Boolean, reason: String): DirectoryDispatchReceipt {
        if (initial) return DirectoryDispatchReceipt.Rejected(reason)
        // A later-phase failure cannot prove that an earlier phase had no side effect.
        sink.emit(DirectoryExecutionEvent.OutcomeUncertain(ExecutionId(id), reason))
        return DirectoryDispatchReceipt.Accepted
    }

    private fun isApprovedRequest(request: DirectoryCreationRequest): Boolean =
        CreateDirectoryValidator().validate(
            CreateDirectoryInput(request.parent, request.directoryName, request.conflictPolicy)
        ).isValid &&
            request.parent.referenceId == G2TermuxProtocol.FIXTURE_REFERENCE_ID &&
            request.parent.kind == LocationKind.TERMUX_PATH &&
            request.parent.provenance == ContextProvenance.EXPLICIT_SELECTION &&
            request.conflictPolicy == ConflictPolicy.CREATE_ONLY

    private fun isSafeResultDirectory(directory: G2ResultDirectory): Boolean {
        val prefix = G2TermuxProtocol.RESULTS_ROOT_PATH.trimEnd('/') + "/"
        return directory.id.matches(Regex("[A-Za-z0-9._-]{8,160}")) &&
            directory.absolutePath.startsWith(prefix) &&
            !directory.absolutePath.contains("/../") &&
            !directory.absolutePath.endsWith("/..") &&
            directory.absolutePath.length > prefix.length
    }

    private fun buildCommand(
        request: DirectoryCreationRequest,
        phase: String,
        directory: G2ResultDirectory
    ): G2TermuxCommand {
        val parent = G2TermuxProtocol.FIXTURE_PARENT_PATH
        val target = parent + "/" + request.directoryName
        val script = when (phase) {
            G2TermuxProtocol.PARENT_PREFLIGHT -> PARENT_PREFLIGHT_SCRIPT
            G2TermuxProtocol.CREATE -> CREATE_SCRIPT
            G2TermuxProtocol.VERIFY -> VERIFY_SCRIPT
            else -> error("Unsupported G2 phase")
        }
        return G2TermuxCommand(
            request.executionId.value, phase, directory.id, directory.absolutePath,
            G2TermuxProtocol.CALLBACK_ACTION, G2TermuxProtocol.TERMUX_BASH,
            listOf("-c", script, "atlas-g2", parent, target, directory.absolutePath,
                request.executionId.value, phase, directory.id, G2TermuxProtocol.ACTION_TYPE),
            parent
        )
    }

    private companion object {
        // Shell source is constant. Every path and identity value is a separate positional argument.
        val PARENT_PREFLIGHT_SCRIPT = """
            if [ ! -e "$1" ]; then
              printf 'ATLAS_G2_RESULT_V1\nexecutionId=%s\nphase=%s\nresultDirectoryId=%s\nactionType=%s\nexitCode=10\nstatus=PARENT_MISSING\nparentPath=%s\ntargetPath=%s\ntargetType=\n' "$4" "$5" "$6" "$7" "$1" "$2" > "$3/atlas-g2-result"
              exit 10
            elif [ ! -d "$1" ]; then
              printf 'ATLAS_G2_RESULT_V1\nexecutionId=%s\nphase=%s\nresultDirectoryId=%s\nactionType=%s\nexitCode=11\nstatus=PARENT_NOT_DIRECTORY\nparentPath=%s\ntargetPath=%s\ntargetType=\n' "$4" "$5" "$6" "$7" "$1" "$2" > "$3/atlas-g2-result"
              exit 11
            elif [ ! -w "$1" ]; then
              printf 'ATLAS_G2_RESULT_V1\nexecutionId=%s\nphase=%s\nresultDirectoryId=%s\nactionType=%s\nexitCode=12\nstatus=PARENT_NOT_WRITABLE\nparentPath=%s\ntargetPath=%s\ntargetType=\n' "$4" "$5" "$6" "$7" "$1" "$2" > "$3/atlas-g2-result"
              exit 12
            elif [ "$(/data/data/com.termux/files/usr/bin/realpath -e -- "$1" 2>/dev/null)" != "$1" ]; then
              printf 'ATLAS_G2_RESULT_V1\nexecutionId=%s\nphase=%s\nresultDirectoryId=%s\nactionType=%s\nexitCode=13\nstatus=PARENT_PATH_MISMATCH\nparentPath=%s\ntargetPath=%s\ntargetType=\n' "$4" "$5" "$6" "$7" "$1" "$2" > "$3/atlas-g2-result"
              exit 13
            elif [ -e "$2" ] || [ -L "$2" ]; then
              printf 'ATLAS_G2_RESULT_V1\nexecutionId=%s\nphase=%s\nresultDirectoryId=%s\nactionType=%s\nexitCode=14\nstatus=TARGET_EXISTS\nparentPath=%s\ntargetPath=%s\ntargetType=\n' "$4" "$5" "$6" "$7" "$1" "$2" > "$3/atlas-g2-result"
              exit 14
            else
              printf 'ATLAS_G2_RESULT_V1\nexecutionId=%s\nphase=%s\nresultDirectoryId=%s\nactionType=%s\nexitCode=0\nstatus=PARENT_READY\nparentPath=%s\ntargetPath=%s\ntargetType=\n' "$4" "$5" "$6" "$7" "$1" "$2" > "$3/atlas-g2-result"
              exit 0
            fi
        """.trimIndent()

        val CREATE_SCRIPT = """
            if [ "$(/data/data/com.termux/files/usr/bin/realpath -e -- "$1" 2>/dev/null)" != "$1" ] ||
               [ ! -d "$1" ] || [ ! -w "$1" ]; then
              printf 'ATLAS_G2_RESULT_V1\nexecutionId=%s\nphase=%s\nresultDirectoryId=%s\nactionType=%s\nexitCode=22\nstatus=PARENT_CHANGED\nparentPath=%s\ntargetPath=%s\ntargetType=\n' "$4" "$5" "$6" "$7" "$1" "$2" > "$3/atlas-g2-result"
              exit 22
            elif [ -e "$2" ] || [ -L "$2" ]; then
              printf 'ATLAS_G2_RESULT_V1\nexecutionId=%s\nphase=%s\nresultDirectoryId=%s\nactionType=%s\nexitCode=23\nstatus=CONFLICT\nparentPath=%s\ntargetPath=%s\ntargetType=\n' "$4" "$5" "$6" "$7" "$1" "$2" > "$3/atlas-g2-result"
              exit 23
            elif /data/data/com.termux/files/usr/bin/mkdir -- "$2"; then
              printf 'ATLAS_G2_RESULT_V1\nexecutionId=%s\nphase=%s\nresultDirectoryId=%s\nactionType=%s\nexitCode=0\nstatus=CREATED\nparentPath=%s\ntargetPath=%s\ntargetType=\n' "$4" "$5" "$6" "$7" "$1" "$2" > "$3/atlas-g2-result"
              exit 0
            else
              printf 'ATLAS_G2_RESULT_V1\nexecutionId=%s\nphase=%s\nresultDirectoryId=%s\nactionType=%s\nexitCode=21\nstatus=CREATE_FAILED\nparentPath=%s\ntargetPath=%s\ntargetType=\n' "$4" "$5" "$6" "$7" "$1" "$2" > "$3/atlas-g2-result"
              exit 21
            fi
        """.trimIndent()

        val VERIFY_SCRIPT = """
            if [ "$(/data/data/com.termux/files/usr/bin/realpath -e -- "$1" 2>/dev/null)" != "$1" ]; then
              printf 'ATLAS_G2_RESULT_V1\nexecutionId=%s\nphase=%s\nresultDirectoryId=%s\nactionType=%s\nexitCode=31\nstatus=PARENT_PATH_MISMATCH\nparentPath=%s\ntargetPath=%s\ntargetType=\n' "$4" "$5" "$6" "$7" "$1" "$2" > "$3/atlas-g2-result"
              exit 31
            elif [ -d "$2" ] && [ ! -L "$2" ]; then
              printf 'ATLAS_G2_RESULT_V1\nexecutionId=%s\nphase=%s\nresultDirectoryId=%s\nactionType=%s\nexitCode=0\nstatus=VERIFIED\nparentPath=%s\ntargetPath=%s\ntargetType=directory\n' "$4" "$5" "$6" "$7" "$1" "$2" > "$3/atlas-g2-result"
              exit 0
            else
              printf 'ATLAS_G2_RESULT_V1\nexecutionId=%s\nphase=%s\nresultDirectoryId=%s\nactionType=%s\nexitCode=30\nstatus=VERIFY_FAILED\nparentPath=%s\ntargetPath=%s\ntargetType=\n' "$4" "$5" "$6" "$7" "$1" "$2" > "$3/atlas-g2-result"
              exit 30
            fi
        """.trimIndent()
    }
}

data class G2TermuxCallbackEnvelope(
    val action: String?, val executionId: String?, val phase: String?, val resultDirectoryId: String?
)

data class G2TermuxResultManifest(
    val executionId: String, val phase: String, val resultDirectoryId: String,
    val actionType: String, val exitCode: Int, val status: String,
    val parentPath: String, val targetPath: String, val targetType: String
)

class G2TermuxResultParser {
    fun parse(expected: G2PhaseDispatchIntent, files: Map<String, String>): G2TermuxResultManifest? {
        val raw = files[G2TermuxProtocol.MARKER_FILE] ?: return null
        if (raw.length > 8_192) return null
        val lines = raw.trimEnd().split('\n')
        if (lines.firstOrNull() != G2TermuxProtocol.MARKER_VERSION) return null
        val fields = linkedMapOf<String, String>()
        for (line in lines.drop(1)) {
            val split = line.indexOf('=')
            if (split <= 0) return null
            if (fields.put(line.substring(0, split), line.substring(split + 1)) != null) return null
        }
        if (fields.keys != REQUIRED_FIELDS) return null
        val result = G2TermuxResultManifest(
            fields.getValue("executionId"), fields.getValue("phase"), fields.getValue("resultDirectoryId"),
            fields.getValue("actionType"), fields.getValue("exitCode").toIntOrNull() ?: return null,
            fields.getValue("status"), fields.getValue("parentPath"), fields.getValue("targetPath"),
            fields.getValue("targetType")
        )
        if (expected.expectedAction != G2TermuxProtocol.CALLBACK_ACTION ||
            result.executionId != expected.executionId || result.phase != expected.phase ||
            result.resultDirectoryId != expected.resultDirectoryId ||
            result.actionType != G2TermuxProtocol.ACTION_TYPE || result.status !in ALLOWED_STATUSES
        ) return null
        return result
    }

    private companion object {
        val REQUIRED_FIELDS = linkedSetOf(
            "executionId", "phase", "resultDirectoryId", "actionType", "exitCode",
            "status", "parentPath", "targetPath", "targetType"
        )
        val ALLOWED_STATUSES = setOf(
            "PARENT_MISSING", "PARENT_NOT_DIRECTORY", "PARENT_NOT_WRITABLE", "PARENT_PATH_MISMATCH",
            "PARENT_READY", "TARGET_EXISTS", "PARENT_CHANGED", "CREATE_FAILED", "CREATED",
            "CONFLICT", "VERIFY_FAILED", "VERIFIED"
        )
    }
}

fun interface G2ResultDirectoryAccess {
    /** Reads one exact registered directory ID; implementations must not enumerate or scan. */
    fun readExact(resultDirectoryId: String): Map<String, String>?
}

class G2RegisteredResultDirectoryResolver(
    private val store: G2ExecutionStore,
    private val access: G2ResultDirectoryAccess
) {
    fun read(intent: G2PhaseDispatchIntent): Map<String, String>? {
        val latest = store.getExpectedPhase(intent.executionId) ?: return null
        if (latest != intent || latest.resultDirectoryId != intent.resultDirectoryId) return null
        return access.readExact(intent.resultDirectoryId)
    }
}

fun interface G2PhaseTimeoutController {
    fun cancel(executionId: String, phase: String)
}

/** Arms a process-local timeout after durable intent and before RUN_COMMAND IPC. */
interface G2PhaseTimeoutScheduler : G2PhaseTimeoutController {
    fun arm(executionId: String, phase: String, onTimeout: () -> Unit): Boolean
}

private object NoOpG2PhaseTimeoutScheduler : G2PhaseTimeoutScheduler {
    override fun arm(executionId: String, phase: String, onTimeout: () -> Unit): Boolean = true
    override fun cancel(executionId: String, phase: String) = Unit
}

enum class G2CallbackDisposition {
    ACCEPTED_AND_ADVANCED, ADVANCEMENT_BLOCKED, ACCEPTED_TERMINAL, REJECTED_ACTION, REJECTED_CORRELATION,
    REJECTED_DUPLICATE_OR_STALE, RESULT_UNAVAILABLE, RESULT_INVALID, PERSISTENCE_REJECTED
}

/** Callback validation is durable and complete before timeout cancellation or result access. */
class G2TermuxCallbackReceiver(
    private val store: G2ExecutionStore,
    private val resolver: G2RegisteredResultDirectoryResolver,
    private val parser: G2TermuxResultParser,
    private val timeoutController: G2PhaseTimeoutController,
    private val continuation: G2TermuxPhaseContinuation,
    private val eventSink: DirectoryExecutionEventSink,
    private val nowEpochMillis: () -> Long = System::currentTimeMillis,
    private val onParentPreflightResult: (G2TermuxResultManifest) -> Unit = {}
) {
    fun receive(callback: G2TermuxCallbackEnvelope): G2CallbackDisposition {
        if (callback.action != G2TermuxProtocol.CALLBACK_ACTION) return G2CallbackDisposition.REJECTED_ACTION
        val id = callback.executionId?.takeIf { it.isNotBlank() } ?: return G2CallbackDisposition.REJECTED_CORRELATION
        val phase = callback.phase?.takeIf { it.isNotBlank() } ?: return G2CallbackDisposition.REJECTED_CORRELATION
        val directoryId = callback.resultDirectoryId?.takeIf { it.isNotBlank() } ?: return G2CallbackDisposition.REJECTED_CORRELATION
        val expected = store.getExpectedPhase(id) ?: return G2CallbackDisposition.REJECTED_CORRELATION
        if (phase !in setOf(G2TermuxProtocol.PARENT_PREFLIGHT, G2TermuxProtocol.CREATE, G2TermuxProtocol.VERIFY)) {
            return G2CallbackDisposition.REJECTED_CORRELATION
        }
        if (expected.executionId != id || expected.phase != phase ||
            expected.resultDirectoryId != directoryId || expected.expectedAction != callback.action
        ) return G2CallbackDisposition.REJECTED_CORRELATION

        val accepted = store.acceptPhaseCallback(
            G2PhaseCallback(id, phase, directoryId, callback.action), nowEpochMillis()
        )
        if (accepted != G2PhaseCallbackAcceptance.ACCEPTED) return G2CallbackDisposition.REJECTED_DUPLICATE_OR_STALE

        // No timeout, result, projection, or phase mutation occurs before the persisted full-tuple check.
        timeoutController.cancel(id, phase)
        val files = resolver.read(expected)
        if (files == null) {
            eventSink.emit(DirectoryExecutionEvent.OutcomeUncertain(
                ExecutionId(id), "The exact registered G2 result directory is unavailable."
            ))
            return G2CallbackDisposition.RESULT_UNAVAILABLE
        }
        val manifest = parser.parse(expected, files)
        if (manifest == null) {
            eventSink.emit(DirectoryExecutionEvent.OutcomeUncertain(
                ExecutionId(id), "The G2 result marker is missing, malformed, or mismatched."
            ))
            return G2CallbackDisposition.RESULT_INVALID
        }
        val execution = store.get(ExecutionId(id)) ?: return G2CallbackDisposition.PERSISTENCE_REJECTED
        val request = execution.request ?: run {
            eventSink.emit(DirectoryExecutionEvent.OutcomeUncertain(
                ExecutionId(id), "The durable G2 request snapshot is missing."
            ))
            return G2CallbackDisposition.RESULT_INVALID
        }
        if (request.parentReferenceId != G2TermuxProtocol.FIXTURE_REFERENCE_ID ||
            request.parentKind != LocationKind.TERMUX_PATH ||
            request.parentProvenance != ContextProvenance.EXPLICIT_SELECTION ||
            request.conflictPolicy != ConflictPolicy.CREATE_ONLY
        ) {
            eventSink.emit(DirectoryExecutionEvent.OutcomeUncertain(
                ExecutionId(id), "The persisted request does not match the approved G2 fixture."
            ))
            return G2CallbackDisposition.RESULT_INVALID
        }

        val parent = G2TermuxProtocol.FIXTURE_PARENT_PATH
        val target = parent + "/" + request.directoryName
        if (manifest.parentPath != parent || manifest.targetPath != target) {
            eventSink.emit(DirectoryExecutionEvent.OutcomeUncertain(
                ExecutionId(id), "The result does not identify the exact expected parent and target."
            ))
            return G2CallbackDisposition.RESULT_INVALID
        }
        return when (phase) {
            G2TermuxProtocol.PARENT_PREFLIGHT -> when {
                manifest.status == "PARENT_READY" && manifest.exitCode == 0 -> {
                    if (!resolvePhase(expected)) return G2CallbackDisposition.PERSISTENCE_REJECTED
                    runCatching { onParentPreflightResult(manifest) }
                    if (continuation.dispatchNext(id, G2TermuxProtocol.CREATE, eventSink)) {
                        G2CallbackDisposition.ACCEPTED_AND_ADVANCED
                    } else {
                        eventSink.emit(DirectoryExecutionEvent.OutcomeUncertain(
                            ExecutionId(id), "The next G2 phase was not dispatched because the runtime advancement gate is closed."
                        ))
                        G2CallbackDisposition.ADVANCEMENT_BLOCKED
                    }
                }
                manifest.status == "TARGET_EXISTS" && manifest.exitCode == 14 -> {
                    if (!resolvePhase(expected)) return G2CallbackDisposition.PERSISTENCE_REJECTED
                    runCatching { onParentPreflightResult(manifest) }
                    eventSink.emit(DirectoryExecutionEvent.CompletionFailed(
                        ExecutionId(id), ActionError(ActionErrorCategory.CONFLICT, ActionErrorSource.RUNTIME,
                            "A folder with that name already exists.")
                    ))
                    G2CallbackDisposition.ACCEPTED_TERMINAL
                }
                manifest.status in setOf("PARENT_MISSING", "PARENT_NOT_DIRECTORY", "PARENT_NOT_WRITABLE", "PARENT_PATH_MISMATCH") &&
                    manifest.exitCode in setOf(10, 11, 12, 13) -> {
                    if (!resolvePhase(expected)) return G2CallbackDisposition.PERSISTENCE_REJECTED
                    runCatching { onParentPreflightResult(manifest) }
                    eventSink.emit(DirectoryExecutionEvent.CompletionFailed(
                        ExecutionId(id), ActionError(ActionErrorCategory.FILESYSTEM_FAILURE, ActionErrorSource.RUNTIME,
                            "The approved G2 parent failed its read-only preflight.", manifest.status)
                    ))
                    G2CallbackDisposition.ACCEPTED_TERMINAL
                }
                else -> {
                    eventSink.emit(DirectoryExecutionEvent.OutcomeUncertain(
                        ExecutionId(id), "Parent preflight did not establish a safe writable fixture."
                    ))
                    G2CallbackDisposition.RESULT_INVALID
                }
            }
            G2TermuxProtocol.CREATE -> when {
                manifest.status == "CREATED" && manifest.exitCode == 0 -> {
                    if (!resolvePhase(expected)) return G2CallbackDisposition.PERSISTENCE_REJECTED
                    if (continuation.dispatchNext(id, G2TermuxProtocol.VERIFY, eventSink)) {
                        G2CallbackDisposition.ACCEPTED_AND_ADVANCED
                    } else {
                        eventSink.emit(DirectoryExecutionEvent.OutcomeUncertain(
                            ExecutionId(id), "The verification G2 phase was not dispatched because the runtime advancement gate is closed."
                        ))
                        G2CallbackDisposition.ADVANCEMENT_BLOCKED
                    }
                }
                manifest.status == "CONFLICT" && manifest.exitCode == 23 -> {
                    if (!resolvePhase(expected)) return G2CallbackDisposition.PERSISTENCE_REJECTED
                    eventSink.emit(DirectoryExecutionEvent.CompletionFailed(
                        ExecutionId(id), ActionError(ActionErrorCategory.CONFLICT, ActionErrorSource.RUNTIME,
                            "A folder with that name already exists.")
                    ))
                    G2CallbackDisposition.ACCEPTED_TERMINAL
                }
                else -> {
                    eventSink.emit(DirectoryExecutionEvent.OutcomeUncertain(
                        ExecutionId(id), "The CREATE result is not an unambiguous success or conflict."
                    ))
                    G2CallbackDisposition.RESULT_INVALID
                }
            }
            G2TermuxProtocol.VERIFY -> {
                if (manifest.status == "VERIFIED" && manifest.exitCode == 0 && manifest.targetType == "directory") {
                    if (!resolvePhase(expected)) return G2CallbackDisposition.PERSISTENCE_REJECTED
                    eventSink.emit(DirectoryExecutionEvent.CompletionVerified(
                        ExecutionId(id), CreatedLocationRef(target, LocationKind.TERMUX_PATH)
                    ))
                    G2CallbackDisposition.ACCEPTED_TERMINAL
                } else {
                    eventSink.emit(DirectoryExecutionEvent.OutcomeUncertain(
                        ExecutionId(id), "Exact-target verification did not prove the expected directory."
                    ))
                    G2CallbackDisposition.RESULT_INVALID
                }
            }
            else -> G2CallbackDisposition.REJECTED_CORRELATION
        }
    }

    private fun resolvePhase(intent: G2PhaseDispatchIntent): Boolean =
        store.markPhaseResolved(
            intent.executionId, intent.phase, intent.resultDirectoryId, nowEpochMillis()
        ) == G2PhaseResolution.RESOLVED
}
