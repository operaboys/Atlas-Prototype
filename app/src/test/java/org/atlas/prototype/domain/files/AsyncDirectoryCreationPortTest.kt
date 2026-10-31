package org.atlas.prototype.domain.files

import org.junit.Assert.*
import org.junit.Test

class AsyncDirectoryCreationPortTest {
    private val id = ExecutionId("async-test-1")
    private val request = DirectoryCreationRequest(
        executionId = id,
        parent = ParentLocationRef("fixture-parent", LocationKind.TERMUX_PATH, ContextProvenance.EXPLICIT_SELECTION),
        directoryName = "child",
        conflictPolicy = ConflictPolicy.CREATE_ONLY
    )

    @Test fun dispatchReceiptAcceptedIsNotACompletionEvent() {
        var emitted: DirectoryExecutionEvent? = null
        val port = AsyncDirectoryCreationPort { _, _ -> DirectoryDispatchReceipt.Accepted }
        val receipt = port.dispatch(request, DirectoryExecutionEventSink { emitted = it })
        assertEquals(DirectoryDispatchReceipt.Accepted, receipt)
        assertNull(emitted)
    }

    @Test fun fakeCanEmitVerifiedCompletionWithOriginalExecutionId() {
        val location = CreatedLocationRef("fixture-parent/child", LocationKind.TERMUX_PATH)
        val port = AsyncDirectoryCreationPort { req, sink ->
            sink.emit(DirectoryExecutionEvent.DispatchAccepted(req.executionId))
            sink.emit(DirectoryExecutionEvent.CompletionVerified(req.executionId, location))
            DirectoryDispatchReceipt.Accepted
        }
        val events = mutableListOf<DirectoryExecutionEvent>()
        val receipt = port.dispatch(request, DirectoryExecutionEventSink { events += it })
        assertEquals(DirectoryDispatchReceipt.Accepted, receipt)
        assertEquals(2, events.size)
        assertTrue(events.all { it.executionId == id })
        assertTrue(events[1] is DirectoryExecutionEvent.CompletionVerified)
    }

    @Test fun fakeCanReportDispatchRejectionWithoutCompletion() {
        val port = AsyncDirectoryCreationPort { _, _ -> DirectoryDispatchReceipt.Rejected("permission") }
        val receipt = port.dispatch(request, DirectoryExecutionEventSink { fail("No event expected") })
        assertEquals(DirectoryDispatchReceipt.Rejected("permission"), receipt)
    }
}
