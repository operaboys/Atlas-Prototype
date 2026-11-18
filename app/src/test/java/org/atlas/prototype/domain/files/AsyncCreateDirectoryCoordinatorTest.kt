package org.atlas.prototype.domain.files

import org.junit.Assert.*
import org.junit.Test

class AsyncCreateDirectoryCoordinatorTest {
    private fun input() = CreateDirectoryInput(
        parent = ParentLocationRef("selected-parent", LocationKind.TERMUX_PATH, ContextProvenance.EXPLICIT_SELECTION),
        directoryName = "child"
    )

    private class Ids : ExecutionIdGenerator {
        private var next = 0
        override fun newId() = ExecutionId("coordinator-${++next}")
    }

    private fun coordinator(
        port: AsyncDirectoryCreationPort,
        repository: InMemoryDirectoryExecutionRepository = InMemoryDirectoryExecutionRepository()
    ) = AsyncCreateDirectoryCoordinator(CreateDirectoryValidator(), port, repository, Ids()) to repository

    private val location = CreatedLocationRef("selected-parent/child", LocationKind.TERMUX_PATH)

    @Test fun persistsPreparedBeforeDispatchAndAcceptedBecomesDispatched() {
        lateinit var repo: InMemoryDirectoryExecutionRepository
        val pair = coordinator(AsyncDirectoryCreationPort { request, _ ->
            assertEquals(DirectoryExecutionStatus.PREPARED, repo.get(request.executionId)?.status)
            DirectoryDispatchReceipt.Accepted
        }).also { repo = it.second }
        val result = pair.first.submit(input())
        assertEquals(DirectoryExecutionStatus.DISPATCHED, result.execution?.status)
    }

    @Test fun callbackBeforeReceiptIsBufferedAndVerifiedCompletionWins() {
        val (subject, _) = coordinator(AsyncDirectoryCreationPort { request, sink ->
            sink.emit(DirectoryExecutionEvent.CompletionVerified(request.executionId, location))
            DirectoryDispatchReceipt.Accepted
        })
        val result = subject.submit(input())
        assertEquals(DirectoryExecutionStatus.SUCCEEDED, result.execution?.status)
        assertEquals(location, result.execution?.createdLocation)
    }

    @Test fun duplicateCompletionIsIdempotent() {
        val (subject, _) = coordinator(AsyncDirectoryCreationPort { request, sink ->
            sink.emit(DirectoryExecutionEvent.DispatchAccepted(request.executionId))
            sink.emit(DirectoryExecutionEvent.CompletionVerified(request.executionId, location))
            DirectoryDispatchReceipt.Accepted
        })
        val result = subject.submit(input())
        val duplicate = subject.accept(DirectoryExecutionEvent.CompletionVerified(result.executionId, location))
        assertEquals(DirectoryExecutionStatus.SUCCEEDED, duplicate?.status)
        assertEquals(result.execution, duplicate)
    }

    @Test fun rejectedDispatchWithoutEventsBecomesFailed() {
        val (subject, _) = coordinator(AsyncDirectoryCreationPort { _, _ ->
            DirectoryDispatchReceipt.Rejected("not dispatched")
        })
        assertEquals(DirectoryExecutionStatus.FAILED, subject.submit(input()).execution?.status)
    }

    @Test fun thrownDispatchBecomesUnknownAndIsNotRetried() {
        var calls = 0
        val (subject, repo) = coordinator(AsyncDirectoryCreationPort { _, _ ->
            calls++
            error("transport interrupted")
        })
        val result = subject.submit(input())
        assertEquals(DirectoryExecutionStatus.UNKNOWN, result.execution?.status)
        assertEquals(1, calls)
        assertEquals(DirectoryExecutionStatus.UNKNOWN, repo.getUnfinished().single().status)
    }

    @Test fun rejectedReceiptContradictingCallbackRemainsUnknown() {
        val (subject, _) = coordinator(AsyncDirectoryCreationPort { request, sink ->
            sink.emit(DirectoryExecutionEvent.CompletionVerified(request.executionId, location))
            DirectoryDispatchReceipt.Rejected("contradictory")
        })
        assertEquals(DirectoryExecutionStatus.UNKNOWN, subject.submit(input()).execution?.status)
    }

    @Test fun requestIdentityIsStoredForFutureReconciliation() {
        val (subject, repo) = coordinator(AsyncDirectoryCreationPort { _, _ ->
            DirectoryDispatchReceipt.Accepted
        })
        val result = subject.submit(input())
        val stored = repo.get(result.executionId)
        assertEquals("selected-parent", stored?.request?.parentReferenceId)
        assertEquals(LocationKind.TERMUX_PATH, stored?.request?.parentKind)
        assertEquals("child", stored?.request?.directoryName)
        assertEquals(ConflictPolicy.CREATE_ONLY, stored?.request?.conflictPolicy)
    }

    @Test fun callbackOnAnotherThreadCanArriveBeforeReceiptWithoutDeadlock() {
        val (subject, _) = coordinator(AsyncDirectoryCreationPort { request, sink ->
            val thread = Thread {
                sink.emit(DirectoryExecutionEvent.CompletionVerified(request.executionId, location))
            }
            thread.start()
            thread.join(2_000)
            assertFalse("callback thread blocked behind dispatch lock", thread.isAlive)
            DirectoryDispatchReceipt.Accepted
        })
        assertEquals(DirectoryExecutionStatus.SUCCEEDED, subject.submit(input()).execution?.status)
    }

    @Test fun repositoryUpdateFailureIsNotSilentlyIgnored() {
        val failingRepository = object : DirectoryExecutionRepository {
            private val delegate = InMemoryDirectoryExecutionRepository()
            override fun insertIfAbsent(execution: DirectoryExecution) = delegate.insertIfAbsent(execution)
            override fun get(executionId: ExecutionId) = delegate.get(executionId)
            override fun update(execution: DirectoryExecution): Boolean = false
            override fun getUnfinished() = delegate.getUnfinished()
        }
        val subject = AsyncCreateDirectoryCoordinator(
            CreateDirectoryValidator(),
            AsyncDirectoryCreationPort { _, _ -> DirectoryDispatchReceipt.Accepted },
            failingRepository,
            Ids()
        )
        try {
            subject.submit(input())
            fail("Expected persistence failure to be surfaced")
        } catch (_: IllegalStateException) {
            // A state transition must never be reported as applied when storage rejected it.
        }
    }

    @Test fun invalidInputIsNotPersistedOrDispatched() {
        var calls = 0
        val (subject, repo) = coordinator(AsyncDirectoryCreationPort { _, _ ->
            calls++
            DirectoryDispatchReceipt.Accepted
        })
        val result = subject.submit(input().copy(directoryName = "../unsafe"))
        assertEquals(DirectoryExecutionStatus.FAILED, result.execution?.status)
        assertNull(repo.get(result.executionId))
        assertEquals(0, calls)
    }
    @Test fun semanticDispatchRejectionIsPersistedWithoutLosingCategory() {
        val error = ActionError(
            ActionErrorCategory.CAPABILITY_UNAVAILABLE,
            ActionErrorSource.ADAPTER,
            "Termux RUN_COMMAND is unavailable."
        )
        val (subject, _) = coordinator(AsyncDirectoryCreationPort { _, _ ->
            DirectoryDispatchReceipt.Rejected("service missing", error)
        })
        val result = subject.submit(input())
        assertEquals(DirectoryExecutionStatus.FAILED, result.execution?.status)
        assertEquals(ActionErrorCategory.CAPABILITY_UNAVAILABLE, result.execution?.error?.category)
        assertEquals(error.userMessage, result.execution?.error?.userMessage)
    }

}
