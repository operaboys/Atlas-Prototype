package org.atlas.prototype

import android.app.Application
import androidx.room.Room
import java.util.concurrent.Executors
import org.atlas.prototype.infrastructure.persistence.AtlasExecutionDatabase
import org.atlas.prototype.infrastructure.persistence.ExecutionStartupRecovery
import org.atlas.prototype.infrastructure.persistence.RoomDirectoryExecutionRepository
import org.atlas.prototype.domain.files.AsyncCreateDirectoryCoordinator
import org.atlas.prototype.domain.files.CreateDirectoryValidator
import org.atlas.prototype.infrastructure.termux.TermuxCreateDirectoryAdapter

class AtlasPrototypeApplication : Application() {
    private val databaseExecutor = Executors.newSingleThreadExecutor()

    fun executeDatabaseTask(task: () -> Unit) {
        databaseExecutor.execute(task)
    }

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

    /** G2 real adapter path; callers must submit on executeDatabaseTask, never the UI thread. */
    val termuxCreateDirectoryCoordinator: AsyncCreateDirectoryCoordinator by lazy {
        AsyncCreateDirectoryCoordinator(
            CreateDirectoryValidator(),
            TermuxCreateDirectoryAdapter(applicationContext),
            executionRepository
        )
    }

    override fun onCreate() {
        super.onCreate()
        AtlasLogger.initialize(applicationContext)
        AtlasLogger.log("lifecycle", "Application created; starting durable execution recovery")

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
        databaseExecutor.shutdown()
        executionDatabase.close()
        super.onTerminate()
    }
}
