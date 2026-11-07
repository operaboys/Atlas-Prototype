package org.atlas.prototype.observability.sink

import org.atlas.prototype.observability.codec.SafeEventSnapshot
import org.atlas.prototype.observability.codec.SnapshotRejection
import org.atlas.prototype.observability.codec.SnapshotResult
import org.atlas.prototype.observability.model.*
import org.atlas.prototype.observability.taxonomy.DiagnosticCode
import org.junit.Assert.*
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class FileDiagnosticSinkTest {
    private fun snapshot(): SafeEventSnapshot {
        val event = AtlasEvent(
            eventId = UUID.randomUUID(),
            occurredAtEpochMs = 1_700_000_000_000,
            scope = EventScope.EXECUTION,
            eventType = EventType.EXECUTION_PHASE_CHANGED,
            source = ComponentCode.TERMUX_ADAPTER,
            executionId = UUID.randomUUID(),
            severity = EventSeverity.INFO,
            recordingClass = RecordingClass.P1,
            phase = EventPhase.EXECUTING,
            diagnosticCode = DiagnosticCode.NONE,
            payload = ExecutionAttributes(
                adapterCode = AdapterCode.FAKE,
                executionPhase = ExecutionPhase.RUNNING,
                dispatchState = DispatchState.DISPATCHED,
                attempt = 1
            )
        )
        return (SafeEventSnapshot.capture(event) as SnapshotResult.Accepted).snapshot
    }

    private fun eventWithClass(recordingClass: RecordingClass): AtlasEvent =
        snapshot().event.copy(recordingClass = recordingClass)

    @Test
    fun offerIsNonBlockingAndWritesOneEncodedSafeRecord() {
        val directory = Files.createTempDirectory("atlas-file-sink-test").toFile()
        val written = CountDownLatch(1)
        val captured = mutableListOf<ByteArray>()
        val sink = FileDiagnosticSink(directory, onDiskWrite = { _, bytes ->
            synchronized(captured) { captured += bytes.copyOf() }
            written.countDown()
        })

        try {
            assertTrue(sink.offer(snapshot()))
            assertTrue("writer should persist accepted record", written.await(2, TimeUnit.SECONDS))
            val line = synchronized(captured) { String(captured.single(), StandardCharsets.US_ASCII).trim() }
            val decoded = String(Base64.getDecoder().decode(line), StandardCharsets.UTF_8)
            assertTrue(decoded.startsWith("format=ATLAS_EVENT_V1"))
            assertTrue(decoded.contains("recordingClass=P1"))
            assertFalse(decoded.contains("raw stdout"))
        } finally {
            sink.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun snapshotCaptureRejectsP2AndP3BeforeSink() {
        assertEquals(
            SnapshotResult.Rejected(SnapshotRejection.NON_DIAGNOSTIC_RECORDING_CLASS),
            SafeEventSnapshot.capture(eventWithClass(RecordingClass.P2))
        )
        assertEquals(
            SnapshotResult.Rejected(SnapshotRejection.NON_DIAGNOSTIC_RECORDING_CLASS),
            SafeEventSnapshot.capture(eventWithClass(RecordingClass.P3))
        )
    }

    @Test
    fun rotationKeepsConfiguredFileCountAndBoundsEachFile() {
        val directory = Files.createTempDirectory("atlas-file-sink-rotation").toFile()
        val sink = FileDiagnosticSink(
            directory,
            config = FileDiagnosticSink.Config(queueCapacity = 8, maxFileBytes = 1_200, maxFiles = 2),
            onDiskWrite = { file, bytes ->
                file.parentFile?.mkdirs()
                file.appendBytes(bytes)
            }
        )
        try {
            repeat(5) { assertTrue(sink.offer(snapshot())) }
            sink.close()
            val files = directory.listFiles()?.filter { it.name.startsWith("atlas-diagnostic-") }.orEmpty()
            assertTrue(files.size <= 2)
            assertTrue(files.all { it.length() <= 1_200L })
        } finally {
            sink.close()
            directory.deleteRecursively()
        }
    }
}
