package org.atlas.prototype.domain.files

import org.junit.Assert.*
import org.junit.Test

class CreateDirectoryTest {
    private val parent = ParentLocationRef("test-parent", LocationKind.DOCUMENT_URI, ContextProvenance.EXPLICIT_SELECTION)
    private fun input(name: String = "AtlasTest") = CreateDirectoryInput(parent, name)
    private fun action(adapter: FakeDirectoryCreationAdapter, generator: ExecutionIdGenerator = ExecutionIdGenerator { ExecutionId("test-id") }) =
        CreateDirectory(CreateDirectoryValidator(), adapter, generator)

    @Test fun validRequestProducesStructuredSuccess() {
        val adapter = FakeDirectoryCreationAdapter()
        val result = action(adapter).execute(input())
        assertEquals(ActionStatus.SUCCESS, result.status)
        assertEquals("atlas.files.create-directory", result.actionType.value)
        assertNotNull(result.createdLocation)
        assertEquals(1, adapter.invocationCount)
        assertEquals(result.executionId, adapter.lastRequest?.executionId)
    }
    @Test fun invalidNameDoesNotDispatch() {
        val adapter = FakeDirectoryCreationAdapter()
        val result = action(adapter).execute(input("../escape"))
        assertEquals(ActionStatus.FAILURE, result.status)
        assertEquals(ActionErrorSource.VALIDATION, result.error?.source)
        assertEquals(0, adapter.invocationCount)
    }
    @Test fun blankParentDoesNotDispatch() {
        val adapter = FakeDirectoryCreationAdapter()
        val result = action(adapter).execute(input().copy(parent = parent.copy(referenceId = " ")))
        assertEquals(ActionStatus.FAILURE, result.status)
        assertEquals(0, adapter.invocationCount)
    }
    @Test fun conflictIsMappedToSemanticError() {
        val adapter = FakeDirectoryCreationAdapter(DirectoryCreationOutcome.Conflict)
        val result = action(adapter).execute(input())
        assertEquals(ActionStatus.FAILURE, result.status)
        assertEquals(ActionErrorCategory.CONFLICT, result.error?.category)
        assertEquals(ActionErrorSource.ADAPTER, result.error?.source)
    }
    @Test fun unknownRemainsUnknown() {
        val adapter = FakeDirectoryCreationAdapter(DirectoryCreationOutcome.Unknown)
        val result = action(adapter).execute(input())
        assertEquals(ActionStatus.UNKNOWN, result.status)
        assertNull(result.createdLocation)
    }
    @Test fun everyInvocationGetsFreshExecutionId() {
        var counter = 0
        val adapter = FakeDirectoryCreationAdapter()
        val action = action(adapter, ExecutionIdGenerator { counter++; ExecutionId("execution-" + counter) })
        val first = action.execute(input())
        val second = action.execute(input())
        assertNotEquals(first.executionId, second.executionId)
        assertEquals(2, adapter.invocationCount)
    }
}
