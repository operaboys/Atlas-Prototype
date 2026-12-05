package org.atlas.prototype.domain.execution

import java.util.concurrent.atomic.AtomicReference

enum class RecoveryFailureReason {
    DATABASE_READ_FAILED,
    RECONCILIATION_FAILED
}

sealed class RecoveryReadinessState {
    object Recovering : RecoveryReadinessState()
    object Ready : RecoveryReadinessState()
    data class Failed(val reason: RecoveryFailureReason) : RecoveryReadinessState()
}

/**
 * Fail-closed admission barrier for process-start recovery.
 *
 * The gate is deliberately monotonic: only Recovering may transition to Ready or Failed.
 * A failed recovery cannot be silently reopened by a later callback.
 */
class RecoveryReadinessGate {
    private val recovering = RecoveryReadinessState.Recovering
    private val state = AtomicReference<RecoveryReadinessState>(recovering)

    fun current(): RecoveryReadinessState = state.get()

    fun canAdmit(): Boolean = state.get() === RecoveryReadinessState.Ready

    fun markReady(): Boolean =
        state.compareAndSet(recovering, RecoveryReadinessState.Ready)

    fun markFailed(reason: RecoveryFailureReason): Boolean =
        state.compareAndSet(recovering, RecoveryReadinessState.Failed(reason))
}
