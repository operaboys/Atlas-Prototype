package org.atlas.prototype.domain.files

import org.junit.Assert.*
import org.junit.Test

class DirectoryExecutionRepositoryTest {
    private fun record(id: String, status: DirectoryExecutionStatus = DirectoryExecutionStatus.PREPARED) =
        DirectoryExecution(ExecutionId(id), status)

    @Test fun insertsAndReadsExecution() {
        val repository = InMemoryDirectoryExecutionRepository()
        val execution = record("one")
        assertTrue(repository.insertIfAbsent(execution))
        assertEquals(execution, repository.get(execution.executionId))
    }

    @Test fun duplicateExecutionIdCannotOverwriteExistingRecord() {
        val repository = InMemoryDirectoryExecutionRepository()
        val first = record("same")
        val second = record("same", DirectoryExecutionStatus.DISPATCHED)
        assertTrue(repository.insertIfAbsent(first))
        assertFalse(repository.insertIfAbsent(second))
        assertEquals(first, repository.get(first.executionId))
    }

    @Test fun updateRequiresExistingRecord() {
        val repository = InMemoryDirectoryExecutionRepository()
        assertFalse(repository.update(record("missing", DirectoryExecutionStatus.FAILED)))
        val initial = record("present")
        repository.insertIfAbsent(initial)
        val updated = initial.copy(status = DirectoryExecutionStatus.UNKNOWN)
        assertTrue(repository.update(updated))
        assertEquals(updated, repository.get(updated.executionId))
    }

    @Test fun unfinishedIncludesPreparedDispatchedAndUnknownOnly() {
        val repository = InMemoryDirectoryExecutionRepository()
        repository.insertIfAbsent(record("prepared"))
        repository.insertIfAbsent(record("dispatched", DirectoryExecutionStatus.DISPATCHED))
        repository.insertIfAbsent(record("unknown", DirectoryExecutionStatus.UNKNOWN))
        repository.insertIfAbsent(record("success", DirectoryExecutionStatus.SUCCEEDED))
        repository.insertIfAbsent(record("failed", DirectoryExecutionStatus.FAILED))
        assertEquals(
            setOf("prepared", "dispatched", "unknown"),
            repository.getUnfinished().map { it.executionId.value }.toSet()
        )
    }
}
