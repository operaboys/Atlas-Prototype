package org.atlas.prototype.infrastructure.persistence

import androidx.room.Entity
import androidx.room.Index
import org.atlas.prototype.domain.files.DirectoryExecutionRepository

/**
 * Durable, G2-only dispatch intent for one RUN_COMMAND phase.
 *
 * The row must be committed before the transport boundary is crossed. A row therefore
 * means dispatch may have happened; it is not evidence that dispatch or execution succeeded.
 */
data class G2PhaseDispatchIntent(
    val executionId: String,
    val phase: String,
    val resultDirectoryId: String,
    val expectedAction: String,
    val intentRecordedAtEpochMillis: Long
)

data class G2PhaseCallback(
    val executionId: String,
    val phase: String,
    val resultDirectoryId: String,
    val action: String
)

enum class G2PhaseIntentRegistration {
    REGISTERED,
    ALREADY_REGISTERED,
    INVALID_INPUT,
    EXECUTION_NOT_FOUND,
    EXECUTION_TERMINAL,
    PREVIOUS_PHASE_PENDING,
    CONFLICT
}

enum class G2PhaseCallbackAcceptance {
    ACCEPTED,
    EXECUTION_NOT_FOUND,
    EXECUTION_TERMINAL,
    NO_EXPECTED_PHASE,
    TUPLE_MISMATCH,
    ACTION_MISMATCH,
    DUPLICATE
}

enum class G2PhaseResolution {
    RESOLVED,
    EXECUTION_NOT_FOUND,
    EXECUTION_TERMINAL,
    NO_EXPECTED_PHASE,
    TUPLE_MISMATCH,
    CALLBACK_NOT_ACCEPTED,
    ALREADY_RESOLVED
}

interface G2PhaseIntentRepository {
    /** Only REGISTERED authorizes a caller to cross the dispatch boundary. */
    fun recordPhaseDispatchIntent(intent: G2PhaseDispatchIntent): G2PhaseIntentRegistration

    /** Atomically consumes the callback only when it matches the latest persisted expectation. */
    fun acceptPhaseCallback(callback: G2PhaseCallback, acceptedAtEpochMillis: Long): G2PhaseCallbackAcceptance

    /**
     * Records that the accepted callback's phase result has been parsed and validated.
     * Callback receipt alone must never unlock the next phase.
     */
    fun markPhaseResolved(
        executionId: String,
        phase: String,
        resultDirectoryId: String,
        resolvedAtEpochMillis: Long
    ): G2PhaseResolution

    /** Marks a phase resolved only after startup recovery validates its exact registered result marker. */
    fun markPhaseResolvedFromRecovery(
        executionId: String,
        phase: String,
        resultDirectoryId: String,
        resolvedAtEpochMillis: Long
    ): G2PhaseResolution

    fun getExpectedPhase(executionId: String): G2PhaseDispatchIntent?
    fun getPhaseIntents(executionId: String): List<G2PhaseDispatchIntent>
}

@Entity(
    tableName = "g2_directory_execution_phases",
    primaryKeys = ["executionId", "phase"],
    indices = [
        Index(value = ["executionId", "sequence"], unique = true),
        Index(value = ["executionId", "resultDirectoryId"], unique = true)
    ]
)
data class G2DirectoryExecutionPhaseEntity(
    val executionId: String,
    val phase: String,
    val sequence: Int,
    val resultDirectoryId: String,
    val expectedAction: String,
    val intentRecordedAtEpochMillis: Long,
    val callbackAcceptedAtEpochMillis: Long?,
    val phaseResolvedAtEpochMillis: Long?
) {
    fun toIntent() = G2PhaseDispatchIntent(
        executionId = executionId,
        phase = phase,
        resultDirectoryId = resultDirectoryId,
        expectedAction = expectedAction,
        intentRecordedAtEpochMillis = intentRecordedAtEpochMillis
    )

    companion object {
        fun fromIntent(intent: G2PhaseDispatchIntent, sequence: Int) =
            G2DirectoryExecutionPhaseEntity(
                executionId = intent.executionId,
                phase = intent.phase,
                sequence = sequence,
                resultDirectoryId = intent.resultDirectoryId,
                expectedAction = intent.expectedAction,
                intentRecordedAtEpochMillis = intent.intentRecordedAtEpochMillis,
                callbackAcceptedAtEpochMillis = null,
                phaseResolvedAtEpochMillis = null
            )
    }
}

/** Type-safe marker for the isolated G2 database; the active repository does not implement it. */
interface G2ExecutionStore : DirectoryExecutionRepository, G2PhaseIntentRepository
