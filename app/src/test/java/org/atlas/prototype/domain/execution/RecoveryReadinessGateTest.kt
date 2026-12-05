package org.atlas.prototype.domain.execution

import org.junit.Assert.*
import org.junit.Test

class RecoveryReadinessGateTest {
    @Test
    fun admissionIsBlockedUntilRecoveryIsReady() {
        val gate = RecoveryReadinessGate()

        assertFalse(gate.canAdmit())
        assertTrue(gate.current() === RecoveryReadinessState.Recovering)
        assertTrue(gate.markReady())
        assertTrue(gate.canAdmit())
        assertTrue(gate.current() === RecoveryReadinessState.Ready)
    }

    @Test
    fun recoveryFailureKeepsAdmissionClosedAndCannotBeOverridden() {
        val gate = RecoveryReadinessGate()

        assertTrue(gate.markFailed(RecoveryFailureReason.DATABASE_READ_FAILED))
        assertFalse(gate.canAdmit())
        assertEquals(
            RecoveryReadinessState.Failed(RecoveryFailureReason.DATABASE_READ_FAILED),
            gate.current()
        )
        assertFalse(gate.markReady())
        assertFalse(gate.markFailed(RecoveryFailureReason.RECONCILIATION_FAILED))
        assertFalse(gate.canAdmit())
    }

    @Test
    fun readinessCanOnlyBeCompletedOnce() {
        val gate = RecoveryReadinessGate()

        assertTrue(gate.markReady())
        assertFalse(gate.markReady())
        assertFalse(gate.markFailed(RecoveryFailureReason.RECONCILIATION_FAILED))
    }
}
