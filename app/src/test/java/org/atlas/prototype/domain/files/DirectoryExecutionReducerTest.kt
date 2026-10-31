package org.atlas.prototype.domain.files

import org.junit.Assert.*
import org.junit.Test

class DirectoryExecutionReducerTest {
    private val id = ExecutionId("execution-a")
    private val other = ExecutionId("execution-b")
    private val location = CreatedLocationRef("termux-fixture/child", LocationKind.TERMUX_PATH)
    private fun initial() = DirectoryExecution(id)

    @Test fun dispatchAcceptanceDoesNotMeanSuccess() {
        val next = DirectoryExecutionReducer.apply(initial(), DirectoryExecutionEvent.DispatchAccepted(id))
        assertEquals(DirectoryExecutionStatus.DISPATCHED, next.status)
        assertNull(next.createdLocation)
    }

    @Test fun verifiedCompletionIsTheOnlySuccessTransition() {
        val dispatched = DirectoryExecutionReducer.apply(initial(), DirectoryExecutionEvent.DispatchAccepted(id))
        val next = DirectoryExecutionReducer.apply(dispatched, DirectoryExecutionEvent.CompletionVerified(id, location))
        assertEquals(DirectoryExecutionStatus.SUCCEEDED, next.status)
        assertEquals(location, next.createdLocation)
    }

    @Test fun dispatchRejectionIsFailureBeforeExecution() {
        val next = DirectoryExecutionReducer.apply(initial(), DirectoryExecutionEvent.DispatchRejected(id, "permission"))
        assertEquals(DirectoryExecutionStatus.FAILED, next.status)
        assertEquals(ActionErrorCategory.ADAPTER_REJECTED, next.error?.category)
    }

    @Test fun uncertainOutcomeNeverBecomesFalseSuccess() {
        val dispatched = DirectoryExecutionReducer.apply(initial(), DirectoryExecutionEvent.DispatchAccepted(id))
        val next = DirectoryExecutionReducer.apply(dispatched, DirectoryExecutionEvent.OutcomeUncertain(id, "callback-lost"))
        assertEquals(DirectoryExecutionStatus.UNKNOWN, next.status)
        assertNull(next.createdLocation)
    }

    @Test fun unknownCanBeReconciledByAuthoritativeVerification() {
        val unknown = DirectoryExecutionReducer.apply(
            DirectoryExecutionReducer.apply(initial(), DirectoryExecutionEvent.DispatchAccepted(id)),
            DirectoryExecutionEvent.OutcomeUncertain(id, "callback-lost")
        )
        val next = DirectoryExecutionReducer.apply(unknown, DirectoryExecutionEvent.CompletionVerified(id, location))
        assertEquals(DirectoryExecutionStatus.SUCCEEDED, next.status)
        assertEquals(location, next.createdLocation)
    }

    @Test fun eventForAnotherExecutionIsIgnored() {
        val next = DirectoryExecutionReducer.apply(initial(), DirectoryExecutionEvent.DispatchAccepted(other))
        assertEquals(DirectoryExecutionStatus.PREPARED, next.status)
    }

    @Test fun terminalResultCannotBeOverwritten() {
        val success = DirectoryExecutionReducer.apply(
            DirectoryExecutionReducer.apply(initial(), DirectoryExecutionEvent.DispatchAccepted(id)),
            DirectoryExecutionEvent.CompletionVerified(id, location)
        )
        val next = DirectoryExecutionReducer.apply(success, DirectoryExecutionEvent.OutcomeUncertain(id, "late-timeout"))
        assertEquals(DirectoryExecutionStatus.SUCCEEDED, next.status)
        assertEquals(location, next.createdLocation)
    }

    @Test fun completionFailureAfterDispatchIsFailure() {
        val dispatched = DirectoryExecutionReducer.apply(initial(), DirectoryExecutionEvent.DispatchAccepted(id))
        val error = ActionError(ActionErrorCategory.FILESYSTEM_FAILURE, ActionErrorSource.RUNTIME, "Could not verify.")
        val next = DirectoryExecutionReducer.apply(dispatched, DirectoryExecutionEvent.CompletionFailed(id, error))
        assertEquals(DirectoryExecutionStatus.FAILED, next.status)
        assertEquals(error, next.error)
    }
    @Test fun dispatchRejectionPreservesSemanticAdapterError() {
        val error = ActionError(
            ActionErrorCategory.PERMISSION_DENIED,
            ActionErrorSource.ADAPTER,
            "RUN_COMMAND permission is missing."
        )
        val next = DirectoryExecutionReducer.apply(
            initial(),
            DirectoryExecutionEvent.DispatchRejected(id, "permission", error)
        )
        assertEquals(DirectoryExecutionStatus.FAILED, next.status)
        assertEquals(error, next.error)
    }

}
