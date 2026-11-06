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

    private fun awaitCallbackReceived(id: ExecutionId, timeoutMs: Long = 10_000L) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var diagnostic = "No database state captured."

        while (true) {
            var received = false
            onDatabaseExecutor {
                val executionPresent = app.executionRepository.get(id) != null
                val rawEvents = app.executionDatabase.directoryExecutionDao().getEvents(id.value)
                received = rawEvents.any {
                    it.phase == ExecutionJournalPhase.VERIFY.name &&
                        it.outcome == ExecutionJournalOutcome.CALLBACK_RECEIVED.name
                }
                diagnostic = "executionPresent=$executionPresent; rawJournal=" +
                    rawEvents.joinToString(prefix = "[", postfix = "]") {
                        "seq=${it.sequence},type=${it.eventType},source=${it.source}," +
                            "phase=${it.phase},outcome=${it.outcome}"
                    }
            }

            if (received) return
            val remainingNanos = deadline - System.nanoTime()
            if (remainingNanos <= 0L) {
                throw AssertionError(
                    "Timed out after ${timeoutMs}ms waiting for VERIFY/CALLBACK_RECEIVED. $diagnostic"
                )
            }
            val sleepMillis = minOf(
                50L,
                TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L)
            )
            Thread.sleep(sleepMillis)
        }
    }

    @Test
    fun g2CallbackRecordsJournalAndProcessesResultOffMainThread() {
        val id = ExecutionId("receiver-${UUID.randomUUID()}")
        onDatabaseExecutor {
            assertEquals("Database executor must not run on the main thread.", false, android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
            assertEquals(
                "Execution row must be inserted before callback delivery.",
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

        // A main-looper idle barrier does not prove that the asynchronous receiver
        // has enqueued and completed its database work. Poll through the same
        // serialized executor with a bounded deadline instead.
        awaitCallbackReceived(id)
        onDatabaseExecutor { /* FIFO barrier after callback processing. */ }

        val journal = app.executionRepository.getJournal(id)
        assertNotNull(app.executionRepository.get(id))
        assertEquals("VERIFY/CALLBACK_RECEIVED journal event must be persisted.", true, journal.any {
            it.phase == ExecutionJournalPhase.VERIFY &&
                it.outcome == ExecutionJournalOutcome.CALLBACK_RECEIVED
        })
        assertEquals("VERIFY/RESULT_ACCEPTED journal event must be persisted.", true, journal.any {
            it.phase == ExecutionJournalPhase.VERIFY &&
                it.outcome == ExecutionJournalOutcome.RESULT_ACCEPTED
        })
        assertEquals(DirectoryExecutionStatus.FAILED, app.executionRepository.get(id)?.status)
    }
}
