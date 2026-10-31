package org.atlas.prototype.infrastructure.persistence

import org.atlas.prototype.domain.files.DirectoryExecutionEvent
import org.atlas.prototype.domain.files.DirectoryExecutionRepository
import org.atlas.prototype.domain.files.DirectoryExecutionReducer
import org.atlas.prototype.domain.files.DirectoryExecutionStatus

/**
 * Converts executions left in a non-terminal state by process death into UNKNOWN.
 *
 * This is deliberately reconciliation-only: startup must never redispatch a PREPARED,
 * DISPATCHED, or UNKNOWN operation. An adapter-specific verifier may later reconcile
 * UNKNOWN using authoritative evidence correlated to the original execution ID.
 */
class ExecutionStartupRecovery(
    private val repository: DirectoryExecutionRepository
) {
    data class Report(
        val inspected: Int,
        val markedUnknown: Int,
        val alreadyUnknown: Int,
        val persistenceFailures: Int
    )

    fun recover(): Report {
        val unfinished = repository.getUnfinished()
        var markedUnknown = 0
        var alreadyUnknown = 0
        var persistenceFailures = 0

        unfinished.forEach { execution ->
            when (execution.status) {
                DirectoryExecutionStatus.UNKNOWN -> alreadyUnknown++
                DirectoryExecutionStatus.PREPARED,
                DirectoryExecutionStatus.DISPATCHED -> {
                    val next = DirectoryExecutionReducer.apply(
                        execution,
                        DirectoryExecutionEvent.OutcomeUncertain(
                            execution.executionId,
                            "Atlas restarted while this execution was non-terminal; automatic redispatch is forbidden."
                        )
                    )
                    if (next == execution || !repository.update(next)) {
                        persistenceFailures++
                    } else {
                        markedUnknown++
                    }
                }
                DirectoryExecutionStatus.SUCCEEDED,
                DirectoryExecutionStatus.FAILED -> Unit
            }
        }

        return Report(
            inspected = unfinished.size,
            markedUnknown = markedUnknown,
            alreadyUnknown = alreadyUnknown,
            persistenceFailures = persistenceFailures
        )
    }
}
