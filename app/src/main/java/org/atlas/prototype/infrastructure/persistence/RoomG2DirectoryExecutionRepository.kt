package org.atlas.prototype.infrastructure.persistence

import org.atlas.prototype.domain.files.*

/**
 * G2-only durable execution store.
 *
 * Uses the existing execution entity and DAO contract, but is constructed only
 * with [AtlasG2ExecutionDatabase], never with the active prototype database.
 * Call from a background dispatcher; the domain port remains platform-neutral.
 */
class RoomG2DirectoryExecutionRepository(
    private val database: AtlasG2ExecutionDatabase
) : DirectoryExecutionRepository {
    private val dao = database.directoryExecutionDao()

    override fun insertIfAbsent(execution: DirectoryExecution): Boolean =
        dao.insertIfAbsent(DirectoryExecutionEntity.fromDomain(execution)) != -1L

    override fun get(executionId: ExecutionId): DirectoryExecution? =
        dao.get(executionId.value)?.toDomain()

    override fun update(execution: DirectoryExecution): Boolean =
        database.runInTransaction<Boolean> {
            val current = dao.get(execution.executionId.value) ?: return@runInTransaction false
            if (current.revision != execution.revision) return@runInTransaction false
            val next = DirectoryExecutionEntity.fromDomain(
                execution.copy(revision = current.revision + 1)
            )
            dao.update(next) == 1
        }

    override fun getUnfinished(): List<DirectoryExecution> =
        dao.getUnfinished().map(DirectoryExecutionEntity::toDomain)
}
