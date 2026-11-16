package org.atlas.prototype.infrastructure.persistence

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.atlas.prototype.observability.codec.AtlasEventCodec
import org.atlas.prototype.observability.codec.SafeEventSnapshot
import org.atlas.prototype.observability.codec.SnapshotResult
import org.atlas.prototype.observability.model.AtlasEvent
import org.atlas.prototype.observability.model.EventScope
import org.atlas.prototype.observability.privacy.EventPrivacyPolicy

sealed interface Experiment5ExecutionCommitResult {
    data class Committed(
        val execution: Experiment5ExecutionEntity,
        val outboxEvent: ExecutionOutboxEntity
    ) : Experiment5ExecutionCommitResult

    data class Rejected(val reason: Experiment5ExecutionCommitRejection) : Experiment5ExecutionCommitResult
    data object Conflict : Experiment5ExecutionCommitResult
    data object Failed : Experiment5ExecutionCommitResult
}

enum class Experiment5ExecutionCommitRejection {
    INVALID_EXECUTION,
    INVALID_REVISION,
    INVALID_TIMESTAMP,
    INVALID_EVENT,
    EVENT_EXECUTION_MISMATCH,
    EVENT_TOO_LARGE,
    OUTBOX_CAPACITY_EXHAUSTED,
    EXECUTION_ALREADY_ACTIVE,
    ILLEGAL_TRANSITION,
    EVENT_TRANSITION_MISMATCH
}

/**
 * Atomically persists one Experiment 5 projection revision and its immutable Journal Outbox event.
 *
 * This repository receives an already-constructed event so its event ID is stable across any
 * delivery retry. It is injected with the dedicated Experiment5ExecutionDatabase, not the G2
 * or Journal database. The Outbox sequence is the projection revision: exactly one canonical
 * Execution-scope event is committed for each successful projection revision. This remains
 * monotonic after acknowledged Outbox rows are deleted.
 *
 * The repository is database-instance injected. It never builds or selects an application
 * database, performs Termux IPC, dispatches commands, or delivers events to the Journal.
 */
class RoomExperiment5ExecutionRepository(
    private val database: Experiment5ExecutionDatabase
) : Experiment5ExecutionPersistence {
    private val executionDao = database.experiment5ExecutionDao()
    private val outboxDao = database.executionOutboxDao()

    override suspend fun get(executionId: String): Experiment5ExecutionReadResult = try {
        withContext(Dispatchers.IO) {
            executionDao.get(executionId)?.let { Experiment5ExecutionReadResult.Found(it) }
                ?: Experiment5ExecutionReadResult.Missing
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        Experiment5ExecutionReadResult.Failed
    }

    override suspend fun getNonTerminal(): List<Experiment5ExecutionEntity>? = try {
        withContext(Dispatchers.IO) { executionDao.getNonTerminal() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    override suspend fun create(
        execution: Experiment5ExecutionEntity,
        event: AtlasEvent
    ): Experiment5ExecutionCommitResult = commit(
        expectedRevision = null,
        nextExecution = execution,
        event = event
    )

    override suspend fun transition(
        expectedRevision: Long,
        nextExecution: Experiment5ExecutionEntity,
        event: AtlasEvent
    ): Experiment5ExecutionCommitResult = commit(
        expectedRevision = expectedRevision,
        nextExecution = nextExecution,
        event = event
    )

    private suspend fun commit(
        expectedRevision: Long?,
        nextExecution: Experiment5ExecutionEntity,
        event: AtlasEvent
    ): Experiment5ExecutionCommitResult {
        validateExecution(nextExecution, expectedRevision)?.let {
            return Experiment5ExecutionCommitResult.Rejected(it)
        }

        if (event.scope != EventScope.EXECUTION ||
            event.executionId?.toString() != nextExecution.executionId
        ) {
            return Experiment5ExecutionCommitResult.Rejected(
                Experiment5ExecutionCommitRejection.EVENT_EXECUTION_MISMATCH
            )
        }

        val currentSnapshot = try {
            withContext(Dispatchers.IO) { executionDao.get(nextExecution.executionId) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return Experiment5ExecutionCommitResult.Failed
        }

        if (expectedRevision == null) {
            if (currentSnapshot != null) return Experiment5ExecutionCommitResult.Conflict
        } else if (currentSnapshot == null || currentSnapshot.revision != expectedRevision) {
            return Experiment5ExecutionCommitResult.Conflict
        }

        when (Experiment5ExecutionTransitionValidator.validate(currentSnapshot, nextExecution, event)) {
            Experiment5ExecutionTransitionValidationError.ILLEGAL_TRANSITION ->
                return Experiment5ExecutionCommitResult.Rejected(
                    Experiment5ExecutionCommitRejection.ILLEGAL_TRANSITION
                )
            Experiment5ExecutionTransitionValidationError.EVENT_TRANSITION_MISMATCH ->
                return Experiment5ExecutionCommitResult.Rejected(
                    Experiment5ExecutionCommitRejection.EVENT_TRANSITION_MISMATCH
                )
            null -> Unit
        }

        val snapshot = when (val captured = SafeEventSnapshot.capture(event)) {
            is SnapshotResult.Accepted -> captured.snapshot
            is SnapshotResult.Rejected -> return Experiment5ExecutionCommitResult.Rejected(
                Experiment5ExecutionCommitRejection.INVALID_EVENT
            )
        }
        if (!EventPrivacyPolicy.allowsP0P1Only(snapshot.event)) {
            return Experiment5ExecutionCommitResult.Rejected(
                Experiment5ExecutionCommitRejection.INVALID_EVENT
            )
        }

        val encoded = try {
            AtlasEventCodec.encode(snapshot)
        } catch (_: Exception) {
            return Experiment5ExecutionCommitResult.Rejected(
                Experiment5ExecutionCommitRejection.INVALID_EVENT
            )
        }
        val encodedBytes = encoded.toByteArray(Charsets.UTF_8).size
        if (encoded.isEmpty() || encodedBytes > MAX_ENCODED_EVENT_BYTES) {
            return Experiment5ExecutionCommitResult.Rejected(
                Experiment5ExecutionCommitRejection.EVENT_TOO_LARGE
            )
        }

        val outboxEvent = ExecutionOutboxEntity(
            eventId = snapshot.event.eventId.toString(),
            executionId = nextExecution.executionId,
            sequence = nextExecution.revision,
            occurredAtEpochMs = snapshot.event.occurredAtEpochMs,
            createdAtEpochMs = nextExecution.updatedAtEpochMs,
            encodedEvent = encoded
        )

        return try {
            database.withTransaction {
                val current = executionDao.get(nextExecution.executionId)

                if (outboxDao.get(outboxEvent.eventId) != null) {
                    return@withTransaction Experiment5ExecutionCommitResult.Conflict
                }

                val currentRows = outboxDao.countAll()
                val currentBytes = outboxDao.totalEncodedBytes()
                if (currentRows + 1 > MAX_OUTBOX_ROWS ||
                    currentBytes + encodedBytes > MAX_OUTBOX_BYTES
                ) {
                    return@withTransaction Experiment5ExecutionCommitResult.Rejected(
                        Experiment5ExecutionCommitRejection.OUTBOX_CAPACITY_EXHAUSTED
                    )
                }

                if (expectedRevision == null) {
                    if (current != null) {
                        return@withTransaction Experiment5ExecutionCommitResult.Conflict
                    }
                    if (executionDao.getNonTerminal().isNotEmpty()) {
                        return@withTransaction Experiment5ExecutionCommitResult.Rejected(
                            Experiment5ExecutionCommitRejection.EXECUTION_ALREADY_ACTIVE
                        )
                    }
                    if (currentRows + RESERVED_ROWS > MAX_OUTBOX_ROWS ||
                        currentBytes + RESERVED_BYTES > MAX_OUTBOX_BYTES
                    ) {
                        return@withTransaction Experiment5ExecutionCommitResult.Rejected(
                            Experiment5ExecutionCommitRejection.OUTBOX_CAPACITY_EXHAUSTED
                        )
                    }
                    executionDao.insert(nextExecution)
                } else {
                    if (current == null || current.revision != expectedRevision) {
                        return@withTransaction Experiment5ExecutionCommitResult.Conflict
                    }
                    if (nextExecution.createdAtEpochMs != current.createdAtEpochMs ||
                        nextExecution.updatedAtEpochMs < current.updatedAtEpochMs
                    ) {
                        return@withTransaction Experiment5ExecutionCommitResult.Rejected(
                            Experiment5ExecutionCommitRejection.INVALID_TIMESTAMP
                        )
                    }
                    if (executionDao.update(nextExecution) != 1) {
                        return@withTransaction Experiment5ExecutionCommitResult.Conflict
                    }
                }

                // If this insert fails (including a stream-sequence uniqueness violation),
                // Room rolls the projection write back with the same transaction.
                outboxDao.insert(outboxEvent)

                Experiment5ExecutionCommitResult.Committed(
                    execution = nextExecution,
                    outboxEvent = outboxEvent
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Experiment5ExecutionCommitResult.Failed
        }
    }

    private fun validateExecution(
        execution: Experiment5ExecutionEntity,
        expectedRevision: Long?
    ): Experiment5ExecutionCommitRejection? {
        if (execution.executionId.isBlank() ||
            Experiment5ExecutionState.values().none { it.name == execution.state } ||
            Experiment5DispatchState.values().none { it.name == execution.dispatchState }
        ) {
            return Experiment5ExecutionCommitRejection.INVALID_EXECUTION
        }
        if (execution.revision <= 0L ||
            (expectedRevision == null && execution.revision != INITIAL_REVISION) ||
            (expectedRevision != null &&
                (expectedRevision <= 0L || expectedRevision == Long.MAX_VALUE ||
                    execution.revision != expectedRevision + 1L))
        ) {
            return Experiment5ExecutionCommitRejection.INVALID_REVISION
        }
        if (execution.createdAtEpochMs <= 0L ||
            execution.updatedAtEpochMs < execution.createdAtEpochMs
        ) {
            return Experiment5ExecutionCommitRejection.INVALID_TIMESTAMP
        }
        return null
    }

    companion object {
        private const val INITIAL_REVISION = 1L
        const val MAX_OUTBOX_ROWS = 256
        const val MAX_OUTBOX_BYTES = 4L * 1024L * 1024L
        const val MAX_ENCODED_EVENT_BYTES = 32 * 1024
        const val RESERVED_ROWS = 6
        const val RESERVED_BYTES = 6L * 32L * 1024L
    }
}
