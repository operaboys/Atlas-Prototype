package org.atlas.prototype.observability

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.atlas.prototype.observability.journal.JournalReadResult
import org.atlas.prototype.observability.journal.JournalRecord
import org.atlas.prototype.observability.runtime.PrototypeObservabilityRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * Prevents the manifest's production Application from starting a second
 * observability runtime while this test owns the runtime under test.
 */
class ObservabilityTestApplication : Application()

@RunWith(RobolectricTestRunner::class)
@Config(application = ObservabilityTestApplication::class, sdk = [35])
class PrototypeObservabilityRuntimeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun producerEventsReachFileAndIsolatedRoomJournal() = runBlocking {
        val runtime = PrototypeObservabilityRuntime(context)
        val executionId = UUID.randomUUID()
        runtime.start()
        try {
            runtime.producer.requestStarted(executionId)

            var journalRecords: List<JournalRecord>? = null
            withTimeout(5_000L) {
                while (journalRecords == null) {
                    val result = runtime.readExecution(executionId)
                    if (result is JournalReadResult.Success && result.records.isNotEmpty()) {
                        journalRecords = result.records
                    } else {
                        delay(20L)
                    }
                }
            }
            val capturedJournalRecords = checkNotNull(journalRecords)
            assertEquals(1, capturedJournalRecords.size)
            assertEquals(executionId, capturedJournalRecords.single().snapshot.event.executionId)
            withTimeout(5_000L) {
                while ((runtime.dispatchHealthSnapshot()["journal.APPENDED"] ?: 0L) < 1L) {
                    delay(20L)
                }
            }
            assertEquals(1L, runtime.dispatchHealthSnapshot()["dispatch.attempted"])
            assertEquals(1L, runtime.dispatchHealthSnapshot()["file.ACCEPTED"])
            assertEquals(1L, runtime.dispatchHealthSnapshot()["journal.APPENDED"])

            var fileExport: String? = null
            withTimeout(5_000L) {
                while (fileExport == null) {
                    val current = runtime.readAll()
                    if (current.contains(executionId.toString())) {
                        fileExport = current
                    } else {
                        delay(20L)
                    }
                }
            }
            val capturedFileExport = checkNotNull(fileExport)
            assertTrue(capturedFileExport.contains(executionId.toString()))
            assertTrue(capturedFileExport.contains("-- Diagnostic sink health --"))
            assertTrue(capturedFileExport.contains("state=HEALTHY"))
        } finally {
            runtime.close()
            context.deleteDatabase(PrototypeObservabilityRuntime.JOURNAL_DATABASE_NAME)
            context.noBackupFilesDir.resolve(PrototypeObservabilityRuntime.DIAGNOSTIC_DIRECTORY).deleteRecursively()
        }
    }
    @Test
    fun immediateExportDrainsFileSinkAndIncludesCorrelatedJournalRecords() = runBlocking {
        context.deleteDatabase(PrototypeObservabilityRuntime.JOURNAL_DATABASE_NAME)
        context.noBackupFilesDir.resolve(PrototypeObservabilityRuntime.DIAGNOSTIC_DIRECTORY).deleteRecursively()
        val runtime = PrototypeObservabilityRuntime(context)
        val executionId = UUID.randomUUID()
        runtime.start()
        try {
            runtime.producer.requestStarted(executionId)
            val export = runtime.exportAll(timeoutMs = 5_000L)
            assertTrue(export.complete)
            assertTrue(export.text.contains("export.dispatch_drained=true"))
            assertTrue(export.text.contains("export.file_flush_completed=true"))
            assertTrue(export.text.contains("-- FILE SINK RECORDS"))
            assertTrue(export.text.contains("-- ROOM JOURNAL RECORDS"))
            assertTrue(export.text.contains(executionId.toString()))
            assertTrue(export.text.contains("export.journal_records=1"))
        } finally {
            runtime.close()
            context.deleteDatabase(PrototypeObservabilityRuntime.JOURNAL_DATABASE_NAME)
            context.noBackupFilesDir.resolve(PrototypeObservabilityRuntime.DIAGNOSTIC_DIRECTORY).deleteRecursively()
        }
    }

    @Test
    fun expectedApplicationScopeJournalRejectionsDoNotMakeExportIncompleteAndRecordsUseRealLineBreaks() = runBlocking {
        context.deleteDatabase(PrototypeObservabilityRuntime.JOURNAL_DATABASE_NAME)
        context.noBackupFilesDir.resolve(PrototypeObservabilityRuntime.DIAGNOSTIC_DIRECTORY).deleteRecursively()
        val prefs = context.getSharedPreferences("atlas-observability-lifecycle", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("last_foreground", false).commit()
        val runtime = PrototypeObservabilityRuntime(context)
        val firstExecutionId = UUID.randomUUID()
        val secondExecutionId = UUID.randomUUID()
        runtime.start()
        try {
            runtime.producer.processStarted()
            runtime.foregroundObserved()
            runtime.producer.requestStarted(firstExecutionId)
            runtime.producer.requestStarted(secondExecutionId)

            val export = runtime.exportAll(timeoutMs = 5_000L)

            val exportDiagnostics = "complete=" + export.complete + "\n" + export.text
            assertTrue("Expected export.complete=true; actual export:\n$exportDiagnostics", export.complete)
            assertTrue("Expected export.reasons=none; actual export:\n$exportDiagnostics", export.text.contains("export.reasons=none"))
            assertTrue("Expected 4 File Sink records; actual export:\n$exportDiagnostics", export.text.contains("export.file_records=4"))
            assertTrue("Expected 2 Journal records; actual export:\n$exportDiagnostics", export.text.contains("export.journal_records=2"))
            assertTrue("Expected two NON_JOURNAL_SCOPE outcomes; actual export:\n$exportDiagnostics", export.text.contains("journal.REJECTED.NON_JOURNAL_SCOPE=2"))
            val encodedRecordCount = export.text.lineSequence().count { it == "format=ATLAS_EVENT_V1" }
            assertEquals(
                "Expected 6 newline-delimited ATLAS_EVENT_V1 records (4 File Sink + 2 Journal); actual export:\n$exportDiagnostics",
                6,
                encodedRecordCount
            )
            assertFalse(
                "Found a literal escaped newline before an ATLAS_EVENT_V1 record; actual export:\n$exportDiagnostics",
                export.text.contains("\\nformat=ATLAS_EVENT_V1")
            )

            assertFalse("Expected NON_JOURNAL_SCOPE to be excluded from loss classification", PrototypeObservabilityRuntime.isLossOrRejectionCounter("journal.REJECTED.NON_JOURNAL_SCOPE"))
            assertTrue("Expected INVALID_EVENT rejection to remain a loss", PrototypeObservabilityRuntime.isLossOrRejectionCounter("journal.REJECTED.INVALID_EVENT"))
            assertTrue("Expected Journal FAILED to remain a loss", PrototypeObservabilityRuntime.isLossOrRejectionCounter("journal.FAILED"))
            assertTrue("Expected Journal CONFLICT to remain a loss", PrototypeObservabilityRuntime.isLossOrRejectionCounter("journal.CONFLICT"))
        } finally {
            runtime.close()
            prefs.edit().clear().commit()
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
            var export: String? = null
            withTimeout(5_000L) {
                while (export == null) {
                    val current = runtime.readAll()
                    if (current.contains("PROCESS_RECREATED")) {
                        export = current
                    } else {
                        delay(20L)
                    }
                }
            }
            assertTrue(checkNotNull(export).contains("PROCESS_RECREATED"))
            assertEquals(false, prefs.getBoolean("last_foreground", true))
        } finally {
            runtime.close()
            prefs.edit().clear().commit()
            context.deleteDatabase(PrototypeObservabilityRuntime.JOURNAL_DATABASE_NAME)
            context.noBackupFilesDir.resolve(PrototypeObservabilityRuntime.DIAGNOSTIC_DIRECTORY).deleteRecursively()
        }
    }

    @Test
    fun lifecycleEventsExportStableAndroidProcessIdentity() = runBlocking {
        context.noBackupFilesDir.resolve(PrototypeObservabilityRuntime.DIAGNOSTIC_DIRECTORY).deleteRecursively()
        val expectedProcessId = 4242
        val expectedProcessInstanceId = UUID.fromString("123e4567-e89b-12d3-a456-426614174000")
        val runtime = PrototypeObservabilityRuntime(
            context = context,
            processIdProvider = { expectedProcessId },
            processInstanceIdProvider = { expectedProcessInstanceId }
        )
        runtime.start()
        try {
            runtime.producer.processStarted()
            runtime.foregroundObserved()

            var export: String? = null
            withTimeout(5_000L) {
                while (export == null) {
                    val current = runtime.readAll()
                    if (current.contains("processId=$expectedProcessId") &&
                        current.contains("processInstanceId=$expectedProcessInstanceId")
                    ) {
                        export = current
                    } else {
                        delay(20L)
                    }
                }
            }
            val captured = checkNotNull(export)
            assertTrue(captured.contains("processId=$expectedProcessId"))
            assertTrue(captured.contains("processInstanceId=$expectedProcessInstanceId"))
            val instanceIds = Regex("processInstanceId=([0-9a-fA-F-]{36})")
                .findAll(captured)
                .map { it.groupValues[1] }
                .toSet()
            assertEquals(setOf(expectedProcessInstanceId.toString()), instanceIds)
        } finally {
            runtime.close()
            context.deleteDatabase(PrototypeObservabilityRuntime.JOURNAL_DATABASE_NAME)
            context.noBackupFilesDir.resolve(PrototypeObservabilityRuntime.DIAGNOSTIC_DIRECTORY).deleteRecursively()
        }
    }

    @Test
    fun unavailableProcessIdOmitsTheEntireIdentityPair() = runBlocking {
        context.noBackupFilesDir.resolve(PrototypeObservabilityRuntime.DIAGNOSTIC_DIRECTORY).deleteRecursively()
        val runtime = PrototypeObservabilityRuntime(
            context = context,
            processIdProvider = { 0 },
            processInstanceIdProvider = { throw AssertionError("UUID must not be requested without a valid PID") }
        )
        runtime.start()
        try {
            runtime.producer.processStarted()

            var export: String? = null
            withTimeout(5_000L) {
                while (export == null) {
                    val current = runtime.readAll()
                    if (current.contains("PROCESS_STARTED")) {
                        export = current
                    } else {
                        delay(20L)
                    }
                }
            }
            val captured = checkNotNull(export)
            // The codec represents absent optional lifecycle identity fields as empty values.
            assertTrue(captured.contains("processId=\nprocessInstanceId=\n"))
            assertTrue(!captured.contains("processId=null"))
            assertTrue(!captured.contains("processInstanceId=null"))
        } finally {
            runtime.close()
            context.deleteDatabase(PrototypeObservabilityRuntime.JOURNAL_DATABASE_NAME)
            context.noBackupFilesDir.resolve(PrototypeObservabilityRuntime.DIAGNOSTIC_DIRECTORY).deleteRecursively()
        }
    }

}
