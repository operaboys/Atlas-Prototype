package org.atlas.prototype.infrastructure.persistence

import org.atlas.prototype.domain.files.*

/**
 * Durable local execution store. Projection changes and their journal records commit together.
 * Journal records contain only bounded categorical metadata, never request data or raw output.
 */
class RoomDirectoryExecutionRepository(
    private val database: AtlasExecutionDatabase
) : DirectoryExecutionRepository {
    private val dao = database.directoryExecutionDao()

    override fun insertIfAbsent(execution: DirectoryExecution): Boolean =
        database.runInTransaction<Boolean> {
            val inserted = dao.insertIfAbsent(DirectoryExecutionEntity.fromDomain(execution)) != -1L
            if (inserted) appendTransition(execution.executionId.value, null, execution)
            inserted
        }

    override fun get(executionId: ExecutionId): DirectoryExecution? =
        dao.get(executionId.value)?.toDomain()

    override fun update(execution: DirectoryExecution): Boolean =
        database.runInTransaction<Boolean> {
            val currentEntity = dao.get(execution.executionId.value)
                ?: return@runInTransaction false
            if (currentEntity.revision != execution.revision) return@runInTransaction false
            val current = currentEntity.toDomain()
            val next = execution.copy(revision = current.revision + 1)
            if (next.status == current.status && next.error == current.error &&
                next.createdLocation == current.createdLocation) return@runInTransaction false
            val updated = dao.update(DirectoryExecutionEntity.fromDomain(next)) == 1
            if (updated) appendTransition(next.executionId.value, current, next)
            updated
        }

    override fun getUnfinished(): List<DirectoryExecution> =
        dao.getUnfinished().map(DirectoryExecutionEntity::toDomain)

    private fun appendTransition(
        executionId: String,
        previous: DirectoryExecution?,
        next: DirectoryExecution
    ) {
        val type = when {
            previous == null -> "EXECUTION_PREPARED"
            previous.status == next.status -> return
            next.status == DirectoryExecutionStatus.DISPATCHED -> "DISPATCH_ACCEPTED"
            next.status == DirectoryExecutionStatus.SUCCEEDED -> "COMPLETION_VERIFIED"
            next.status == DirectoryExecutionStatus.FAILED -> "COMPLETION_FAILED"
            next.status == DirectoryExecutionStatus.UNKNOWN -> "OUTCOME_UNCERTAIN"
            else -> return
        }
        dao.appendEvent(
            ExecutionEventEntity(
                eventId = java.util.UUID.randomUUID().toString(),
                executionId = executionId,
                sequence = dao.nextEventSequence(executionId),
                occurredAtEpochMillis = System.currentTimeMillis(),
                eventType = type,
                source = if (previous == null) "COORDINATOR" else "EXECUTION_REPOSITORY",
                severity = when (next.status) {
                    DirectoryExecutionStatus.FAILED -> "ERROR"
                    DirectoryExecutionStatus.UNKNOWN -> "WARNING"
                    else -> "INFO"
                },
                schemaVersion = 1,
                phase = null,
                outcome = next.status.name,
                errorCategory = next.error?.category?.name
            )
        )
    }
}
