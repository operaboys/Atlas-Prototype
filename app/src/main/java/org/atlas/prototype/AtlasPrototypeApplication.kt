package org.atlas.prototype

import android.app.Application
import androidx.room.Room
import java.util.concurrent.Executors
import org.atlas.prototype.infrastructure.persistence.AtlasExecutionDatabase
import org.atlas.prototype.infrastructure.persistence.ExecutionStartupRecovery
import org.atlas.prototype.infrastructure.persistence.RoomDirectoryExecutionRepository
import org.atlas.prototype.infrastructure.G2RuntimeGraph

class AtlasPrototypeApplication : Application() {
    private val databaseExecutor = Executors.newSingleThreadExecutor()

    val g2Runtime: G2RuntimeGraph by lazy { G2RuntimeGraph(applicationContext) }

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
        AtlasLogger.log("lifecycle", "Application created; starting durable execution recovery")
        g2Runtime.start()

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
                AtlasLogger.log(
                    "execution_recovery",
                    "Startup recovery failed; error=${error.javaClass.simpleName}: ${error.message}"
                )
            }
        }
    }

    override fun onTerminate() {
        g2Runtime.close()
        databaseExecutor.shutdown()
        executionDatabase.close()
        super.onTerminate()
    }
}
