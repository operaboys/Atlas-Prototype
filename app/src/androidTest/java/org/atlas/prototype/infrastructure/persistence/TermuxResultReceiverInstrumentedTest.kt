package org.atlas.prototype.infrastructure.persistence

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.atlas.prototype.AtlasPrototypeApplication
import org.atlas.prototype.TermuxResultReceiver
import org.atlas.prototype.domain.files.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class TermuxResultReceiverInstrumentedTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app: AtlasPrototypeApplication
        get() = context.applicationContext as AtlasPrototypeApplication

    private fun onDatabaseExecutor(block: () -> Unit) {
        val latch = CountDownLatch(1)
        var failure: Throwable? = null
        app.executeDatabaseTask {
            try {
                block()
            } catch (error: Throwable) {
                failure = error
            } finally {
                latch.countDown()
            }
        }
        check(latch.await(10, TimeUnit.SECONDS)) { "Database executor did not complete in time." }
        failure?.let { throw AssertionError("Database executor task failed.", it) }
    }

    @Test
    fun g2CallbackRecordsJournalAndProcessesResultOffMainThread() {
        val id = ExecutionId("receiver-${UUID.randomUUID()}")
        onDatabaseExecutor {
            assertEquals("Repository setup must run off the main thread", false, android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
            assertEquals(
                "Execution fixture must be inserted exactly once",
                true,
                app.executionRepository.insertIfAbsent(
                    DirectoryExecution(
                        executionId = id,
                        status = DirectoryExecutionStatus.PREPARED,
                        request = DirectoryExecutionRequestSnapshot(
                            "termux:g2-createdirectory-fixture:v1",
                            LocationKind.TERMUX_PATH,
                            ContextProvenance.EXPLICIT_SELECTION,
                            "callback-test",
                            ConflictPolicy.CREATE_ONLY
                        )
                    )
                )
            )
        }

        val intent = Intent(context, TermuxResultReceiver::class.java)
            .setAction(org.atlas.prototype.infrastructure.termux.TermuxCreateDirectoryAdapter.ACTION_G2_RESULT)
            .putExtra(org.atlas.prototype.infrastructure.termux.TermuxCreateDirectoryAdapter.EXTRA_G2_EXECUTION_ID, id.value)
            .putExtra(org.atlas.prototype.infrastructure.termux.TermuxCreateDirectoryAdapter.EXTRA_G2_PHASE, "VERIFY")
            .putExtra(org.atlas.prototype.infrastructure.termux.TermuxCreateDirectoryAdapter.EXTRA_G2_RESULT_DIRECTORY_ID, UUID.randomUUID().toString())
            .putExtra("exitCode", 1)
            .putExtra("stdout", "")

        // Deliver through Android's broadcast machinery so goAsync() has a real PendingResult.
        context.sendBroadcast(intent)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        onDatabaseExecutor { /* FIFO barrier after the receiver's queued work. */ }

        val journal = app.executionRepository.getJournal(id)
        assertNotNull(app.executionRepository.get(id))
        assertEquals("VERIFY callback must be journaled as CALLBACK_RECEIVED; journal=$journal", true, journal.any {
            it.phase == ExecutionJournalPhase.VERIFY &&
                it.outcome == ExecutionJournalOutcome.CALLBACK_RECEIVED
        })
        assertEquals("VERIFY callback must be journaled as RESULT_ACCEPTED; journal=$journal", true, journal.any {
            it.phase == ExecutionJournalPhase.VERIFY &&
                it.outcome == ExecutionJournalOutcome.RESULT_ACCEPTED
        })
        assertEquals("Non-zero VERIFY result must leave execution FAILED", DirectoryExecutionStatus.FAILED, app.executionRepository.get(id)?.status)
    }
}
