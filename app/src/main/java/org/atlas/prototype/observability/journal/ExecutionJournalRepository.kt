package org.atlas.prototype.observability.journal

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import org.atlas.prototype.observability.codec.AtlasEventCodec
import org.atlas.prototype.observability.codec.DecodeResult
import org.atlas.prototype.observability.codec.SafeEventSnapshot
import org.atlas.prototype.observability.codec.SnapshotResult
import org.atlas.prototype.observability.model.EventScope
import org.atlas.prototype.observability.privacy.EventPrivacyPolicy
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
 * Explicit prototype retention policy. Event rows are bounded by both age and count.
 * Stream sequence checkpoints remain while a stream has been active within the age window,
 * including when its event rows were evicted by the global row cap.
 */
data class JournalRetentionPolicy(
    val maxRows: Int = DEFAULT_MAX_ROWS,
    val maxAgeMs: Long = DEFAULT_MAX_AGE_MS
) {
    init {
        require(maxRows > 0)
        require(maxAgeMs > 0L)
    }

    companion object {
        const val DEFAULT_MAX_ROWS = 20_000
        const val DEFAULT_MAX_AGE_MS = 30L * 24L * 60L * 60L * 1000L
    }
}

/**
 * Testable isolated adapter. The caller supplies a database instance; this class never builds,
 * locates, or selects an application database and never participates in execution outcomes.
 */
class ExecutionJournalRepository(
    private val database: ExecutionJournalDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
    private val retentionPolicy: JournalRetentionPolicy = JournalRetentionPolicy()
) {
    private val dao = database.executionJournalDao()

    suspend fun append(snapshot: SafeEventSnapshot): JournalAppendResult {
        val event = snapshot.event
        if (!EventPrivacyPolicy.allowsP0P1Only(event)) {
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
    ): JournalAppendResult = appendSnapshot(safeSnapshot, outboxSequence = null)

    /**
     * Idempotent delivery path for the immutable Experiment 5 Outbox payload.
     * The Journal row and receipt commit in one transaction. A receipt survives ordinary
     * event-row pruning, so replay remains Duplicate while the Outbox row is outstanding.
     */
    suspend fun appendFromOutbox(
        snapshot: SafeEventSnapshot,
        outboxSequence: Long
    ): JournalAppendResult {
        val event = snapshot.event
        if (outboxSequence <= 0L ||
            event.scope != EventScope.EXECUTION ||
            event.executionId == null ||
            !EventPrivacyPolicy.allowsP0P1Only(event)
        ) {
            return JournalAppendResult.Rejected(JournalRejection.INVALID_EVENT)
        }
        val safeSnapshot = when (val captured = SafeEventSnapshot.capture(event)) {
            is SnapshotResult.Accepted -> captured.snapshot
            is SnapshotResult.Rejected -> return JournalAppendResult.Rejected(JournalRejection.INVALID_EVENT)
        }
        return appendSnapshot(safeSnapshot, outboxSequence)
    }

    /**
     * Reconcile receipts against a complete snapshot of IDs still present in the separate
     * Experiment 5 Outbox database. Callers must obtain that snapshot after acknowledgement;
     * this method never opens or guesses the Outbox database itself.
     */
    suspend fun cleanupOrphanOutboxReceipts(existingOutboxEventIds: Set<String>): Int? = try {
        database.withTransaction {
            val orphanIds = dao.getAllOutboxReceipts()
                .asSequence()
                .map { it.eventId }
                .filterNot { it in existingOutboxEventIds }
                .toList()
            orphanIds.sumOf { dao.deleteOutboxReceipt(it) }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun appendSnapshot(
        safeSnapshot: SafeEventSnapshot,
        outboxSequence: Long?
    ): JournalAppendResult {
        val event = safeSnapshot.event
        if (!EventPrivacyPolicy.allowsP0P1Only(event)) {
            return JournalAppendResult.Rejected(JournalRejection.INVALID_EVENT)
        }

        val stream = when (event.scope) {
            EventScope.ACTION -> {
                val actionId = event.actionId
                    ?: return JournalAppendResult.Rejected(JournalRejection.MISSING_ACTION_ID)
                if (event.executionId != null || outboxSequence != null) {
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
        val receiptTemplate = if (outboxSequence != null) {
            ExecutionJournalOutboxReceiptEntity(
                eventId = event.eventId.toString(),
                executionId = stream.second,
                outboxSequence = outboxSequence,
                payloadSha256 = sha256(encoded),
                journalSequence = 0L,
                storedAtEpochMs = 0L
            )
        } else null

        return try {
            database.withTransaction {
                if (receiptTemplate != null) {
                    val byEventId = dao.findOutboxReceiptByEventId(receiptTemplate.eventId)
                    if (byEventId != null) {
                        return@withTransaction if (
                            byEventId.executionId == receiptTemplate.executionId &&
                            byEventId.outboxSequence == receiptTemplate.outboxSequence &&
                            byEventId.payloadSha256 == receiptTemplate.payloadSha256
                        ) {
                            JournalAppendResult.Duplicate(byEventId.journalSequence)
                        } else {
                            JournalAppendResult.Conflict
                        }
                    }
                    val bySequence = dao.findOutboxReceiptByExecutionAndSequence(
                        receiptTemplate.executionId,
                        receiptTemplate.outboxSequence
                    )
                    if (bySequence != null) return@withTransaction JournalAppendResult.Conflict
                }

                val existing = dao.findByEventId(event.eventId.toString())
                if (existing != null) {
                    val identical = existing.streamType == stream.first &&
                        existing.streamId == stream.second &&
                        existing.actionId == event.actionId?.toString() &&
                        existing.encodedEvent == encoded
                    if (!identical) return@withTransaction JournalAppendResult.Conflict
                    if (receiptTemplate != null) {
                        dao.insertOutboxReceipt(
                            receiptTemplate.copy(
                                journalSequence = existing.sequence,
                                storedAtEpochMs = existing.storedAtEpochMs
                            )
                        )
                    }
                    return@withTransaction JournalAppendResult.Duplicate(existing.sequence)
                }

                val now = clock().coerceAtLeast(0L)
                enforceRetentionInTransaction(now)
                val previousState = dao.findStreamState(stream.first, stream.second)
                val storedAt = maxOf(now, previousState?.lastAppendedAtEpochMs ?: now)
                val previousSequence = maxOf(
                    previousState?.lastSequence ?: 0L,
                    dao.maxSequence(stream.first, stream.second) ?: 0L
                )
                val nextSequence = previousSequence + 1L

                dao.insert(
                    ExecutionJournalEntity(
                        eventId = event.eventId.toString(),
                        streamType = stream.first,
                        streamId = stream.second,
                        sequence = nextSequence,
                        actionId = event.actionId?.toString(),
                        occurredAtEpochMs = event.occurredAtEpochMs,
                        storedAtEpochMs = storedAt,
                        encodedEvent = encoded
                    )
                )
                dao.upsertStreamState(
                    JournalStreamStateEntity(
                        streamType = stream.first,
                        streamId = stream.second,
                        lastSequence = nextSequence,
                        lastAppendedAtEpochMs = storedAt
                    )
                )
                if (receiptTemplate != null) {
                    dao.insertOutboxReceipt(
                        receiptTemplate.copy(
                            journalSequence = nextSequence,
                            storedAtEpochMs = storedAt
                        )
                    )
                }
                enforceRetentionInTransaction(now)
                JournalAppendResult.Appended(nextSequence)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            JournalAppendResult.Failed
        }
    }

    private fun sha256(value: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    /**
     * May also be called during future runtime startup so age retention is enforced even
     * before the next event arrives. The operation is isolated to this journal database.
     */
    suspend fun pruneExpired() {
        try {
            database.withTransaction {
                enforceRetentionInTransaction(clock().coerceAtLeast(0L))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Retention failure is best-effort and must not escape into execution paths.
        }
    }

    private suspend fun enforceRetentionInTransaction(nowEpochMs: Long) {
        val cutoff = (nowEpochMs - retentionPolicy.maxAgeMs).coerceAtLeast(0L)
        dao.deleteExpiredEvents(cutoff)

        val excess = (dao.countAll() - retentionPolicy.maxRows).coerceAtLeast(0)
        if (excess > 0) {
            dao.deleteOldestEvents(excess)
        }

        // Keep checkpoints for active streams even if the row-count cap evicted their last row.
        // Once a stream has been inactive for the full retention window and has no rows left,
        // its compact checkpoint can be discarded; a later event starts a new stream epoch.
        dao.deleteInactiveStreamStates(cutoff)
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

    /** Reads a bounded newest slice for diagnostics without mutating retention. */
    suspend fun readRecent(limit: Int = MAX_READ_LIMIT): JournalReadResult {
        if (limit !in 1..MAX_READ_LIMIT) return JournalReadResult.Rejected(JournalRejection.INVALID_LIMIT)
        return try {
            val rows = dao.getRecent(limit).asReversed()
            val records = ArrayList<JournalRecord>(rows.size)
            for (row in rows) {
                when (val decoded = AtlasEventCodec.decode(row.encodedEvent)) {
                    is DecodeResult.Accepted -> {
                        val event = decoded.snapshot.event
                        val expectedScope = if (row.streamType == JournalStreamType.ACTION) EventScope.ACTION else EventScope.EXECUTION
                        val expectedStreamId = if (row.streamType == JournalStreamType.ACTION) event.actionId?.toString() else event.executionId?.toString()
                        if (row.sequence <= 0L || event.eventId.toString() != row.eventId || event.scope != expectedScope ||
                            expectedStreamId != row.streamId || event.actionId?.toString() != row.actionId ||
                            event.occurredAtEpochMs != row.occurredAtEpochMs ||
                            (row.streamType == JournalStreamType.ACTION && event.executionId != null)) return JournalReadResult.Failed
                        records += JournalRecord(row.sequence, decoded.snapshot)
                    }
                    DecodeResult.Invalid -> return JournalReadResult.Failed
                }
            }
            JournalReadResult.Success(records)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { JournalReadResult.Failed }
    }

    suspend fun countAll(): Int? = try { dao.countAll() }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { null }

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
