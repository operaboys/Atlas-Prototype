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
import java.util.UUID

enum class FileAdmissionResult { ACCEPTED, REJECTED, FAILED }

sealed interface ObservabilityDispatchResult {
    data class Rejected(val reason: SnapshotRejection) : ObservabilityDispatchResult

    data class Dispatched(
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
    private val fileOffer: (SafeEventSnapshot) -> Boolean,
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
                if (fileOffer(snapshot)) FileAdmissionResult.ACCEPTED else FileAdmissionResult.REJECTED
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                FileAdmissionResult.FAILED
            }

            val journalResult = try {
                journalAppend(snapshot)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                JournalAppendResult.Failed
            }

            ObservabilityDispatchResult.Dispatched(
                eventId = snapshot.event.eventId,
                file = fileResult,
                journal = journalResult
            )
        }
}
