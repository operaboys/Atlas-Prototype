package org.atlas.prototype.presentation.execution

enum class ExecutionPresentationStatus(val evidenceRank: Int) {
    PREPARING(0),
    DISPATCHED(1),
    UNKNOWN(2),
    DISPATCH_FAILED(3),
    CALLBACK_RECEIVED(4),
    RESULT_RECOVERED(5)
}

sealed interface ExecutionPresentationEvent {
    val executionId: String
    val message: String

    data class Started(
        override val executionId: String,
        override val message: String
    ) : ExecutionPresentationEvent

    data class Dispatched(
        override val executionId: String,
        override val message: String
    ) : ExecutionPresentationEvent

    data class TimedOut(
        override val executionId: String,
        override val message: String
    ) : ExecutionPresentationEvent

    data class DispatchFailed(
        override val executionId: String,
        override val message: String
    ) : ExecutionPresentationEvent

    data class CallbackReceived(
        override val executionId: String,
        override val message: String
    ) : ExecutionPresentationEvent

    data class ResultRecovered(
        override val executionId: String,
        override val message: String
    ) : ExecutionPresentationEvent
}

data class ExecutionPresentation(
    val executionId: String,
    val status: ExecutionPresentationStatus,
    val message: String,
    val revision: Long
)

/**
 * In-memory presentation projection. Every event is correlated by execution ID;
 * callback arrival order cannot overwrite a different execution's row.
 *
 * Higher-confidence evidence cannot be downgraded by a late timeout/dispatch event.
 */
class ExecutionPresentationStore {
    private val lock = Any()
    private val executions = linkedMapOf<String, ExecutionPresentation>()
    private var nextRevision = 0L

    fun apply(event: ExecutionPresentationEvent): ExecutionPresentation {
        require(event.executionId.isNotBlank()) { "Execution ID must not be blank." }
        val incomingStatus = event.status()
        synchronized(lock) {
            val current = executions[event.executionId]
            if (current != null && incomingStatus.evidenceRank < current.status.evidenceRank) {
                return current
            }

            val updated = ExecutionPresentation(
                executionId = event.executionId,
                status = incomingStatus,
                message = event.message,
                revision = ++nextRevision
            )
            executions[event.executionId] = updated
            return updated
        }
    }

    fun get(executionId: String): ExecutionPresentation? =
        synchronized(lock) { executions[executionId] }

    fun snapshot(): List<ExecutionPresentation> =
        synchronized(lock) { executions.values.sortedByDescending { it.revision } }

    private fun ExecutionPresentationEvent.status(): ExecutionPresentationStatus = when (this) {
        is ExecutionPresentationEvent.Started -> ExecutionPresentationStatus.PREPARING
        is ExecutionPresentationEvent.Dispatched -> ExecutionPresentationStatus.DISPATCHED
        is ExecutionPresentationEvent.TimedOut -> ExecutionPresentationStatus.UNKNOWN
        is ExecutionPresentationEvent.DispatchFailed -> ExecutionPresentationStatus.DISPATCH_FAILED
        is ExecutionPresentationEvent.CallbackReceived -> ExecutionPresentationStatus.CALLBACK_RECEIVED
        is ExecutionPresentationEvent.ResultRecovered -> ExecutionPresentationStatus.RESULT_RECOVERED
    }
}
