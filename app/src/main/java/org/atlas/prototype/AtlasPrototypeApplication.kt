package org.atlas.prototype

import android.app.Application
import androidx.room.Room
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.atlas.prototype.infrastructure.persistence.AtlasExecutionDatabase
import org.atlas.prototype.infrastructure.persistence.ExecutionStartupRecovery
import org.atlas.prototype.infrastructure.persistence.Experiment5ExecutionDatabase
import org.atlas.prototype.infrastructure.persistence.Experiment5ExecutionPersistence
import org.atlas.prototype.infrastructure.persistence.RoomExperiment5ExecutionRepository
import org.atlas.prototype.infrastructure.persistence.RoomDirectoryExecutionRepository
import org.atlas.prototype.observability.producer.Experiment5DurableDispatchGate
import org.atlas.prototype.observability.producer.Experiment5ExecutionTransitionReducer
import org.atlas.prototype.observability.runtime.PrototypeObservabilityRuntime

class AtlasPrototypeApplication : Application(), org.atlas.prototype.infrastructure.persistence.ExecutionOutboxDeliveryDependencies {
    val executionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val persistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val databaseExecutor = Executors.newSingleThreadExecutor()

    val executionDatabase: AtlasExecutionDatabase by lazy {
        Room.databaseBuilder(
            applicationContext,
            AtlasExecutionDatabase::class.java,
            "atlas-executions.db"
        ).build()
    }

    val executionRepository: RoomDirectoryExecutionRepository by lazy {
        RoomDirectoryExecutionRepository(executionDatabase)
    }

    /** Dedicated Experiment 5 database; never aliases the G2 atlas-executions.db file. */
    override val experiment5Database: Experiment5ExecutionDatabase by lazy {
        Room.databaseBuilder(
            applicationContext,
            Experiment5ExecutionDatabase::class.java,
            Experiment5ExecutionDatabase.DATABASE_NAME
        ).build()
    }

    val experiment5Persistence: Experiment5ExecutionPersistence by lazy {
        RoomExperiment5ExecutionRepository(experiment5Database)
    }

    internal val experiment5DurableDispatchGate: Experiment5DurableDispatchGate by lazy {
        Experiment5DurableDispatchGate(
            experiment5Persistence,
            Experiment5ExecutionTransitionReducer(),
            onOutboxChanged = {
                org.atlas.prototype.infrastructure.persistence.ExecutionOutboxDeliveryWorker.enqueue(applicationContext)
            }
        )
    }

    val observabilityRuntime: PrototypeObservabilityRuntime? by lazy {
        runCatching { PrototypeObservabilityRuntime(applicationContext) }.getOrNull()
    }

    override suspend fun appendOutboxEvent(
        encodedEvent: String,
        outboxSequence: Long
    ): org.atlas.prototype.observability.journal.JournalAppendResult =
        observabilityRuntime?.appendOutboxEvent(encodedEvent, outboxSequence)
            ?: org.atlas.prototype.observability.journal.JournalAppendResult.Failed

    override suspend fun cleanupOrphanOutboxReceipts(
        existingOutboxEventIds: Set<String>
    ): Int? = observabilityRuntime?.cleanupOrphanOutboxReceipts(existingOutboxEventIds)

    override fun onCreate() {
        super.onCreate()
        // Install the prototype logger before any component can emit telemetry.
        observabilityRuntime?.let { runtime ->
            runCatching {
                runtime.start()
                runtime.producer.processStarted()
            }
        }

        Experiment5TimeoutMonitor.setTimeoutRecorder { executionId, timeoutMs ->
            persistenceScope.launch {
                val completed = try {
                    TermuxResultFiles.inspectCompleted(this@AtlasPrototypeApplication, executionId.toString())
                } catch (error: Exception) {
                    observabilityRuntime?.producer?.diagnosticError(
                        executionId,
                        org.atlas.prototype.observability.model.ComponentCode.RECOVERY,
                        error,
                        org.atlas.prototype.observability.taxonomy.DiagnosticCode.STORAGE_READ_FAILED,
                        retryable = true
                    )
                    null
                }
                if (completed != null &&
                    completed.inspection.authoritativeOutcome != TermuxResultOutcome.UNKNOWN
                ) {
                    experiment5DurableDispatchGate.resultFileRecovered(executionId, completed.inspection)
                } else {
                    val timeoutObservation = experiment5DurableDispatchGate.timedOut(executionId, timeoutMs)
                    if (timeoutObservation is org.atlas.prototype.observability.producer.Experiment5DurableObservationResult.NoChange &&
                        timeoutObservation.execution.dispatchState ==
                        org.atlas.prototype.infrastructure.persistence.Experiment5DispatchState.ACKNOWLEDGED.name
                    ) {
                        (observabilityRuntime?.producer
                            ?: org.atlas.prototype.observability.producer.Experiment5Telemetry.producer)
                            .acknowledgedCallbackTimedOut(executionId, timeoutMs)
                    }
                }
            }
        }


        databaseExecutor.execute {
            try {
                ExecutionStartupRecovery(executionRepository).recover()
            } catch (error: Exception) {
                // Persist only sanitized exception metadata; never its message or raw stack.
                observabilityRuntime?.producer?.applicationDiagnosticError(
                    org.atlas.prototype.observability.model.ComponentCode.RECOVERY,
                    error,
                    org.atlas.prototype.observability.taxonomy.DiagnosticCode.STORAGE_READ_FAILED,
                    retryable = true
                )
            }

            try {
                kotlinx.coroutines.runBlocking {
                    val recovered = experiment5DurableDispatchGate.recoverUnfinished { executionId ->
                        try {
                            TermuxResultFiles.inspectCompleted(this@AtlasPrototypeApplication, executionId)?.inspection
                        } catch (error: Exception) {
                            val parsedId = runCatching { java.util.UUID.fromString(executionId) }.getOrNull()
                            if (parsedId != null) {
                                observabilityRuntime?.producer?.diagnosticError(
                                    parsedId,
                                    org.atlas.prototype.observability.model.ComponentCode.RECOVERY,
                                    error,
                                    org.atlas.prototype.observability.taxonomy.DiagnosticCode.STORAGE_READ_FAILED,
                                    retryable = true
                                )
                            }
                            null
                        }
                    }
                    if (recovered == null) {
                        throw IllegalStateException("Experiment 5 startup recovery could not complete")
                    }
                }
            } catch (error: Exception) {
                observabilityRuntime?.producer?.applicationDiagnosticError(
                    org.atlas.prototype.observability.model.ComponentCode.RECOVERY,
                    error,
                    org.atlas.prototype.observability.taxonomy.DiagnosticCode.RECOVERY_UNKNOWN,
                    retryable = true
                )
            } finally {
                // Reconcile and deliver only already-committed diagnostic events.
                org.atlas.prototype.infrastructure.persistence.ExecutionOutboxDeliveryWorker.enqueue(this)
            }
        }
    }

    override fun onTerminate() {
        Experiment5TimeoutMonitor.setTimeoutRecorder(null)
        executionScope.cancel()
        persistenceScope.cancel()
        databaseExecutor.shutdown()
        observabilityRuntime?.close()
        executionDatabase.close()
        experiment5Database.close()
        super.onTerminate()
    }
}
