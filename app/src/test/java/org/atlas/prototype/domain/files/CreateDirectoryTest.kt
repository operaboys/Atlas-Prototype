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
        assertEquals(1, result.actionVersion.value)
        assertNotNull(result.createdLocation)
        assertEquals(1, adapter.invocationCount)
        assertEquals(result.executionId, adapter.lastRequest?.executionId)
        assertEquals(parent, adapter.lastRequest?.parent)
        assertEquals("AtlasTest", adapter.lastRequest?.directoryName)
        assertEquals(ConflictPolicy.CREATE_ONLY, adapter.lastRequest?.conflictPolicy)
    }

    @Test fun invalidNameDoesNotDispatch() {
        val adapter = FakeDirectoryCreationAdapter()
        val result = action(adapter).execute(input("../escape"))
        assertEquals(ActionStatus.FAILURE, result.status)
        assertEquals(ActionErrorCategory.INVALID_INPUT, result.error?.category)
        assertEquals(ActionErrorSource.VALIDATION, result.error?.source)
        assertEquals(0, adapter.invocationCount)
    }

    @Test fun blankParentDoesNotDispatch() {
        val adapter = FakeDirectoryCreationAdapter()
        val result = action(adapter).execute(input().copy(parent = parent.copy(referenceId = " ")))
        assertEquals(ActionStatus.FAILURE, result.status)
        assertEquals(ActionErrorSource.VALIDATION, result.error?.source)
        assertEquals(0, adapter.invocationCount)
    }

    @Test fun implicitlyResolvedParentDoesNotDispatch() {
        val adapter = FakeDirectoryCreationAdapter()
        val result = action(adapter).execute(
            input().copy(parent = parent.copy(provenance = ContextProvenance.ACTIVE_CONTEXT_RESOLUTION))
        )
        assertEquals(ActionStatus.FAILURE, result.status)
        assertEquals(ActionErrorSource.VALIDATION, result.error?.source)
        assertEquals(0, adapter.invocationCount)
    }

    @Test fun backslashAndControlCharactersAreRejectedBeforeDispatch() {
        listOf("bad\\name", "bad\u0001name").forEach { name ->
            val adapter = FakeDirectoryCreationAdapter()
            val result = action(adapter).execute(input(name))
            assertEquals(ActionStatus.FAILURE, result.status)
            assertEquals(ActionErrorSource.VALIDATION, result.error?.source)
            assertEquals(0, adapter.invocationCount)
        }
    }

    @Test fun conflictIsMappedToSemanticError() {
        val adapter = FakeDirectoryCreationAdapter(DirectoryCreationOutcome.Conflict)
        val result = action(adapter).execute(input())
        assertEquals(ActionStatus.FAILURE, result.status)
        assertEquals(ActionErrorCategory.CONFLICT, result.error?.category)
        assertEquals(ActionErrorSource.ADAPTER, result.error?.source)
    }

    @Test fun permissionDeniedIsMapped() {
        val adapter = FakeDirectoryCreationAdapter(DirectoryCreationOutcome.PermissionDenied)
        val result = action(adapter).execute(input())
        assertEquals(ActionStatus.FAILURE, result.status)
        assertEquals(ActionErrorCategory.PERMISSION_DENIED, result.error?.category)
        assertEquals(ActionErrorSource.ADAPTER, result.error?.source)
    }

    @Test fun capabilityUnavailableIsMapped() {
        val adapter = FakeDirectoryCreationAdapter(DirectoryCreationOutcome.CapabilityUnavailable)
        val result = action(adapter).execute(input())
        assertEquals(ActionStatus.FAILURE, result.status)
        assertEquals(ActionErrorCategory.CAPABILITY_UNAVAILABLE, result.error?.category)
        assertEquals(ActionErrorSource.ADAPTER, result.error?.source)
    }

    @Test fun adapterRejectionIsMappedWithoutPretendingItRan() {
        val adapter = FakeDirectoryCreationAdapter(DirectoryCreationOutcome.RejectedBeforeDispatch)
        val result = action(adapter).execute(input())
        assertEquals(ActionStatus.FAILURE, result.status)
        assertEquals(ActionErrorCategory.ADAPTER_REJECTED, result.error?.category)
        assertEquals(ActionErrorSource.ADAPTER, result.error?.source)
        assertEquals(1, adapter.invocationCount)
    }

    @Test fun runtimeFailureIsMapped() {
        val adapter = FakeDirectoryCreationAdapter(DirectoryCreationOutcome.Failed("io-error"))
        val result = action(adapter).execute(input())
        assertEquals(ActionStatus.FAILURE, result.status)
        assertEquals(ActionErrorCategory.FILESYSTEM_FAILURE, result.error?.category)
        assertEquals(ActionErrorSource.RUNTIME, result.error?.source)
        assertEquals("io-error", result.error?.technicalDetails)
    }

    @Test fun adapterExceptionPreservesUnknown() {
        val throwing = DirectoryCreationPort { throw IllegalStateException("private detail") }
        val result = CreateDirectory(CreateDirectoryValidator(), throwing).execute(input())
        assertEquals(ActionStatus.UNKNOWN, result.status)
        assertEquals(ActionErrorSource.RUNTIME, result.error?.source)
        assertEquals("IllegalStateException", result.error?.technicalDetails)
        assertFalse(result.error?.technicalDetails?.contains("private detail") == true)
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
