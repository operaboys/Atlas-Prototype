package org.atlas.prototype

import android.app.Application
import androidx.room.Room
import java.util.concurrent.Executors
import org.atlas.prototype.infrastructure.persistence.AtlasExecutionDatabase
import org.atlas.prototype.infrastructure.persistence.ExecutionStartupRecovery
import org.atlas.prototype.infrastructure.persistence.RoomDirectoryExecutionRepository
import org.atlas.prototype.observability.producer.Experiment5Telemetry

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

    override fun onCreate() {
        super.onCreate()
        AtlasLogger.initialize(applicationContext)
        Experiment5Telemetry.producer.processStarted()

        databaseExecutor.execute {
            try {
                val report = ExecutionStartupRecovery(executionRepository).recover()
                AtlasLogger.log(
                    "execution_recovery",
                    "Startup recovery complete; inspected=${report.inspected}; " +
                        "markedUnknown=${report.markedUnknown}; alreadyUnknown=${report.alreadyUnknown}; " +
                        "persistenceFailures=${report.persistenceFailures}"
                )
            } catch (error: Exception) {
                // Exception messages are not persisted in diagnostic logs.
            }
        }
    }

    override fun onTerminate() {
        databaseExecutor.shutdown()
        executionDatabase.close()
        super.onTerminate()
    }
}
