package org.atlas.prototype.observability.producer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.atlas.prototype.infrastructure.persistence.Experiment5ExecutionCommitResult
import org.atlas.prototype.infrastructure.persistence.Experiment5ExecutionPersistence
import org.atlas.prototype.infrastructure.persistence.Experiment5ExecutionReadResult
import org.atlas.prototype.TermuxResultFileInspection
import org.atlas.prototype.infrastructure.persistence.Experiment5ExecutionEntity
import java.util.UUID

internal sealed interface Experiment5DurableObservationResult {
    data class Committed(val execution: Experiment5ExecutionEntity) : Experiment5DurableObservationResult
    data class NoChange(val execution: Experiment5ExecutionEntity) : Experiment5DurableObservationResult
    data object Missing : Experiment5DurableObservationResult
    data object Failed : Experiment5DurableObservationResult
    data class NotCommitted(val result: Experiment5ExecutionCommitResult) : Experiment5DurableObservationResult
}

internal sealed interface Experiment5DurableDispatchResult {
    data class BlockedBeforeDispatch(
        val stage: Stage,
        val persistenceResult: Experiment5ExecutionCommitResult
    ) : Experiment5DurableDispatchResult

    data class Completed(
        val dispatchResult: Experiment5DispatchResult,
        val execution: org.atlas.prototype.infrastructure.persistence.Experiment5ExecutionEntity
    ) : Experiment5DurableDispatchResult

    data class InvokedButNotRecorded(
        val dispatchResult: Experiment5DispatchResult,
        val persistenceResult: Experiment5ExecutionCommitResult
    ) : Experiment5DurableDispatchResult

    enum class Stage { PREPARING, DISPATCH_INTENT }
}

/**
 * Testable, suspend persistence gate for the canonical dispatch boundary.
 *
 * The coordinator commits PREPARING before preflight. This gate then commits
 * DISPATCH_INTENT and its Outbox row before invoking external dispatch. A failure
 * after dispatch invocation is reported distinctly and never causes command replay.
 */
internal class Experiment5DurableDispatchGate(
    private val persistence: Experiment5ExecutionPersistence,
    private val reducer: Experiment5ExecutionTransitionReducer,
    private val onOutboxChanged: () -> Unit = {}
) {
    private fun signalOutboxChanged() {
        runCatching { onOutboxChanged() }
    }

    /**
     * Scans every non-terminal Projection, inspects its matching typed Result File,
     * and applies authoritative terminal evidence or the accepted restart reducer.
     * This method never calls a dispatcher or replays a Termux command.
     * Returns null on a failed scan/read/commit, otherwise the number of changed rows.
     */
    suspend fun recoverUnfinished(
        inspectResultFile: suspend (String) -> TermuxResultFileInspection? = { null }
    ): Int? {
        val candidates = persistence.getNonTerminal() ?: return null
        var recovered = 0
        for (candidate in candidates) {
            val lock = executionLocks[(candidate.executionId.hashCode() and Int.MAX_VALUE) % executionLocks.size]
            val result = lock.withLock {
                val current = when (val read = persistence.get(candidate.executionId)) {
                    is Experiment5ExecutionReadResult.Found -> read.execution
                    Experiment5ExecutionReadResult.Missing -> return@withLock true
                    Experiment5ExecutionReadResult.Failed -> return@withLock false
                }
                val inspection = try {
                    inspectResultFile(current.executionId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                val transition = inspection?.let { reducer.resultFileRecovered(current, it) }
                    ?: reducer.recoveredAfterProcessRestart(current)
                    ?: return@withLock true
                when (persistence.transition(current.revision, transition.execution, transition.event)) {
                    is Experiment5ExecutionCommitResult.Committed -> {
                        recovered++
                        true
                    }
                    else -> false
                }
            }
            if (!result) return null
        }
        return recovered
    }

    private val executionLocks = Array(64) { Mutex() }

    suspend fun beginPreparing(executionId: UUID): Experiment5ExecutionCommitResult {
        val lock = executionLocks[(executionId.hashCode() and Int.MAX_VALUE) % executionLocks.size]
        return lock.withLock {
            val initial = reducer.initial(executionId)
            persistence.create(initial.execution, initial.event)
        }
    }

    suspend fun rejectPreflight(
        executionId: UUID,
        diagnosticCode: org.atlas.prototype.observability.taxonomy.DiagnosticCode
    ): Experiment5ExecutionCommitResult {
        val lock = executionLocks[(executionId.hashCode() and Int.MAX_VALUE) % executionLocks.size]
        return lock.withLock {
            val current = when (val read = persistence.get(executionId.toString())) {
                is Experiment5ExecutionReadResult.Found -> read.execution
                Experiment5ExecutionReadResult.Missing -> return@withLock Experiment5ExecutionCommitResult.Conflict
                Experiment5ExecutionReadResult.Failed -> return@withLock Experiment5ExecutionCommitResult.Failed
            }
            val transition = reducer.preflightRejected(current, diagnosticCode)
                ?: return@withLock Experiment5ExecutionCommitResult.Conflict
            when (val result = persistence.transition(current.revision, transition.execution, transition.event)) {
                is Experiment5ExecutionCommitResult.Committed -> {
                    signalOutboxChanged()
                    result
                }
                else -> result
            }
        }
    }

    suspend fun callbackReceived(
        executionId: UUID,
        exitCode: Int?,
        termuxErrorCode: Int? = null,
        termuxErrorMessage: String? = null
    ): Experiment5DurableObservationResult = applyObservation(executionId) {
        reducer.callbackReceived(it, exitCode, termuxErrorCode, termuxErrorMessage)
    }

    suspend fun timedOut(
        executionId: UUID,
        timeoutMs: Long
    ): Experiment5DurableObservationResult = applyObservation(executionId) {
        reducer.timedOut(it, timeoutMs)
    }

    suspend fun resultFileRecovered(
        executionId: UUID,
        inspection: TermuxResultFileInspection
    ): Experiment5DurableObservationResult = applyObservation(executionId) {
        reducer.resultFileRecovered(it, inspection)
    }

    private suspend fun applyObservation(
        executionId: UUID,
        reduce: (Experiment5ExecutionEntity) -> Experiment5ProjectionTransition?
    ): Experiment5DurableObservationResult {
        val lock = executionLocks[(executionId.hashCode() and Int.MAX_VALUE) % executionLocks.size]
        return lock.withLock {
            val current = when (val read = persistence.get(executionId.toString())) {
                is Experiment5ExecutionReadResult.Found -> read.execution
                Experiment5ExecutionReadResult.Missing -> return@withLock Experiment5DurableObservationResult.Missing
                Experiment5ExecutionReadResult.Failed -> return@withLock Experiment5DurableObservationResult.Failed
            }
            val transition = reduce(current)
                ?: return@withLock Experiment5DurableObservationResult.NoChange(current)
            when (val result = persistence.transition(current.revision, transition.execution, transition.event)) {
                is Experiment5ExecutionCommitResult.Committed -> {
                    signalOutboxChanged()
                    Experiment5DurableObservationResult.Committed(result.execution)
                }
                else -> Experiment5DurableObservationResult.NotCommitted(result)
            }
        }
    }

    suspend fun dispatch(
        executionId: UUID,
        dispatch: () -> Experiment5DispatchResult
    ): Experiment5DurableDispatchResult {
        val lock = executionLocks[(executionId.hashCode() and Int.MAX_VALUE) % executionLocks.size]
        return lock.withLock {
            val current = when (val read = persistence.get(executionId.toString())) {
                is Experiment5ExecutionReadResult.Found -> read.execution
                Experiment5ExecutionReadResult.Missing ->
                    return@withLock Experiment5DurableDispatchResult.BlockedBeforeDispatch(
                        Experiment5DurableDispatchResult.Stage.PREPARING, Experiment5ExecutionCommitResult.Conflict
                    )
                Experiment5ExecutionReadResult.Failed ->
                    return@withLock Experiment5DurableDispatchResult.BlockedBeforeDispatch(
                        Experiment5DurableDispatchResult.Stage.PREPARING, Experiment5ExecutionCommitResult.Failed
                    )
            }
            val intent = reducer.dispatchIntent(current)
                ?: return@withLock Experiment5DurableDispatchResult.BlockedBeforeDispatch(
                    Experiment5DurableDispatchResult.Stage.DISPATCH_INTENT, Experiment5ExecutionCommitResult.Conflict
                )
            val intentCommit = persistence.transition(current.revision, intent.execution, intent.event)
            if (intentCommit !is Experiment5ExecutionCommitResult.Committed) {
                signalOutboxChanged()
                return@withLock Experiment5DurableDispatchResult.BlockedBeforeDispatch(
                    Experiment5DurableDispatchResult.Stage.DISPATCH_INTENT, intentCommit
                )
            }

            val dispatchResult = try {
                dispatch()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Experiment5DispatchResult.Rejected(securityRejection = error is SecurityException)
            }

            val finalTransition = when (dispatchResult) {
                Experiment5DispatchResult.Accepted -> reducer.dispatchAccepted(intent.execution)
                is Experiment5DispatchResult.Rejected ->
                    reducer.dispatchRejected(intent.execution, dispatchResult.securityRejection)
            } ?: run {
                signalOutboxChanged()
                return@withLock Experiment5DurableDispatchResult.InvokedButNotRecorded(
                    dispatchResult, Experiment5ExecutionCommitResult.Failed
                )
            }

            val finalCommit = persistence.transition(intent.execution.revision, finalTransition.execution, finalTransition.event)
            if (finalCommit !is Experiment5ExecutionCommitResult.Committed) {
                signalOutboxChanged()
                Experiment5DurableDispatchResult.InvokedButNotRecorded(dispatchResult, finalCommit)
            } else {
                signalOutboxChanged()
                Experiment5DurableDispatchResult.Completed(dispatchResult, finalTransition.execution)
            }
        }
    }
}
