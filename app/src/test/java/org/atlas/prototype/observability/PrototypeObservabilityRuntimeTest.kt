package org.atlas.prototype.observability

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.atlas.prototype.observability.journal.JournalReadResult
import org.atlas.prototype.observability.journal.JournalRecord
import org.atlas.prototype.observability.runtime.PrototypeObservabilityRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PrototypeObservabilityRuntimeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun producerEventsReachFileAndIsolatedRoomJournal() = runBlocking {
        val runtime = PrototypeObservabilityRuntime(context)
        val executionId = UUID.randomUUID()
        runtime.start()
        try {
            runtime.producer.requestStarted(executionId)

            val journalRecords = withTimeout<List<JournalRecord>>(5_000L) {
                while (true) {
                    val result = runtime.readExecution(executionId)
                    if (result is JournalReadResult.Success && result.records.isNotEmpty()) {
                        return@withTimeout result.records
                    }
                    delay(20L)
                }
            }
            assertEquals(1, journalRecords.size)
            assertEquals(executionId, journalRecords.single().snapshot.event.executionId)

            val fileExport = withTimeout<String>(5_000L) {
                while (true) {
                    val current = runtime.readAll()
                    if (current.contains(executionId.toString())) return@withTimeout current
                    delay(20L)
                }
            }
            assertTrue(fileExport.contains(executionId.toString()))
            assertTrue(fileExport.contains("-- Diagnostic sink health --"))
            assertTrue(fileExport.contains("state=HEALTHY"))
        } finally {
            runtime.close()
            context.deleteDatabase(PrototypeObservabilityRuntime.JOURNAL_DATABASE_NAME)
            context.noBackupFilesDir.resolve(PrototypeObservabilityRuntime.DIAGNOSTIC_DIRECTORY).deleteRecursively()
        }
    }
    @Test
    fun foregroundProcessTerminationIsReportedAsUnobservedNotAsForceStopFact() = runBlocking {
        val prefs = context.getSharedPreferences("atlas-observability-lifecycle", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("last_foreground", true).commit()
        val runtime = PrototypeObservabilityRuntime(context)
        runtime.start()
        try {
            val export = withTimeout<String>(5_000L) {
                while (true) {
                    val current = runtime.readAll()
                    if (current.contains("PROCESS_RECREATED")) return@withTimeout current
                    delay(20L)
                }
            }
            assertTrue(export.contains("PROCESS_RECREATED"))
            assertEquals(false, prefs.getBoolean("last_foreground", true))
        } finally {
            runtime.close()
            prefs.edit().clear().commit()
            context.deleteDatabase(PrototypeObservabilityRuntime.JOURNAL_DATABASE_NAME)
            context.noBackupFilesDir.resolve(PrototypeObservabilityRuntime.DIAGNOSTIC_DIRECTORY).deleteRecursively()
        }
    }

}
