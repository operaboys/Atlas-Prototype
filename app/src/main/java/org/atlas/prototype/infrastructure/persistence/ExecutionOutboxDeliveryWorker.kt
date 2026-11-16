package org.atlas.prototype.infrastructure.persistence

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.atlas.prototype.observability.journal.JournalAppendResult
import java.util.concurrent.TimeUnit

/** Application boundary for delivering already-persisted diagnostics; never dispatches Termux. */
internal interface ExecutionOutboxDeliveryDependencies {
    val experiment5Database: Experiment5ExecutionDatabase
    suspend fun appendOutboxEvent(encodedEvent: String, outboxSequence: Long): JournalAppendResult
    suspend fun cleanupOrphanOutboxReceipts(existingOutboxEventIds: Set<String>): Int?
}

internal sealed interface OutboxDeliveryDecision {
    data object Acknowledge : OutboxDeliveryDecision
    data class Block(val failureCode: String) : OutboxDeliveryDecision
    data object Retry : OutboxDeliveryDecision
}

internal fun decideOutboxDelivery(result: JournalAppendResult): OutboxDeliveryDecision =
    when (result) {
        is JournalAppendResult.Appended,
        is JournalAppendResult.Duplicate -> OutboxDeliveryDecision.Acknowledge
        JournalAppendResult.Conflict -> OutboxDeliveryDecision.Block("JOURNAL_IDENTITY_CONFLICT")
        is JournalAppendResult.Rejected -> OutboxDeliveryDecision.Block("JOURNAL_REJECTED_${result.reason.name}")
        JournalAppendResult.Failed -> OutboxDeliveryDecision.Retry
    }

/**
 * Persistent, ordered delivery of immutable diagnostic Outbox rows to the separate Journal.
 *
 * This Worker is deliberately incapable of constructing or invoking a Termux Intent. It only
 * delivers events that have already been committed to Experiment5ExecutionDatabase.
 */
class ExecutionOutboxDeliveryWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val dependencies = applicationContext as? ExecutionOutboxDeliveryDependencies
            ?: return Result.retry()
        val database = try {
            dependencies.experiment5Database
        } catch (_: Exception) {
            return Result.retry()
        }

        try {
            val outbox = database.executionOutboxDao()
            while (true) {
                val batch = withContext(Dispatchers.IO) {
                    outbox.getNextDeliverable(System.currentTimeMillis(), BATCH_SIZE)
                }
                if (batch.isEmpty()) break

                for (row in batch) {
                    val delivery = try {
                        dependencies.appendOutboxEvent(row.encodedEvent, row.sequence)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        JournalAppendResult.Failed
                    }

                    when (val decision = decideOutboxDelivery(delivery)) {
                        OutboxDeliveryDecision.Acknowledge -> {
                            val deleted = withContext(Dispatchers.IO) {
                                outbox.acknowledge(row.eventId)
                            }
                            if (deleted == 0) {
                                val stillPending = withContext(Dispatchers.IO) {
                                    outbox.get(row.eventId) != null
                                }
                                if (stillPending) return Result.retry()
                            }
                        }

                        is OutboxDeliveryDecision.Block ->
                            withContext(Dispatchers.IO) {
                                outbox.markBlocked(
                                    row.eventId,
                                    decision.failureCode,
                                    System.currentTimeMillis()
                                )
                            }

                        OutboxDeliveryDecision.Retry -> {
                            val delayMs = retryDelayMs(runAttemptCount)
                            val updated = withContext(Dispatchers.IO) {
                                outbox.scheduleRetry(
                                    row.eventId,
                                    System.currentTimeMillis() + delayMs,
                                    "JOURNAL_TEMPORARY_FAILURE"
                                )
                            }
                            if (updated == 0) {
                                val stillPending = withContext(Dispatchers.IO) {
                                    outbox.get(row.eventId) != null
                                }
                                if (stillPending) return Result.retry()
                            }
                            return Result.retry()
                        }
                    }
                }
            }
            // Run cleanup even when the queue is empty. If the process died after an
            // Outbox acknowledgement but before cleanup, the next Worker invocation can
            // still remove the now-orphaned receipt.
            val remainingIds = withContext(Dispatchers.IO) {
                outbox.getAllEventIds().toSet()
            }
            if (dependencies.cleanupOrphanOutboxReceipts(remainingIds) == null) {
                return Result.retry()
            }
            return Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return Result.retry()
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "atlas-experiment5-outbox-delivery"
        private const val BATCH_SIZE = 32
        private const val BASE_RETRY_DELAY_MS = 30_000L
        private const val MAX_RETRY_DELAY_MS = 15L * 60L * 1000L

        /** Bounded exponential retry; exposed internally for deterministic unit coverage. */
        internal fun retryDelayMs(attempt: Int): Long {
            val exponent = attempt.coerceIn(0, 5)
            val multiplier = 1L shl exponent
            return (BASE_RETRY_DELAY_MS * multiplier).coerceAtMost(MAX_RETRY_DELAY_MS)
        }

        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<ExecutionOutboxDeliveryWorker>()
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    BASE_RETRY_DELAY_MS,
                    TimeUnit.MILLISECONDS
                )
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                UNIQUE_WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request
            )
        }
    }
}
