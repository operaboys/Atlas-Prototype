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
        if (event.recordingClass == RecordingClass.P2 || event.recordingClass.P3) {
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
                        return@withTransction JournalAppendResult.Duplicate(existing.sequence)
                    }
                    return@withTransaction JournalAppendResult.Conflict
                }

                val nextSequence = (dao.maxSequence(stream.first, stream.second) ?: 0LH
ÈSˆ[Ëš[œÙ\
ˆ^Xİ][Û’›İ\›˜[[]Jˆ]™[YH]™[™]™[YÔİš[™Ê
Kˆİ™X[U\HHİ™X[K™š\œİˆİ™X[RYHİ™X[KœÙXÛÛ™ˆÙ\]Y[˜ÙHH™^Ù\]Y[˜ÙKˆXİ[Û’YH]™[˜Xİ[Û’YËÔİš[™Ê
KˆØØİ\œ™Y]\ØÚ\ÈH]™[›ØØİ\œ™Y]\ØÚ\Ëˆ[˜ÛÙY]™[H[˜ÛÙYˆ
Bˆ
Bˆ›İ\›˜[\[™™\İ[\[™Y
™^Ù\]Y[˜ÙJBˆBˆHØ]Ú
Ø[˜Ù[YˆØ[˜Ù[][Û‘^Ù\[ÛŠHÂˆ›İÈØ[˜Ù[YˆHØ]Ú
Îˆ^Ù\[ÛŠHÂˆ›İ\›˜[\[™™\İ[‘˜Z[YˆBˆB‚ˆİ\Ü[™[ˆ™XYXİ[ÛŠXİ[Û’YˆURQ[Z]ˆ[HPVÔ‘PQÓSRU
Nˆ›İ\›˜[™XY™\İ[Bˆ™XYİ™X[J›İ\›˜[İ™X[U\KPÕSÓ‹Xİ[Û’Y[Z]
B‚ˆİ\Ü[™[ˆ™XY^Xİ][ÛŠ^Xİ][Û’YˆURQ[Z]ˆ[HPVÔ‘PQÓSRU
Nˆ›İ\›˜[™XY™\İ[Bˆ™XYİ™X[J›İ\›˜[İ™X[U\K‘VPÕUSÓ‹^Xİ][Û’Y[Z]
B‚ˆš]˜]Hİ\Ü[™[ˆ™XYİ™X[Jˆİ™X[U\Nˆ›İ\›˜[İ™X[U\Kˆİ™X[RYˆURQˆ[Z]ˆ[ˆ
Nˆ›İ\›˜[™XY™\İ[ÂˆYˆ
[Z]›İ[ˆK‹“PVÔ‘PQÓSRU
HÂˆ™]\›ˆ›İ\›˜[™XY™\İ[”™Z™XİY
›İ\›˜[™Z™Xİ[Û‹’S•SQÓSRU
BˆBˆ™]\›ˆHÂˆ˜[›İÜÈH[Ë™Ù]›Ü”İ™X[Jİ™X[U\Kİ™X[RYÔİš[™Ê
K[Z]
Bˆ˜[™XÛÜ™ÈH\œ˜^S\İ›İ\›˜[™XÛÜ™Š›İÜËœÚ^™JBˆ›Üˆ
›İÈ[ˆ›İÜÊHÂˆÚ[ˆ
˜[XÛÙYH]\Ñ]™[ÛÙXË™XÛÙJ›İË™[˜ÛÙY]™[
JHÂˆ\ÈXÛÙT™\İ[XØÙ\YOˆÂˆ˜[]™[HXÛÙYœÛ˜\Úİ™]™[ˆ˜[^XİYØÛÜHHÚ[ˆ
İ™X[U\JHÂˆ›İ\›˜[İ™X[U\KPÕSÓˆOˆ]™[ØÛÜKPÕSÓ‚ˆ›İ\›˜[İ™X[U\K‘VPÕUÓˆOˆ]™[ØÛÜK‘VPÕUSÓ‚ˆBˆ˜[^XİYİ™X[RYHÚ[ˆ
İ™X[U\JHÂˆ›İ\›˜[İ™X[U\KPÕSÓˆOˆ]™[˜Xİ[Û’YËÔİš[™Ê
Bˆ›İ\›˜[İ™X[U\K‘VPÕUÓˆOˆ]™[™^Xİ][Û’YËÔİš[™Ê
BˆBˆYˆ
›İËœÙ\]Y[˜ÙHHˆ]™[™]™[YÔİš[™Ê
HOH›İË™]™[Yˆ]™[œØÛÜHOH^XİYØÛÜHˆ^XİYİ™X[RYOH›İËœİ™X[RYˆ]™[˜Xİ[Û’YËÔİš[™Ê
HOH›İË˜Xİ[Û’Yˆ]™[›ØØİ\œ™Y]\ØÚ\ÈOH›İË›ØØİ\œ™Y]\ØÚ\Èˆ
İ™X[U\HOH›İ\›˜[İ™X[U\KPÕSÓˆ	‰ˆ]™[™^Xİ][Û’YOH[
Bˆ
H™]\›ˆ›İ\›˜[™XY™\İ[‘˜Z[Yˆ™XÛÜ™È
ÏH›İ\›˜[™XÛÜ™
›İËœÙ\]Y[˜ÙKXÛÙYœÛ˜\Úİ
BˆBˆXÛÙT™\İ[’[˜[YOˆ™]\›ˆ›İ\›˜[™XY™\İ[‘˜Z[YˆBˆBˆ›İ\›˜[™XY™\İ[”İXØÙ\ÜÊ™XÛÜ™ÊBˆHØ]Ú
Ø[˜Ù[YˆØ[˜Ù[][Û‘^Ù\[ÛŠHÂˆ›İÈØ[˜Ù[YˆHØ]Ú
Îˆ^Ù\[ÛŠHÂˆ›İ\›˜[™XY™\İ[‘˜Z[YˆBˆB‚ˆİ\Ü[™[ˆÛİ[›Ü‘^Xİ][ÛŠ^Xİ][Û’YˆURQ
Nˆ[ÈBˆÛİ[›Ü”İ™X[J›İ\›˜[İ™X[U\K‘VPÕUSÓ‹^Xİ][Û’Y
B‚ˆİ\Ü[™[ˆÛİ[›ÜXİ[ÛŠXİ[Û’YˆURQ
Nˆ[ÈBˆÛİ[›Ü”İ™X[J›İ\›˜[İ™X[U\KPÕSÓ‹Xİ[Û’Y
B‚ˆš]˜]Hİ\Ü[™[ˆÛİ[›Ü”İ™X[Jİ™X[U\Nˆ›İ\›˜[İ™X[U\Kİ™X[RYˆURQ
Nˆ[ÈBˆHÂˆ[Ë˜Ûİ[›Ü”İ™X[Jİ™X[U\Kİ™X[RYÔİš[™Ê
JBˆHØ]Ú
Ø[˜Ù[YˆØ[˜Ù[][Û‘^Ù\[ÛŠHÂˆ›İÈØ[˜Ù[YˆHØ]Ú
Îˆ^Ù\[ÛŠHÂˆ[ˆB‚ˆÛÛ\[š[ÛˆØš™XİÂˆÛÛœİ˜[PVÔ‘PQÓSRUHLˆBŸB