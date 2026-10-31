package org.atlas.prototype.domain.files

class InMemoryDirectoryExecutionRepository : DirectoryExecutionRepository {
    private val records = linkedMapOf<ExecutionId, DirectoryExecution>()

    override fun insertIfAbsent(execution: DirectoryExecution): Boolean {
        if (records.containsKey(execution.executionId)) return false
        records[execution.executionId] = execution
        return true
    }

    override fun get(executionId: ExecutionId): DirectoryExecution? = records[executionId]

    override fun update(execution: DirectoryExecution): Boolean {
        if (!records.containsKey(execution.executionId)) return false
        records[execution.executionId] = execution
        return true
    }

    override fun getUnfinished(): List<DirectoryExecution> =
        records.values.filter {
            it.status == DirectoryExecutionStatus.PREPARED ||
                it.status == DirectoryExecutionStatus.DISPATCHED ||
                it.status == DirectoryExecutionStatus.UNKNOWN
        }
}
