package org.atlas.prototype.observability.catalog

import org.atlas.prototype.observability.taxonomy.DiagnosticCode

data class DiagnosticMessage(
    val safeMessage: String,
    val technicalSummary: String,
    val recoveryHint: String?
)

object DiagnosticMessageCatalog {
    private val messages = mapOf(
        DiagnosticCode.NONE to DiagnosticMessage("No diagnostic error.", "No error code was assigned.", null),
        DiagnosticCode.UNKNOWN_EXCEPTION to DiagnosticMessage("An unexpected internal error occurred.", "The exception type is not in the allow-list.", "Retry the operation; if it repeats, export diagnostics."),
        DiagnosticCode.TERMUX_UNAVAILABLE to DiagnosticMessage("Termux is unavailable.", "The required Termux integration endpoint was not available.", "Check that Termux is installed and enabled."),
        DiagnosticCode.PERMISSION_DENIED to DiagnosticMessage("A required permission is missing.", "The integration permission check was denied.", "Review the required Android or Termux permission."),
        DiagnosticCode.DISPATCH_REJECTED to DiagnosticMessage("The operation could not be dispatched.", "The integration layer rejected dispatch.", "Check integration availability and retry."),
        DiagnosticCode.CALLBACK_TIMEOUT to DiagnosticMessage("The operation timed out while waiting for a callback.", "The expected completion callback was not observed before timeout.", "Check Termux state and retry once."),
        DiagnosticCode.EXECUTION_FAILED to DiagnosticMessage("The operation failed.", "The execution completed with a failure outcome.", "Review the diagnostic timeline."),
        DiagnosticCode.STORAGE_READ_FAILED to DiagnosticMessage("Diagnostic data could not be read.", "A storage read operation failed.", "Retry the read operation."),
        DiagnosticCode.STORAGE_WRITE_FAILED to DiagnosticMessage("Diagnostic data could not be saved.", "A storage write operation failed.", "Check available storage and retry."),
        DiagnosticCode.VALIDATION_REJECTED to DiagnosticMessage("The request did not pass validation.", "The request was rejected by a validation rule.", "Review the request and try again."),
        DiagnosticCode.RECOVERY_UNKNOWN to DiagnosticMessage("The previous operation state is unknown.", "Recovery could not establish a terminal execution state.", "Inspect the operation before retrying."),
        DiagnosticCode.LOGGER_EVENT_REJECTED to DiagnosticMessage("A diagnostic event was rejected.", "The event did not satisfy the versioned contract.", "Review the diagnostic contract validation result."),
        DiagnosticCode.QUEUE_OVERFLOW to DiagnosticMessage("Some diagnostic events could not be queued.", "The bounded event queue reached its capacity.", "Review Logger health and event drop counters."),
        DiagnosticCode.CODEC_INVALID_EVENT to DiagnosticMessage("Diagnostic data could not be decoded.", "The snapshot format or contract values were invalid.", "Export a fresh diagnostic snapshot."),
        DiagnosticCode.INTEGRATION_CHECK_FAILED to DiagnosticMessage("An integration check failed.", "A required integration capability was not confirmed.", "Review Termux availability and permission state.")
    )

    fun find(code: DiagnosticCode): DiagnosticMessage = messages.getValue(code)
}
