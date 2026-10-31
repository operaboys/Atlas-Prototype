package org.atlas.prototype

import android.app.Application
import android.os.Handler
import android.os.Looper
import androidx.room.Room
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap
import org.atlas.prototype.infrastructure.persistence.AtlasExecutionDatabase
import org.atlas.prototype.infrastructure.persistence.ExecutionStartupRecovery
import org.atlas.prototype.infrastructure.persistence.RoomDirectoryExecutionRepository
import org.atlas.prototype.domain.files.AsyncCreateDirectoryCoordinator
import org.atlas.prototype.domain.files.CreateDirectoryValidator
import org.atlas.prototype.infrastructure.termux.TermuxCreateDirectoryAdapter
import org.atlas.prototype.presentation.createdirectory.AsyncCreateDirectoryPresenter

class AtlasPrototypeApplication : Application() {
    private val databaseExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val termuxStageTimeouts = ConcurrentHashMap<String, Runnable>()

    fun executeDatabaseTask(task: () -> Unit) {
        databaseExecutor.execute(task)
    }

    fun armTermuxStageTimeout(executionId: org.atlas.prototype.domain.files.ExecutionId) {
        clearTermuxStageTimeout(executionId)
        val timeout = Runnable {
            termuxStageTimeouts.remove(executionId.value)
            executeDatabaseTask {
                org.atlas.prototype.infrastructure.termux.TermuxCreateDirectoryAdapter.markUnknown(
                    executionRepository,
                    executionId,
                    "No correlated Termux result arrived within 30 seconds."
                )
            }
        }
        termuxStageTimeouts[executionId.value] = timeout
        mainHandler.postDelayed(timeout, 30_000L)
    }

    fun clearTermuxStageTimeout(executionId: org.atlas.prototype.domain.files.ExecutionId) {
        termuxStageTimeouts.remove(executionId.value)?.let(mainHandler::removeCallbacks)
    }

    val executionDatabase: AtlasExecutionDatabase by lazy {
        Room.databaseBuilder(
            applicationContext,
            AtlasExecutionDatabase::class.java,
            "atlas-executions.db"
        ).addMigrations(AtlasExecutionDatabase.MIGRATION_1_2).build()
    }

    val executionRepository: RoomDirectoryExecutionRepository by lazy {
        RoomDirectoryExecutionRepository(executionDatabase)
    }

    /** G2 asynchronous presentation boundary; callers must submit on executeDatabaseTask. */
    val asyncCreateDirectoryPresenter: AsyncCreateDirectoryPresenter by lazy {
        AsyncCreateDirectoryPresenter(
            AsyncCreateDirectoryCoordinator(
                CreateDirectoryValidator(),
                TermuxCreateDirectoryAdapter(applicationContext),
                executionRepository
            ),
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
