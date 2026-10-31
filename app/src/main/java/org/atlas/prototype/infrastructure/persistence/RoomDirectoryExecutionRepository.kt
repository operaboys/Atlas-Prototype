package org.atlas.prototype.infrastructure.persistence

import androidx.room.withTransaction
import org.atlas.prototype.domain.files.*

/**
 * Durable local execution store. Updates are revision-guarded inside a database transaction.
 * Call from a background dispatcher; the domain port remains platform-neutral.
 */
class RoomDirectoryExecutionRepository(
    private val database: AtlasExecutionDatabase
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
            val next = DirectoryExecutionEntity.fromDomain(execution.copy(revision = current.revision + 1))
            dao.update(next) == 1
        }

    override fun getUnfinished(): List<DirectoryExecution> =
        dao.getUnfinished().map(DirectoryExecutionEntity::toDomain)
}
