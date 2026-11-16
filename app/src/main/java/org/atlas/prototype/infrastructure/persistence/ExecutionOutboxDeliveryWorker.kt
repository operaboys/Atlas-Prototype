package org.atlas.prototype.infrastructure.persistence

import android.content.Context
import androidx.room.Room
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.atlas.prototype.AtlasPrototypeApplication
import org.atlas.prototype.observability.journal.JournalAppendResult
import java.util.concurrent.TimeUnit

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
        val app = applicationContext as? AtlasPrototypeApplication ?: return Result.failure()
        val runtime = app.observabilityRuntime ?: return Result.retry()
        val database = try {
            Room.databaseBuilder(
                applicationContext,
                Experiment5ExecutionDatabase::class.java,
                Experiment5ExecutionDatabase.DATABASE_NAME
            ).build()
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
                        runtime.appendOutboxEvent(row.encodedEvent, row.sequence)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        JournalAppendResult.Failed
                    }

                    when (delivery) {
                        is JournalAppendResult.Appended,
                        is JournalAppendResult.Duplicate -> {
                            val deleted = withContext(Dispatchers.IO) {
                                outbox.acknowledge(row.eventId)
                            }
                            if (deleted == 0) {
                                val stillPending = withContext(Dispatchers.IO) {
                                    outbox.get(row.eventId) != null
                                }
                                if (stillPending) return Result.retry()
                            }
                            // Cleanup is deliberately after acknowledgement and uses a fresh,
                            // complete Outbox-ID snapshot. A cleanup failure is harmless: stale
                            // receipts are safe and can be reconciled by a later Worker run.
                            val remainingIds = withContext(Dispatchers.IO) {
                                outbox.getAllEventIds().toSet()
                            }
                            runtime.cleanupOrphanOutboxReceipts(remainingIds)
                        }

                        JournalAppendResult.Conflict ->
                            withContext(Dispatchers.IO) {
                                outbox.markBlocked(
                                    row.eventId,
                                    "JOURNAL_IDENTITY_CONFLICT",
                                    System.currentTimeMillis()
                                )
                            }

                        is JournalAppendResult.Rejected ->
                            withContext(Dispatchers.IO) {
                                outbox.markBlocked(
                                    row.eventId,
                                    "JOURNAL_REJECTED_${delivery.reason.name}",
                                    System.currentTimeMillis()
                                )
                            }

                        JournalAppendResult.Failed -> {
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
            return Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return Result.retry()
        } finally {
            database.close()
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
