package org.atlas.prototype.observability.producer

import org.atlas.prototype.observability.taxonomy.DiagnosticCode
import java.util.UUID

internal enum class Experiment5PreflightFailure(val diagnosticCode: DiagnosticCode) {
    RESULT_FOLDER_NOT_CONFIGURED(DiagnosticCode.INTEGRATION_CHECK_FAILED),
    TERMUX_NOT_INSTALLED(DiagnosticCode.TERMUX_UNAVAILABLE),
    RESULT_DIRECTORY_PREPARATION_FAILED(DiagnosticCode.STORAGE_WRITE_FAILED),
    RUN_COMMAND_SERVICE_UNAVAILABLE(DiagnosticCode.TERMUX_UNAVAILABLE),
    RUN_COMMAND_PERMISSION_DENIED(DiagnosticCode.PERMISSION_DENIED),
    DISPATCH_REJECTED(DiagnosticCode.DISPATCH_REJECTED),
    DISPATCH_SECURITY_REJECTED(DiagnosticCode.PERMISSION_DENIED)
}

internal sealed interface Experiment5DispatchResult {
    data object Accepted : Experiment5DispatchResult
    data class Rejected(val securityRejection: Boolean) : Experiment5DispatchResult
}

internal sealed interface Experiment5ExecutionResult {
    data object Accepted : Experiment5ExecutionResult
    data class Rejected(val failure: Experiment5PreflightFailure) : Experiment5ExecutionResult
    data class DurableBlocked(
        val stage: Experiment5DurableDispatchResult.Stage,
        val persistenceResult: org.atlas.prototype.infrastructure.persistence.Experiment5ExecutionCommitResult
    ) : Experiment5ExecutionResult
    data class InvokedButNotRecorded(
        val dispatchResult: Experiment5DispatchResult
    ) : Experiment5ExecutionResult
}

/**
 * The production orchestration boundary for Experiment 5. Android and Termux
 * operations are supplied by the Activity adapter; tests drive this same
 * coordinator with deterministic fake steps.
 */
internal interface Experiment5ExecutionSteps {
    fun resultFolderConfigured(): Boolean
    fun termuxInstalled(): Boolean
    fun prepareResultDirectory(): Boolean
    fun runCommandServiceAvailable(): Boolean
    fun runCommandPermissionGranted(): Boolean
    fun dispatch(): Experiment5DispatchResult
}

internal class Experiment5ExecutionCoordinator(
    private val producer: Experiment5EventProducer
) {
    fun execute(
        executionId: UUID,
        steps: Experiment5ExecutionSteps
    ): Experiment5ExecutionResult {
        producer.requestStarted(executionId)

        if (!safely { steps.resultFolderConfigured() }) {
            return reject(executionId, Experiment5PreflightFailure.RESULT_FOLDER_NOT_CONFIGURED)
        }

        val termuxAvailable = safely { steps.termuxInstalled() }
        producer.termuxInstalled(executionId, available = termuxAvailable)
        if (!termuxAvailable) {
            return reject(executionId, Experiment5PreflightFailure.TERMUX_NOT_INSTALLED)
        }

        if (!safely { steps.prepareResultDirectory() }) {
            return reject(executionId, Experiment5PreflightFailure.RESULT_DIRECTORY_PREPARATION_FAILED)
        }

        val serviceAvailable = safely { steps.runCommandServiceAvailable() }
        producer.runCommandServiceAvailable(executionId, available = serviceAvailable)
        if (!serviceAvailable) {
            return reject(executionId, Experiment5PreflightFailure.RUN_COMMAND_SERVICE_UNAVAILABLE)
        }

        val permissionGranted = safely { steps.runCommandPermissionGranted() }
        producer.runCommandPermissionGranted(executionId, granted = permissionGranted)
        if (!permissionGranted) {
            return reject(executionId, Experiment5PreflightFailure.RUN_COMMAND_PERMISSION_DENIED)
        }

        producer.dispatchAttempted(executionId)
        val dispatchResult = try { steps.dispatch() } catch (error: Exception) {
            Experiment5DispatchResult.Rejected(securityRejection = error is SecurityException)
        }
        return when (val dispatch = dispatchResult) {
            Experiment5DispatchResult.Accepted -> {
                producer.dispatchAccepted(executionId)
                Experiment5ExecutionResult.Accepted
            }
            is Experiment5DispatchResult.Rejected -> {
                val failure = if (dispatch.securityRejection) {
                    Experiment5PreflightFailure.DISPATCH_SECURITY_REJECTED
                } else {
                    Experiment5PreflightFailure.DISPATCH_REJECTED
                }
                producer.dispatchRejected(executionId, securityRejection = dispatch.securityRejection)
                Experiment5ExecutionResult.Rejected(failure)
            }
        }
    }

    suspend fun executeDurably(
        executionId: UUID,
        steps: Experiment5ExecutionSteps,
        gate: Experiment5DurableDispatchGate
    ): Experiment5ExecutionResult {
        val preparing = gate.beginPreparing(executionId)
        if (preparing !is org.atlas.prototype.infrastructure.persistence.Experiment5ExecutionCommitResult.Committed) {
            return Experiment5ExecutionResult.DurableBlocked(Experiment5DurableDispatchResult.Stage.PREPARING, preparing)
        }
        if (!safely { steps.resultFolderConfigured() }) return rejectDurably(executionId, Experiment5PreflightFailure.RESULT_FOLDER_NOT_CONFIGURED, gate)
        val termuxAvailable = safely { steps.termuxInstalled() }
        producer.termuxInstalled(executionId, available = termuxAvailable)
        if (!termuxAvailable) return rejectDurably(executionId, Experiment5PreflightFailure.TERMUX_NOT_INSTALLED, gate)
        if (!safely { steps.prepareResultDirectory() }) return rejectDurably(executionId, Experiment5PreflightFailure.RESULT_DIRECTORY_PREPARATION_FAILED, gate)
        val serviceAvailable = safely { steps.runCommandServiceAvailable() }
        producer.runCommandServiceAvailable(executionId, available = serviceAvailable)
        if (!serviceAvailable) return rejectDurably(executionId, Experiment5PreflightFailure.RUN_COMMAND_SERVICE_UNAVAILABLE, gate)
        val permissionGranted = safely { steps.runCommandPermissionGranted() }
        producer.runCommandPermissionGranted(executionId, granted = permissionGranted)
        if (!permissionGranted) return rejectDurably(executionId, Experiment5PreflightFailure.RUN_COMMAND_PERMISSION_DENIED, gate)

        return when (val durable = gate.dispatch(executionId) { steps.dispatch() }) {
            is Experiment5DurableDispatchResult.Completed -> when (val dispatch = durable.dispatchResult) {
                Experiment5DispatchResult.Accepted -> Experiment5ExecutionResult.Accepted
                is Experiment5DispatchResult.Rejected -> Experiment5ExecutionResult.Rejected(
                    if (dispatch.securityRejection) Experiment5PreflightFailure.DISPATCH_SECURITY_REJECTED
                    else Experiment5PreflightFailure.DISPATCH_REJECTED
                )
            }
            is Experiment5DurableDispatchResult.BlockedBeforeDispatch ->
                Experiment5ExecutionResult.DurableBlocked(durable.stage, durable.persistenceResult)
            is Experiment5DurableDispatchResult.InvokedButNotRecorded -> {
                producer.diagnosticError(
                    executionId,
                    org.atlas.prototype.observability.model.ComponentCode.RECOVERY,
                    IllegalStateException("Dispatch was invoked but its final durable projection was not committed"),
                    org.atlas.prototype.observability.taxonomy.DiagnosticCode.STORAGE_WRITE_FAILED,
                    retryable = true
                )
                Experiment5ExecutionResult.InvokedButNotRecorded(durable.dispatchResult)
            }
        }
    }

    private suspend fun rejectDurably(
        executionId: UUID,
        failure: Experiment5PreflightFailure,
        gate: Experiment5DurableDispatchGate
    ): Experiment5ExecutionResult {
        val result = gate.rejectPreflight(executionId, failure.diagnosticCode)
        return if (result is org.atlas.prototype.infrastructure.persistence.Experiment5ExecutionCommitResult.Committed) {
            Experiment5ExecutionResult.Rejected(failure)
        } else {
            Experiment5ExecutionResult.DurableBlocked(Experiment5DurableDispatchResult.Stage.PREPARING, result)
        }
    }

    private inline fun safely(check: () -> Boolean): Boolean =
        try { check() } catch (_: Exception) { false }

    private fun reject(
        executionId: UUID,
        failure: Experiment5PreflightFailure
    ): Experiment5ExecutionResult.Rejected {
        producer.preparationRejected(executionId, failure.diagnosticCode)
        return Experiment5ExecutionResult.Rejected(failure)
    }
}
