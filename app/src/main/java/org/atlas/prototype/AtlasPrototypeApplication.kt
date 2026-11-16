package org.atlas.prototype

import android.app.Application
import androidx.room.Room
import java.util.concurrent.Executors
import org.atlas.prototype.infrastructure.persistence.AtlasExecutionDatabase
import org.atlas.prototype.infrastructure.persistence.ExecutionStartupRecovery
import org.atlas.prototype.infrastructure.persistence.RoomDirectoryExecutionRepository
import org.atlas.prototype.observability.runtime.PrototypeObservabilityRuntime

class AtlasPrototypeApplication : Application() {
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

    val observabilityRuntime: PrototypeObservabilityRuntime? by lazy {
        runCatching { PrototypeObservabilityRuntime(applicationContext) }.getOrNull()
    }

    override fun onCreate() {
        super.onCreate()
        // Install the prototype logger before any component can emit telemetry.
        observabilityRuntime?.let { runtime ->
            runCatching {
                runtime.start()
                runtime.producer.processStarted()
            }
        }

        // Recover durable diagnostic delivery after process recreation; this Worker never dispatches Termux commands.
        org.atlas.prototype.infrastructure.persistence.ExecutionOutboxDeliveryWorker.enqueue(this)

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
        }
    }

    override fun onTerminate() {
        databaseExecutor.shutdown()
        observabilityRuntime?.close()
        executionDatabase.close()
        super.onTerminate()
    }
}
