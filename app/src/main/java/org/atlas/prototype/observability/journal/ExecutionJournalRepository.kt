package org.atlas.prototype.observability.journal

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import org.atlas.prototype.observability.codec.AtlasEventCodec
import org.atlas.prototype.observability.codec.DecodeResult
import org.atlas.prototype.observability.codec.SafeEventSnapshot
import org.atlas.prototype.observability.codec.SnapshotResult
import org.atlas.prototype.observability.model.EventScope
import org.atlas.prototype.observability.model.RecordingClass
import java.util.UUID

sealed interface JournalAppendResult {
    data class Appended(val sequence: Long) : JournalAppendResult
    data class Duplicate(val sequence: Long) : JournalAppendResult
    data object Conflict : JournalAppendResult
    data class Rejected(val reason: JournalRejection) : JournalAppendResult
    data object Failed : JournalAppendResult
}

sealed interface JournalReadResult {
    data class Success(val records: List<JournalRecord>) : JournalReadResult
    data class Rejected(val reason: JournalRejection) : JournalReadResult
    data object Failed : JournalReadResult
}

data class JournalRecord(
    val sequence: Long,
    val snapshot: SafeEventSnapshot
)

enum class JournalRejection {
    INVALID_EVENT,
    NON_JOURNAL_SCOPE,
    MISSING_ACTION_ID,
    MISSING_EXECUTION_ID,
    INVALID_LIMIT
}

/**
 * Testable isolated adapter. The caller supplies a database instance; this class never builds,
 * locates, or selects an application database and never participates in execution outcomes.
 */
class ExecutionJournalRepository(
    private val database: ExecutionJournalDatabase
) {
    private val dao = database.executionJournalDao()

    suspend fun append(snapshot: SafeEventSnapshot): JournalAppendResult {
        val event = snapshot.event
        if (event.recordingClass == RecordingClass.P2 || event.recordingClass == RecordingClass.P3) {
            return JournalAppendResult.Rejected(JournalRejection.INVALID_EVENT)
        }
        val safeSnapshot = when (val captured = SafeEventSnapshot.capture(event)) {
            is SnapshotResult.Accepted -> captured.snapshot
            is SnapshotResult.Rejected -> return JournalAppendResult.Rejected(JournalRejection.INVALID_EVENT)
        }
        return appendValidatedSnapshot(safeSnapshot)
    }

    internal suspend fun appendValidatedSnapshot(
        safeSnapshot: SafeEventSnapshot
    ): JournalAppendResult {
        val event = safeSnapshot.event
        if (event.recordingClass == RecordingClass.P2 || event.recordingClass == RecordingClass.P3) {
            return JournalAppendResult.Rejected(JournalRejection.INVALID_EVENT)
        }

        val stream = when (event.scope) {
            EventScope.ACTION -> {
                val actionId = event.actionId
                    ?: return JournalAppendResult.Rejected(JournalRejection.MISSING_ACTION_ID)
                if (event.executionId != null) {
                    return JournalAppendResult.Rejected(JournalRejection.INVALID_EVENT)
                }
                JournalStreamType.ACTION to actionId.toString()
            }
            EventScope.EXECUTION -> {
                val executionId = event.executionId
                    ?: return JournalAppendResult.Rejected(JournalRejection.MISSING_EXECUTION_ID)
                JournalStreamType.EXECUTION to executionId.toString()
            }
            EventScope.APPLICATION ->
                return JournalAppendResult.Rejected(JournalRejection.NON_JOURNAL_SCOPE)
        }

        val encoded = try {
            AtlasEventCodec.encode(safeSnapshot)
        } catch (_: Exception) {
            return JournalAppendResult.Rejected(JournalRejection.INVALID_EVENT)
        }

        return try {
            database.withTransaction {
                val existing = dao.findByEventId(event.eventId.toString())
                if (existing != null) {
                    if (existing.streamType == stream.first &&
                        existing.streamId == stream.second &&
                        existing.actionId == event.actionId?.toString() &&
                        existing.encodedEvent == encoded
                    ) {
                        return@withTransaction JournalAppendResult.Duplicate(existing.sequence)
                    }
                    return@withTransaction JournalAppendResult.Conflict
                }

                val nextSequence = (dao.maxSequence(stream.first, stream.second) ?: 0L) + 1L
                dao.insert(
                    ExecutionJournalEntity(
                        eventId = event.eventId.toString(),
                        streamType = stream.first,
                        streamId = stream.second,
                        sequence = nextSequence,
                        actionId = event.actionId?.toString(),
                        occurredAtEpochMs = event.occurredAtEpochMs,
                        encodedEvent = encoded
                    )
                )
                JournalAppendResult.Appended(nextSequence)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            JournalAppendResult.Failed
        }
    }

    suspend fun readAction(
        actionId: UUID,
        limit: Int = MAX_READ_LIMIT
    ): JournalReadResult = readStream(JournalStreamType.ACTION, actionId, limit)

    suspend fun readExecution(
        executionId: UUID,
        limit: Int = MAX_READ_LIMIT
    ): JournalReadResult = readStream(JournalStreamType.EXECUTION, executionId, limit)

    private suspend fun readStream(
        streamType: JournalStreamType,
        streamId: UUID,
        limit: Int
    ): JournalReadResult {
        if (limit !in 1..MAX_READ_LIMIT) {
            return JournalReadResult.Rejected(JournalRejection.INVALID_LIMIT)
        }
        return try {
            val rows = dao.getForStream(streamType, streamId.toString(), limit)
            val records = ArrayList<JournalRecord>(rows.size)
            for (row in rows) {
                when (val decoded = AtlasEventCodec.decode(row.encodedEvent)) {
                    is DecodeResult.Accepted -> {
                        val event = decoded.snapshot.event
                        val expectedScope = when (streamType) {
                            JournalStreamType.ACTION -> EventScope.ACTION
                            JournalStreamType.EXECUTION -> EventScope.EXECUTION
                        }
                        val expectedStreamId = when (streamType) {
                            JournalStreamType.ACTION -> event.actionId?.toString()
                            JournalStreamType.EXECUTION -> event.executionId?.toString()
                        }
                        if (row.sequence <= 0L ||
                            event.eventId.toString() != row.eventId ||
                            event.scope != expectedScope ||
                            expectedStreamId != row.streamId ||
                            event.actionId?.toString() != row.actionId ||
                            event.occurredAtEpochMs != row.occurredAtEpochMs ||
                            (streamType == JournalStreamType.ACTION && event.executionId != null)
                        ) {
                            return JournalReadResult.Failed
                        }
                        records += JournalRecord(row.sequence, decoded.snapshot)
                    }
                    DecodeResult.Invalid -> return JournalReadResult.Failed
                }
            }
            JournalReadResult.Success(records)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            JournalReadResult.Failed
        }
    }

    suspend fun countForExecution(executionId: UUID): Int? =
        countForStream(JournalStreamType.EXECUTION, executionId)

    suspend fun countForAction(actionId: UUID): Int? =
        countForStream(JournalStreamType.ACTION, actionId)

    private suspend fun countForStream(streamType: JournalStreamType, streamId: UUID): Int? =
        try {
            dao.countForStream(streamType, streamId.toString())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }

    companion object {
        const val MAX_READ_LIMIT = 500
    }
}
