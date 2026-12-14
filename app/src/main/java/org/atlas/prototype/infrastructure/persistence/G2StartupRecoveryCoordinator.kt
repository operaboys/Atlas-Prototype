package org.atlas.prototype.infrastructure.persistence

import org.atlas.prototype.domain.files.*
import org.atlas.prototype.infrastructure.termux.G2RegisteredResultDirectoryResolver
import org.atlas.prototype.infrastructure.termux.G2TermuxProtocol
import org.atlas.prototype.infrastructure.termux.G2TermuxResultParser

/**
 * G2-only startup reconciliation. It requires the G2 store type, never opens a database,
 * never dispatches/retries, and reads only the exact result directory registered for a known phase.
 */
class G2StartupRecoveryCoordinator(
    private val store: G2ExecutionStore,
    private val resultResolver: G2RegisteredResultDirectoryResolver,
    private val resultParser: G2TermuxResultParser,
    private val nowEpochMillis: () -> Long = System::currentTimeMillis
) {
    data class Report(
        val inspected: Int,
        val notStarted: Int,
        val markedUnknown: Int,
        val alreadyUnknown: Int,
        val correlatedResults: Int,
        val reconciledSuccess: Int,
        val reconciledFailure: Int,
        val persistenceFailures: Int
    )

    fun recover(): Report {
        val pending = store.getUnfinished()
        var notStarted = 0
        var markedUnknown = 0
        var alreadyUnknown = 0
        var correlatedResults = 0
        var reconciledSuccess = 0
        var reconciledFailure = 0
        var persistenceFailures = 0

        for (original in pending) {
            val expected = store.getExpectedPhase(original.executionId.value)
            if (expected == null) {
                if (original.status == DirectoryExecutionStatus.PREPARED) {
                    // No durable phase intent means no G2 phase crossed the IPC boundary.
                    notStarted++
                } else if (markUnknown(original)) {
                    markedUnknown++
                } else {
                    persistenceFailures++
                }
                continue
            }

            val manifest = resultResolver.read(expected)?.let { resultParser.parse(expected, it) }
            if (manifest != null && isExactTarget(original, manifest.parentPath, manifest.targetPath)) {
                correlatedResults++
                val verified = expected.phase == G2TermuxProtocol.VERIFY &&
                    manifest.status == "VERIFIED" && manifest.exitCode == 0 &&
                    manifest.targetType == "directory"
                val missingParent = expected.phase == G2TermuxProtocol.PARENT_PREFLIGHT &&
                    manifest.status == "PARENT_MISSING" && manifest.exitCode == 10 &&
                    store.getPhaseIntents(original.executionId.value).none {
                        it.phase == G2TermuxProtocol.CREATE
                    }
                val preflightConflict = expected.phase == G2TermuxProtocol.PARENT_PREFLIGHT &&
                    manifest.status == "TARGET_EXISTS" && manifest.exitCode == 14
                val createConflict = expected.phase == G2TermuxProtocol.CREATE &&
                    manifest.status == "CONFLICT" && manifest.exitCode == 23

                when {
                    verified -> {
                        if (consumeRecoveredResult(expected) && markSuccess(original, manifest.targetPath)) {
                            reconciledSuccess++
                        } else {
                            persistenceFailures++
                        }
                        continue
                    }
                    missingParent -> {
                        if (consumeRecoveredResult(expected) &&
                            markFailure(original, "The approved G2 parent directory is missing.")
                        ) reconciledFailure++ else persistenceFailures++
                        continue
                    }
                    preflightConflict || createConflict -> {
                        if (consumeRecoveredResult(expected) &&
                            markFailure(original, "A folder with that name already exists.", ActionErrorCategory.CONFLICT)
                        ) reconciledFailure++ else persistenceFailures++
                        continue
                    }
                }
            }

            if (original.status == DirectoryExecutionStatus.UNKNOWN) {
                alreadyUnknown++
            } else if (markUnknown(original)) {
                markedUnknown++
            } else {
                persistenceFailures++
            }
        }

        return Report(
            inspected = pending.size,
            notStarted = notStarted,
            markedUnknown = markedUnknown,
            alreadyUnknown = alreadyUnknown,
            correlatedResults = correlatedResults,
            reconciledSuccess = reconciledSuccess,
            reconciledFailure = reconciledFailure,
            persistenceFailures = persistenceFailures
        )
    }

    private fun isExactTarget(execution: DirectoryExecution, parentPath: String, targetPath: String): Boolean {
        val request = execution.request ?: return false
        if (request.parentReferenceId != G2TermuxProtocol.FIXTURE_REFERENCE_ID ||
            request.parentKind != LocationKind.TERMUX_PATH ||
            request.parentProvenance != ContextProvenance.EXPLICIT_SELECTION ||
            request.conflictPolicy != ConflictPolicy.CREATE_ONLY
        ) return false
        val expectedParent = G2TermuxProtocol.FIXTURE_PARENT_PATH
        return parentPath == expectedParent && targetPath == expectedParent + "/" + request.directoryName
    }

    private fun consumeRecoveredResult(intent: G2PhaseDispatchIntent): Boolean {
        // Recovery is not a synthetic callback. It resolves the phase through its own
        // persistence operation only after the exact registered result marker is validated.
        val resolved = store.markPhaseResolvedFromRecovery(
            intent.executionId, intent.phase, intent.resultDirectoryId, nowEpochMillis()
        )
        return resolved == G2PhaseResolution.RESOLVED || resolved == G2PhaseResolution.ALREADY_RESOLVED
    }

    private fun markUnknown(execution: DirectoryExecution): Boolean {
        val current = store.get(execution.executionId) ?: return false
        if (current.status == DirectoryExecutionStatus.UNKNOWN) return true
        if (current.status != DirectoryExecutionStatus.PREPARED &&
            current.status != DirectoryExecutionStatus.DISPATCHED
        ) return false
        val next = DirectoryExecutionReducer.apply(
            current,
            DirectoryExecutionEvent.OutcomeUncertain(
                current.executionId,
                "G2 startup recovery found an unresolved phase; automatic redispatch is forbidden."
            )
        )
        return next != current && store.update(next)
    }

    private fun markSuccess(execution: DirectoryExecution, targetPath: String): Boolean {
        var current = store.get(execution.executionId) ?: return false
        if (current.status == DirectoryExecutionStatus.PREPARED) {
            val unknown = DirectoryExecutionReducer.apply(
                current,
                DirectoryExecutionEvent.OutcomeUncertain(
                    current.executionId, "Recovered from exact, correlated G2 verification evidence."
                )
            )
            if (unknown == current || !store.update(unknown)) return false
            current = store.get(execution.executionId) ?: return false
        }
        val success = DirectoryExecutionReducer.apply(
            current,
            DirectoryExecutionEvent.CompletionVerified(
                current.executionId, CreatedLocationRef(targetPath, LocationKind.TERMUX_PATH)
            )
        )
        return success != current && store.update(success)
    }

    private fun markFailure(
        execution: DirectoryExecution,
        message: String,
        category: ActionErrorCategory = ActionErrorCategory.FILESYSTEM_FAILURE
    ): Boolean {
        var current = store.get(execution.executionId) ?: return false
        if (current.status == DirectoryExecutionStatus.PREPARED) {
            val unknown = DirectoryExecutionReducer.apply(
                current,
                DirectoryExecutionEvent.OutcomeUncertain(
                    current.executionId, "Recovered a definitive result from its exact registered phase directory."
                )
            )
            if (unknown == current || !store.update(unknown)) return false
            current = store.get(execution.executionId) ?: return false
        }
        val failure = DirectoryExecutionReducer.apply(
            current,
            DirectoryExecutionEvent.CompletionFailed(
                current.executionId,
                ActionError(category, ActionErrorSource.RUNTIME, message)
            )
        )
        return failure != current && store.update(failure)
    }
}
