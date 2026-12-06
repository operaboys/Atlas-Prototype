package org.atlas.prototype.infrastructure.persistence

import org.atlas.prototype.domain.files.*

/**
 * G2-only durable execution store.
 *
 * Uses the existing execution entity and DAO contract, but is constructed only
 * with [AtlasG2ExecutionDatabase], never with the active prototype database.
 * Phase metadata is stored in a separate G2-only table.
 * Call from a background dispatcher; the domain port remains platform-neutral.
 */
class RoomG2DirectoryExecutionRepository(
    private val database: AtlasG2ExecutionDatabase
) : DirectoryExecutionRepository, G2PhaseIntentRepository {
    private val dao = database.directoryExecutionDao()
    private val phaseDao = database.g2DirectoryExecutionPhaseDao()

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

    override fun recordPhaseDispatchIntent(
        intent: G2PhaseDispatchIntent
    ): G2PhaseIntentRegistration = database.runInTransaction<G2PhaseIntentRegistration> {
        if (
            intent.executionId.isBlank() ||
            intent.phase.isBlank() ||
            intent.resultDirectoryId.isBlank() ||
            intent.expectedAction.isBlank() ||
            intent.intentRecordedAtEpochMillis < 0
        ) return@runInTransaction G2PhaseIntentRegistration.INVALID_INPUT

        val execution = dao.get(intent.executionId)
            ?: return@runInTransaction G2PhaseIntentRegistration.EXECUTION_NOT_FOUND

        if (execution.status == DirectoryExecutionStatus.SUCCEEDED.name ||
            execution.status == DirectoryExecutionStatus.FAILED.name
        ) return@runInTransaction G2PhaseIntentRegistration.EXECUTION_TERMINAL

        val existingPhase = phaseDao.get(intent.executionId, intent.phase)
        if (existingPhase != null) {
            return@runInTransaction if (
                existingPhase.resultDirectoryId == intent.resultDirectoryId &&
                existingPhase.expectedAction == intent.expectedAction
            ) G2PhaseIntentRegistration.ALREADY_REGISTERED
            else G2PhaseIntentRegistration.CONFLICT
        }

        val previous = phaseDao.getExpected(intent.executionId)
        if (previous != null && previous.callbackAcceptedAtEpochMillis == null) {
            return@runInTransaction G2PhaseIntentRegistration.PREVIOUS_PHASE_PENDING
        }

        if (phaseDao.getByResultDirectoryId(intent.executionId, intent.resultDirectoryId) != null) {
            return@runInTransaction G2PhaseIntentRegistration.CONFLICT
        }

        val nextSequence = (previous?.sequence ?: 0) + 1
        val inserted = phaseDao.insertIfAbsent(
            G2DirectoryExecutionPhaseEntity.fromIntent(intent, nextSequence)
        )
        if (inserted == -1L) G2PhaseIntentRegistration.CONFLICT
        else G2PhaseIntentRegistration.REGISTERED
    }

    override fun acceptPhaseCallback(
        callback: G2PhaseCallback,
        acceptedAtEpochMillis: Long
    ): G2PhaseCallbackAcceptance = database.runInTransaction<G2PhaseCallbackAcceptance> {
        if (acceptedAtEpochMillis < 0) return@runInTransaction G2PhaseCallbackAcceptance.TUPLE_MISMATCH

        val execution = dao.get(callback.executionId)
            ?: return@runInTransaction G2PhaseCallbackAcceptance.EXECUTION_NOT_FOUND

        if (execution.status == DirectoryExecutionStatus.SUCCEEDED.name ||
            execution.status == DirectoryExecutionStatus.FAILED.name
        ) return@runInTransaction G2PhaseCallbackAcceptance.EXECUTION_TERMINAL

        val expected = phaseDao.getExpected(callback.executionId)
            ?: return@runInTransaction G2PhaseCallbackAcceptance.NO_EXPECTED_PHASE

        if (
            expected.phase != callback.phase ||
            expected.resultDirectoryId != callback.resultDirectoryId
        ) return@runInTransaction G2PhaseCallbackAcceptance.TUPLE_MISMATCH

        if (expected.expectedAction != callback.action) {
            return@runInTransaction G2PhaseCallbackAcceptance.ACTION_MISMATCH
        }

        if (expected.callbackAcceptedAtEpochMillis != null) {
            return@runInTransaction G2PhaseCallbackAcceptance.DUPLICATE
        }

        val updated = phaseDao.markCallbackAccepted(
            callback.executionId,
            callback.phase,
            callback.resultDirectoryId,
            callback.action,
            acceptedAtEpochMillis
        )
        if (updated == 1) G2PhaseCallbackAcceptance.ACCEPTED
        else G2PhaseCallbackAcceptance.DUPLICATE
    }

    override fun getExpectedPhase(executionId: String): G2PhaseDispatchIntent? =
        phaseDao.getExpected(executionId)?.toIntent()

    override fun getPhaseIntents(executionId: String): List<G2PhaseDispatchIntent> =
        phaseDao.getAllForExecution(executionId).map(G2DirectoryExecutionPhaseEntity::toIntent)
}
