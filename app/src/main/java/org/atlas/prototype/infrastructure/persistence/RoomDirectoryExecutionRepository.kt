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

    override fun recordPhaseEvent(
        executionId: ExecutionId,
        phase: ExecutionJournalPhase,
        outcome: ExecutionJournalOutcome
    ) {
        if (outcome !in setOf(
                ExecutionJournalOutcome.DISPATCH_ATTEMPTED,
                ExecutionJournalOutcome.CALLBACK_RECEIVED,
                ExecutionJournalOutcome.RESULT_ACCEPTED,
                ExecutionJournalOutcome.RESULT_UNPARSEABLE
            )) return
        database.runInTransaction {
            if (dao.get(executionId.value) == null) return@runInTransaction
            dao.appendEvent(
                ExecutionEventEntity(
                    eventId = java.util.UUID.randomUUID().toString(),
                    executionId = executionId.value,
                    sequence = dao.nextEventSequence(executionId.value),
                    occurredAtEpochMillis = System.currentTimeMillis(),
                    eventType = ExecutionJournalEventType.TERMUX_PHASE.name,
                    source = ExecutionJournalSource.TERMUX_ADAPTER.name,
                    severity = if (outcome == ExecutionJournalOutcome.RESULT_UNPARSEABLE)
                        ExecutionJournalSeverity.WARNING.name else ExecutionJournalSeverity.INFO.name,
                    schemaVersion = 1,
                    phase = phase.name,
                    outcome = outcome.name,
                    errorCategory = null
                )
            )
        }
    }

    private fun appendTransition(
        executionId: String,
        previous: DirectoryExecution?,
        next: DirectoryExecution
    ) {
        val type = when {
            previous == null -> ExecutionJournalEventType.EXECUTION_PREPARED
            previous.status == next.status -> return
            next.status == DirectoryExecutionStatus.DISPATCHED -> ExecutionJournalEventType.DISPATCH_ACCEPTED
            next.status == DirectoryExecutionStatus.SUCCEEDED -> ExecutionJournalEventType.COMPLETION_VERIFIED
            next.status == DirectoryExecutionStatus.FAILED -> ExecutionJournalEventType.COMPLETION_FAILED
            next.status == DirectoryExecutionStatus.UNKNOWN -> ExecutionJournalEventType.OUTCOME_UNCERTAIN
            else -> return
        }
        dao.appendEvent(
            ExecutionEventEntity(
                eventId = java.util.UUID.randomUUID().toString(),
                executionId = executionId,
                sequence = dao.nextEventSequence(executionId),
                occurredAtEpochMillis = System.currentTimeMillis(),
                eventType = type.name,
                source = if (previous == null) ExecutionJournalSource.COORDINATOR.name else ExecutionJournalSource.EXECUTION_REPOSITORY.name,
                severity = when (next.status) {
                    DirectoryExecutionStatus.FAILED -> ExecutionJournalSeverity.ERROR.name
                    DirectoryExecutionStatus.UNKNOWN -> ExecutionJournalSeverity.WARNING.name
                    else -> ExecutionJournalSeverity.INFO.name
                },
                schemaVersion = 1,
                phase = null,
                outcome = next.status.name,
                errorCategory = next.error?.category?.name
            )
        )
    }
}
