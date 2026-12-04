package org.atlas.prototype.infrastructure.persistence

import org.atlas.prototype.observability.model.*

enum class Experiment5ExecutionTransitionValidationError {
    ILLEGAL_TRANSITION,
    EVENT_TRANSITION_MISMATCH
}

/**
 * Pure validation for the accepted Experiment 5 Projection transition contract.
 *
 * It validates the next Projection state together with the one canonical event that
 * represents that revision. It performs no persistence, dispatch, or recovery work.
 */
object Experiment5ExecutionTransitionValidator {

    fun validate(
        current: Experiment5ExecutionEntity?,
        next: Experiment5ExecutionEntity,
        event: AtlasEvent
    ): Experiment5ExecutionTransitionValidationError? {
        if (current != null && current.executionId != next.executionId) {
            return Experiment5ExecutionTransitionValidationError.ILLEGAL_TRANSITION
        }

        val currentState = current?.let { value ->
            Experiment5ExecutionState.values().firstOrNull { it.name == value.state }
                ?: return Experiment5ExecutionTransitionValidationError.ILLEGAL_TRANSITION
        }
        val currentDispatch = current?.let { value ->
            Experiment5DispatchState.values().firstOrNull { it.name == value.dispatchState }
                ?: return Experiment5ExecutionTransitionValidationError.ILLEGAL_TRANSITION
        }
        if (currentState != null && currentDispatch != null &&
            !isValidProjection(currentState, currentDispatch)
        ) {
            return Experiment5ExecutionTransitionValidationError.ILLEGAL_TRANSITION
        }
        val nextState = Experiment5ExecutionState.values().firstOrNull { it.name == next.state }
            ?: return Experiment5ExecutionTransitionValidationError.ILLEGAL_TRANSITION
        val nextDispatch = Experiment5DispatchState.values()
            .firstOrNull { it.name == next.dispatchState }
            ?: return Experiment5ExecutionTransitionValidationError.ILLEGAL_TRANSITION

        val expected = expected(currentState, currentDispatch, nextState, nextDispatch, next.exitCode)
            ?: return Experiment5ExecutionTransitionValidationError.ILLEGAL_TRANSITION

        val attributes = event.payload as? ExecutionAttributes
            ?: return Experiment5ExecutionTransitionValidationError.EVENT_TRANSITION_MISMATCH

        val exitCodeMatches = if (expected.nonZeroExitCodeRequired) {
            next.exitCode != null && next.exitCode != 0
        } else {
            next.exitCode == expected.exitCode
        }

        val matches = event.scope == EventScope.EXECUTION &&
            event.executionId?.toString() == next.executionId &&
            event.eventType == expected.eventType &&
            event.phase == expected.phase &&
            event.outcome == expected.outcome &&
            attributes.executionPhase == expected.executionPhase &&
            attributes.dispatchState == expected.dispatchState &&
            attributes.exitCode == next.exitCode &&
            exitCodeMatches &&
            next.dispatchState == expected.dispatchState.name

        return if (matches) null
        else Experiment5ExecutionTransitionValidationError.EVENT_TRANSITION_MISMATCH
    }

    private fun isValidProjection(
        state: Experiment5ExecutionState,
        dispatch: Experiment5DispatchState
    ): Boolean = when (state) {
        Experiment5ExecutionState.PREPARING,
        Experiment5ExecutionState.DISPATCH_INTENT ->
            dispatch == Experiment5DispatchState.NOT_STARTED
        Experiment5ExecutionState.DISPATCHED ->
            dispatch == Experiment5DispatchState.DISPATCHED
        Experiment5ExecutionState.UNKNOWN ->
            dispatch == Experiment5DispatchState.NOT_STARTED ||
                dispatch == Experiment5DispatchState.DISPATCHED ||
                dispatch == Experiment5DispatchState.ACKNOWLEDGED ||
                dispatch == Experiment5DispatchState.TIMED_OUT
        Experiment5ExecutionState.SUCCEEDED ->
            dispatch == Experiment5DispatchState.ACKNOWLEDGED
        Experiment5ExecutionState.FAILED ->
            dispatch == Experiment5DispatchState.NOT_STARTED ||
                dispatch == Experiment5DispatchState.ACKNOWLEDGED
        Experiment5ExecutionState.REJECTED ->
            dispatch == Experiment5DispatchState.NOT_STARTED ||
                dispatch == Experiment5DispatchState.REJECTED
    }

    private data class ExpectedEvent(
        val eventType: EventType,
        val phase: EventPhase,
        val outcome: EventOutcome,
        val executionPhase: ExecutionPhase,
        val dispatchState: DispatchState,
        val exitCode: Int? = null,
        val nonZeroExitCodeRequired: Boolean = false
    )

    private fun expected(
        current: Experiment5ExecutionState?,
        currentDispatch: Experiment5DispatchState?,
        next: Experiment5ExecutionState,
        dispatch: Experiment5DispatchState,
        exitCode: Int?
    ): ExpectedEvent? {
        if (current == null) {
            if (next != Experiment5ExecutionState.PREPARING ||
                dispatch != Experiment5DispatchState.NOT_STARTED || exitCode != null
            ) return null
            return ExpectedEvent(
                EventType.EXECUTION_PHASE_CHANGED,
                EventPhase.REQUESTED,
                EventOutcome.UNKNOWN,
                ExecutionPhase.PREPARING,
                DispatchState.NOT_STARTED
            )
        }

        if (next == Experiment5ExecutionState.SUCCEEDED ||
            next == Experiment5ExecutionState.FAILED
        ) {
            val authoritativeSource = current == Experiment5ExecutionState.DISPATCH_INTENT ||
                current == Experiment5ExecutionState.DISPATCHED ||
                current == Experiment5ExecutionState.UNKNOWN
            if (authoritativeSource) {
                if (dispatch != Experiment5DispatchState.ACKNOWLEDGED || exitCode == null) return null
                if (next == Experiment5ExecutionState.SUCCEEDED && exitCode != 0) return null
                if (next == Experiment5ExecutionState.FAILED && exitCode == 0) return null
                return if (next == Experiment5ExecutionState.SUCCEEDED) {
                    ExpectedEvent(
                        EventType.EXECUTION_COMPLETED,
                        EventPhase.COMPLETED,
                        EventOutcome.SUCCESS,
                        ExecutionPhase.TERMINAL,
                        DispatchState.ACKNOWLEDGED,
                        exitCode = 0
                    )
                } else {
                    ExpectedEvent(
                        EventType.EXECUTION_FAILED,
                        EventPhase.FAILED,
                        EventOutcome.FAILURE,
                        ExecutionPhase.TERMINAL,
                        DispatchState.ACKNOWLEDGED,
                        nonZeroExitCodeRequired = true
                    )
                }
            }
        }

        return when (current to next) {
            Experiment5ExecutionState.PREPARING to Experiment5ExecutionState.UNKNOWN ->
                if (dispatch == Experiment5DispatchState.NOT_STARTED && exitCode == null) {
                    ExpectedEvent(
                        EventType.EXECUTION_PHASE_CHANGED,
                        EventPhase.UNKNOWN,
                        EventOutcome.UNKNOWN,
                        ExecutionPhase.DISPATCHING,
                        DispatchState.NOT_STARTED
                    )
                } else null

            Experiment5ExecutionState.PREPARING to Experiment5ExecutionState.DISPATCH_INTENT ->
                if (dispatch == Experiment5DispatchState.NOT_STARTED && exitCode == null) {
                    ExpectedEvent(
                        EventType.EXECUTION_PHASE_CHANGED,
                        EventPhase.DISPATCHING,
                        EventOutcome.UNKNOWN,
                        ExecutionPhase.DISPATCHING,
                        DispatchState.NOT_STARTED
                    )
                } else null

            Experiment5ExecutionState.PREPARING to Experiment5ExecutionState.REJECTED ->
                if (dispatch == Experiment5DispatchState.NOT_STARTED && exitCode == null) {
                    ExpectedEvent(
                        EventType.EXECUTION_PHASE_CHANGED,
                        EventPhase.FAILED,
                        EventOutcome.REJECTED,
                        ExecutionPhase.TERMINAL,
                        DispatchState.NOT_STARTED
                    )
                } else null

            Experiment5ExecutionState.PREPARING to Experiment5ExecutionState.FAILED ->
                if (dispatch == Experiment5DispatchState.NOT_STARTED && exitCode == null) {
                    ExpectedEvent(
                        EventType.EXECUTION_FAILED,
                        EventPhase.FAILED,
                        EventOutcome.FAILURE,
                        ExecutionPhase.TERMINAL,
                        DispatchState.NOT_STARTED
                    )
                } else null

            Experiment5ExecutionState.DISPATCH_INTENT to Experiment5ExecutionState.DISPATCHED ->
                if (dispatch == Experiment5DispatchState.DISPATCHED && exitCode == null) {
                    ExpectedEvent(
                        EventType.EXECUTION_DISPATCHED,
                        EventPhase.ACCEPTED,
                        EventOutcome.UNKNOWN,
                        ExecutionPhase.DISPATCHING,
                        DispatchState.DISPATCHED
                    )
                } else null

            Experiment5ExecutionState.DISPATCH_INTENT to Experiment5ExecutionState.REJECTED ->
                if (dispatch == Experiment5DispatchState.REJECTED && exitCode == null) {
                    ExpectedEvent(
                        EventType.EXECUTION_PHASE_CHANGED,
                        EventPhase.FAILED,
                        EventOutcome.REJECTED,
                        ExecutionPhase.TERMINAL,
                        DispatchState.REJECTED
                    )
                } else null

            Experiment5ExecutionState.DISPATCHED to Experiment5ExecutionState.REJECTED,
            Experiment5ExecutionState.UNKNOWN to Experiment5ExecutionState.REJECTED ->
                if (dispatch == Experiment5DispatchState.REJECTED && exitCode == null) ExpectedEvent(
                    EventType.EXECUTION_PHASE_CHANGED,
                    EventPhase.FAILED,
                    EventOutcome.REJECTED,
                    ExecutionPhase.TERMINAL,
                    DispatchState.REJECTED
                ) else null

            Experiment5ExecutionState.DISPATCH_INTENT to Experiment5ExecutionState.UNKNOWN ->
                when (dispatch) {
                    Experiment5DispatchState.NOT_STARTED -> if (exitCode == null) ExpectedEvent(
                        EventType.EXECUTION_PHASE_CHANGED,
                        EventPhase.UNKNOWN,
                        EventOutcome.UNKNOWN,
                        ExecutionPhase.DISPATCHING,
                        DispatchState.NOT_STARTED
                    ) else null
                    Experiment5DispatchState.ACKNOWLEDGED -> if (exitCode == null) ExpectedEvent(
                        EventType.EXECUTION_PHASE_CHANGED,
                        EventPhase.CALLBACK_RECEIVED,
                        EventOutcome.UNKNOWN,
                        ExecutionPhase.WAITING_CALLBACK,
                        DispatchState.ACKNOWLEDGED
                    ) else null
                    else -> null
                }

            Experiment5ExecutionState.UNKNOWN to Experiment5ExecutionState.UNKNOWN ->
                if (dispatch == Experiment5DispatchState.ACKNOWLEDGED &&
                    currentDispatch != Experiment5DispatchState.ACKNOWLEDGED && exitCode == null
                ) ExpectedEvent(
                    EventType.EXECUTION_PHASE_CHANGED,
                    EventPhase.CALLBACK_RECEIVED,
                    EventOutcome.UNKNOWN,
                    ExecutionPhase.WAITING_CALLBACK,
                    DispatchState.ACKNOWLEDGED
                ) else null

            Experiment5ExecutionState.DISPATCHED to Experiment5ExecutionState.UNKNOWN ->
                when (dispatch) {
                    Experiment5DispatchState.DISPATCHED -> if (exitCode == null) ExpectedEvent(
                        EventType.EXECUTION_PHASE_CHANGED,
                        EventPhase.UNKNOWN,
                        EventOutcome.UNKNOWN,
                        ExecutionPhase.WAITING_CALLBACK,
                        DispatchState.DISPATCHED
                    ) else null
                    Experiment5DispatchState.ACKNOWLEDGED -> if (exitCode == null) ExpectedEvent(
                        EventType.EXECUTION_PHASE_CHANGED,
                        EventPhase.CALLBACK_RECEIVED,
                        EventOutcome.UNKNOWN,
                        ExecutionPhase.WAITING_CALLBACK,
                        DispatchState.ACKNOWLEDGED
                    ) else null
                    Experiment5DispatchState.TIMED_OUT -> if (exitCode == null) ExpectedEvent(
                        EventType.EXECUTION_PHASE_CHANGED,
                        EventPhase.UNKNOWN,
                        EventOutcome.UNKNOWN,
                        ExecutionPhase.WAITING_CALLBACK,
                        DispatchState.TIMED_OUT
                    ) else null
                    else -> null
                }

            else -> null
        }
    }
}
