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
    NON_EXECUTION_SCOPE,
    MISSING_EXECUTION_ID,
    ACTION_ID_PRESENT,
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

    /**
     * Appends a snapshot that has already crossed SafeEventSnapshot.capture at a trusted
     * dispatcher boundary. SafeEventSnapshot has a private constructor, so callers cannot
     * manufacture an unvalidated instance. Public append() retains its own capture boundary.
     */
    internal suspend fun appendValidatedSnapshot(safeSnapshot: SafeEventSnapshot): JournalAppendResult {
        val event = safeSnapshot.event
        if (event.recordingClass == RecordingClass.P2 || event.recordingClass == RecordingClass.P3) {
            return JournalAppendResult.Rejected(JournalRejection.INVALID_EVENT)
        }
        if (event.scope != EventScope.EXECUTION) {
            return JournalAppendResult.Rejected(JournalRejection.NON_EXECUTION_SCOPE)
        }
        val executionId = event.executionId
            ?: return JournalAppendResult.Rejected(JournalRejection.MISSING_EXECUTION_ID)
        if (event.actionId != null) {
            return JournalAppendResult.Rejected(JournalRejection.ACTION_ID_PRESENT)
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
                    if (existing.executionId == executionId.toString() && existing.encodedEvent == encoded) {
                        return@withTransaction JournalAppendResult.Duplicate(existing.sequence)
                    }
                    return@withTransaction JournalAppendResult.Conflict
                }

                val nextSequence = (dao.maxSequence(executionId.toString()) ?: 0L) + 1L
                dao.insert(
                    ExecutionJournalEntity(
                        eventId = event.eventId.toString(),
                        executionId = executionId.toString(),
                        sequence = nextSequence,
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

    suspend fun readExecution(executionId: UUID, limit: Int = MAX_READ_LIMIT): JournalReadResult {
        if (limit !in 1..MAX_READ_LIMIT) {
            return JournalReadResult.Rejected(JournalRejection.INVALID_LIMIT)
        }
        return try {
            val rows = dao.getForExecution(executionId.toString(), limit)
            val records = ArrayList<JournalRecord>(rows.size)
            for (row in rows) {
                when (val decoded = AtlasEventCodec.decode(row.encodedEvent)) {
                    is DecodeResult.Accepted -> {
                        val event = decoded.snapshot.event
                        if (row.sequence <= 0L ||
                            event.eventId.toString() != row.eventId ||
                            event.scope != EventScope.EXECUTION ||
                            event.executionId?.toString() != row.executionId ||
                            event.actionId != null
                        ) return JournalReadResult.Failed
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
        try {
            dao.countForExecution(executionId.toString())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }

    companion object {
        const val MAX_READ_LIMIT = 500
    }
}
