package org.atlas.prototype.infrastructure.persistence

import org.atlas.prototype.domain.files.*
import org.junit.Assert.*
import org.junit.Test

class ExecutionStartupRecoveryTest {
    private class Repository(
        initial: List<DirectoryExecution>
    ) : DirectoryExecutionRepository {
        private val records = initial.associateBy { it.executionId }.toMutableMap()

        override fun insertIfAbsent(execution: DirectoryExecution) =
            records.putIfAbsent(execution.executionId, execution) == null

        override fun get(executionId: ExecutionId) = records[executionId]

        override fun update(execution: DirectoryExecution): Boolean {
            val current = records[execution.executionId] ?: return false
            if (current.revision != execution.revision) return false
            records[execution.executionId] = execution.copy(revision = current.revision + 1)
            return true
        }

        override fun getUnfinished() = records.values.filter {
            it.status == DirectoryExecutionStatus.PREPARED ||
                it.status == DirectoryExecutionStatus.DISPATCHED ||
                it.status == DirectoryExecutionStatus.UNKNOWN
        }
    }

    private fun record(
        id: String,
        status: DirectoryExecutionStatus
    ) = DirectoryExecution(
        executionId = ExecutionId(id),
        status = status,
        request = DirectoryExecutionRequestSnapshot(
            "parent-ref",
            LocationKind.TERMUX_PATH,
            ContextProvenance.EXPLICIT_SELECTION,
            "child",
            ConflictPolicy.CREATE_ONLY
        )
    )

    @Test fun startupMarksPreparedAndDispatchedUnknownWithoutRedispatch() {
        val repository = Repository(
            listOf(
                record("prepared", DirectoryExecutionStatus.PREPARED),
                record("dispatched", DirectoryExecutionStatus.DISPATCHED),
                record("unknown", DirectoryExecutionStatus.UNKNOWN),
                record("success", DirectoryExecutionStatus.SUCCEEDED),
                record("failed", DirectoryExecutionStatus.FAILED)
            )
        )

        val report = ExecutionStartupRecovery(repository).recover()

        assertEquals(3, report.inspected)
        assertEquals(2, report.markedUnknown)
        assertEquals(1, report.alreadyUnknown)
        assertEquals(0, report.persistenceFailures)
        assertEquals(DirectoryExecutionStatus.UNKNOWN, repository.get(ExecutionId("prepared"))?.status)
        assertEquals(DirectoryExecutionStatus.UNKNOWN, repository.get(ExecutionId("dispatched"))?.status)
        assertEquals(DirectoryExecutionStatus.UNKNOWN, repository.get(ExecutionId("unknown"))?.status)
        assertEquals(DirectoryExecutionStatus.SUCCEEDED, repository.get(ExecutionId("success"))?.status)
        assertEquals(DirectoryExecutionStatus.FAILED, repository.get(ExecutionId("failed"))?.status)
    }

    @Test fun startupRecoveryIsIdempotent() {
        val repository = Repository(
            listOf(record("pending", DirectoryExecutionStatus.DISPATCHED))
        )
        val recovery = ExecutionStartupRecovery(repository)

        assertEquals(1, recovery.recover().markedUnknown)
        val second = recovery.recover()

        assertEquals(1, second.inspected)
        assertEquals(0, second.markedUnknown)
        assertEquals(1, second.alreadyUnknown)
    }
}
