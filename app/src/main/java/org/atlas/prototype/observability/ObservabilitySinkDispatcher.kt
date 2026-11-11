package org.atlas.prototype.observability

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.atlas.prototype.observability.codec.SafeEventSnapshot
import org.atlas.prototype.observability.codec.SnapshotRejection
import org.atlas.prototype.observability.codec.SnapshotResult
import org.atlas.prototype.observability.journal.ExecutionJournalRepository
import org.atlas.prototype.observability.journal.JournalAppendResult
import org.atlas.prototype.observability.sink.FileDiagnosticSink
import org.atlas.prototype.observability.sink.FileAdmissionOutcome
import java.util.UUID

enum class FileAdmissionResult {
    ACCEPTED, ACCEPTED_AFTER_COALESCING, DROPPED_CONTENTION, DROPPED_OVERFLOW,
    REJECTED_POLICY, REJECTED_INVALID, REJECTED_OVERSIZE, REJECTED_CLOSED,
    REJECTED_DEGRADED, ADMISSION_FAILED
}

sealed interface ObservabilityDispatchResult {
    data class Rejected(val reason: SnapshotRejection) : ObservabilityDispatchResult

    data class Attempted(
        val eventId: UUID,
        val file: FileAdmissionResult,
        val journal: JournalAppendResult
    ) : ObservabilityDispatchResult
}

/**
 * Independent fan-out boundary for one canonical event. It captures one safe immutable
 * snapshot, then attempts each injected sink independently on the supplied I/O dispatcher.
 *
 * There is deliberately no cross-sink transaction, retry, fallback serialization, or
 * producer integration here. Cancellation propagates and may leave partial delivery.
 */
class ObservabilitySinkDispatcher(
    private val fileOffer: (SafeEventSnapshot) -> FileAdmissionOutcome,
    private val journalAppend: suspend (SafeEventSnapshot) -> JournalAppendResult,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    constructor(
        fileSink: FileDiagnosticSink,
        journal: ExecutionJournalRepository,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ) : this(fileSink::offer, journal::appendValidatedSnapshot, ioDispatcher)

    suspend fun dispatch(event: org.atlas.prototype.observability.model.AtlasEvent): ObservabilityDispatchResult =
        withContext(ioDispatcher) {
            val snapshot = when (val captured = SafeEventSnapshot.capture(event)) {
                is SnapshotResult.Accepted -> captured.snapshot
                is SnapshotResult.Rejected -> return@withContext ObservabilityDispatchResult.Rejected(captured.reason)
            }

            val fileResult = try {
                when (fileOffer(snapshot)) {
                    FileAdmissionOutcome.ACCEPTED -> FileAdmissionResult.ACCEPTED
                    FileAdmissionOutcome.ACCEPTED_AFTER_COALESCING -> FileAdmissionResult.ACCEPTED_AFTER_COALESCING
                    FileAdmissionOutcome.DROPPED_CONTENTION -> FileAdmissionResult.DROPPED_CONTENTION
                    FileAdmissionOutcome.DROPPED_OVERFLOW -> FileAdmissionResult.DROPPED_OVERFLOW
                    FileAdmissionOutcome.REJECTED_POLICY -> FileAdmissionResult.REJECTED_POLICY
                    FileAdmissionOutcome.REJECTED_INVALID -> FileAdmissionResult.REJECTED_INVALID
                    FileAdmissionOutcome.REJECTED_OVERSIZE -> FileAdmissionResult.REJECTED_OVERSIZE
                    FileAdmissionOutcome.REJECTED_CLOSED -> FileAdmissionResult.REJECTED_CLOSED
                    FileAdmissionOutcome.REJECTED_DEGRADED -> FileAdmissionResult.REJECTED_DEGRADED
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                FileAdmissionResult.ADMISSION_FAILED
            }

            val journalResult = try {
                journalAppend(snapshot)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                JournalAppendResult.Failed
            }

            ObservabilityDispatchResult.Attempted(
                eventId = snapshot.event.eventId,
                file = fileResult,
                journal = journalResult
            )
        }
}
