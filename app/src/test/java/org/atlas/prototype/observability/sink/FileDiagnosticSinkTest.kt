package org.atlas.prototype.observability.sink

import org.atlas.prototype.observability.codec.SafeEventSnapshot
import org.atlas.prototype.observability.sink.FileAdmissionOutcome
import org.atlas.prototype.observability.sink.FileWriterHealth
import org.atlas.prototype.observability.codec.SnapshotRejection
import org.atlas.prototype.observability.codec.SnapshotResult
import org.atlas.prototype.observability.model.*
import org.atlas.prototype.observability.taxonomy.DiagnosticCode
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

class FileDiagnosticSinkTest {
    private fun snapshot(
        executionId: UUID = UUID.randomUUID(),
        eventId: UUID = UUID.randomUUID(),
        severity: EventSeverity = EventSeverity.INFO,
        phase: EventPhase = EventPhase.EXECUTING,
        outcome: EventOutcome? = null
    ): SafeEventSnapshot {
        val event = AtlasEvent(
            eventId = eventId,
            occurredAtEpochMs = 1_700_000_000_000,
            scope = EventScope.EXECUTION,
            eventType = EventType.EXECUTION_PHASE_CHANGED,
            source = ComponentCode.TERMUX_ADAPTER,
            executionId = executionId,
            severity = severity,
            recordingClass = RecordingClass.DIAGNOSTIC,
            phase = phase,
            outcome = outcome,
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


    private fun recoverySnapshot(): SafeEventSnapshot {
        val event = AtlasEvent(
            eventId = UUID.randomUUID(),
            occurredAtEpochMs = 1_700_000_000_000,
            scope = EventScope.EXECUTION,
            eventType = EventType.RECOVERY_PERFORMED,
            source = ComponentCode.RECOVERY,
            executionId = UUID.randomUUID(),
            severity = EventSeverity.INFO,
            recordingClass = RecordingClass.DIAGNOSTIC,
            diagnosticCode = DiagnosticCode.NONE,
            payload = RecoveryAttributes(
                recoveryStage = RecoveryStage.STARTUP_SCAN,
                recoveryDecision = RecoveryDecision.NO_OP,
                inspectedCount = 1,
                reconciledCount = 0
            )
        )
        return (SafeEventSnapshot.capture(event) as SnapshotResult.Accepted).snapshot
    }

    private fun decodedEventIds(records: List<ByteArray>): Set<UUID> =
        records.map { bytes ->
            val line = String(bytes, StandardCharsets.US_ASCII).trim()
            val decoded = String(Base64.getDecoder().decode(line), StandardCharsets.UTF_8)
            UUID.fromString(decoded.lineSequence().first { it.startsWith("eventId=") }.substringAfter('='))
        }.toSet()

    private fun awaitCondition(description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(description, condition())
    }

    @Test
    fun queueCapacityMustStayWithinHardV1Bounds() {
        assertEquals(1, FileDiagnosticSink.Config(queueCapacity = 1).queueCapacity)
        assertEquals(512, FileDiagnosticSink.Config(queueCapacity = 512).queueCapacity)
        assertThrows(IllegalArgumentException::class.java) { FileDiagnosticSink.Config(queueCapacity = 0) }
        assertThrows(IllegalArgumentException::class.java) { FileDiagnosticSink.Config(queueCapacity = 513) }
    }



    @Test
    fun oversizeAdmissionIsTypedAndHealthSnapshotContainsOnlyBoundedMetadata() {
        val directory = Files.createTempDirectory("atlas-file-sink-oversize").toFile()
        val sink = FileDiagnosticSink(directory, config = FileDiagnosticSink.Config(maxFileBytes = 1L))
        try {
            assertEquals(FileAdmissionOutcome.REJECTED_OVERSIZE, sink.offer(snapshot()))
            val health = sink.healthSnapshot()
            assertEquals(FileWriterHealth.HEALTHY, health.state)
            assertEquals(1L, health.oversizeRejections)
            assertEquals(0, health.queueSize)
            assertEquals(512, health.queueCapacity)
            assertFalse(health.toString().contains(directory.absolutePath))
            assertFalse(health.toString().contains("exception"))
        } finally {
            sink.close()
            directory.deleteRecursively()
        }
    }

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
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(snapshot()))
            assertTrue("writer should persist accepted record", written.await(2, TimeUnit.SECONDS))
            val line = synchronized(captured) { String(captured.single(), StandardCharsets.US_ASCII).trim() }
            val decoded = String(Base64.getDecoder().decode(line), StandardCharsets.UTF_8)
            assertTrue(decoded.startsWith("format=ATLAS_EVENT_V1"))
            assertTrue(decoded.contains("recordingClass=DIAGNOSTIC"))
            assertFalse(decoded.contains("raw stdout"))
        } finally {
            sink.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun snapshotCaptureRejectsDisallowedStructuredMetadataBeforeSink() {
        val unsafe = eventWithClass(RecordingClass.DIAGNOSTIC).copy(
            eventType = EventType.DIAGNOSTIC_ERROR,
            severity = EventSeverity.ERROR,
            diagnosticCode = DiagnosticCode.EXECUTION_FAILED,
            payload = DiagnosticErrorAttributes(
                ExceptionKind.ILLEGAL_STATE, emptyList(),
                listOf(SanitizedStackFrame(ComponentCode.TERMUX_ADAPTER, "dispatch", 42)),
                DiagnosticCode.EXECUTION_FAILED, retryable = false
            )
        )
        assertEquals(
            SnapshotResult.Rejected(SnapshotRejection.PRIVACY_POLICY_REJECTED),
            SafeEventSnapshot.capture(unsafe)
        )
    }

    @Test
    fun coalescesRepeatedProgressBeforeOverflowAndKeepsLatestRecord() {
        val directory = Files.createTempDirectory("atlas-file-sink-coalesce").toFile()
        val writerEntered = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val captured = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
        val firstWrite = AtomicInteger()
        val sink = FileDiagnosticSink(
            directory,
            config = FileDiagnosticSink.Config(queueCapacity = 1),
            onDiskWrite = { _, bytes ->
                captured += bytes.copyOf()
                if (firstWrite.getAndIncrement() == 0) {
                    writerEntered.countDown()
                    releaseWriter.await(2, TimeUnit.SECONDS)
                }
            }
        )
        val blocker = snapshot()
        val executionId = UUID.randomUUID()
        val superseded = snapshot(executionId = executionId, phase = EventPhase.WAITING)
        val latest = snapshot(executionId = executionId, phase = EventPhase.WAITING)
        try {
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(blocker))
            assertTrue(writerEntered.await(2, TimeUnit.SECONDS))
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(superseded))
            assertEquals(FileAdmissionOutcome.ACCEPTED_AFTER_COALESCING, sink.offer(latest))
            assertEquals(1L, sink.dropCounts().coalesced)
            assertEquals(1L, sink.dropCounts().queueHighWaterMark)
            assertEquals(1L, sink.dropCounts().queueHighWaterMark)
            assertEquals(0L, sink.dropCounts().overflow)
            releaseWriter.countDown()
            sink.close()
            val ids = decodedEventIds(captured)
            assertTrue(ids.contains(blocker.event.eventId))
            assertTrue(ids.contains(latest.event.eventId))
            assertFalse(ids.contains(superseded.event.eventId))
        } finally {
            releaseWriter.countDown()
            sink.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun terminalAndRecoveryEventsEvictProgressAtSaturation() {
        val directory = Files.createTempDirectory("atlas-file-sink-terminal-priority").toFile()
        val writerEntered = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val captured = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
        val firstWrite = AtomicInteger()
        val sink = FileDiagnosticSink(
            directory,
            config = FileDiagnosticSink.Config(queueCapacity = 2),
            onDiskWrite = { _, bytes ->
                captured += bytes.copyOf()
                if (firstWrite.getAndIncrement() == 0) {
                    writerEntered.countDown()
                    releaseWriter.await(2, TimeUnit.SECONDS)
                }
            }
        )
        val blocker = snapshot()
        val progressOne = snapshot()
        val progressTwo = snapshot()
        val terminal = (SafeEventSnapshot.capture(
            snapshot(phase = EventPhase.COMPLETED, outcome = EventOutcome.SUCCESS)
                .event.copy(eventType = EventType.EXECUTION_COMPLETED)
        ) as SnapshotResult.Accepted).snapshot
        val recovery = recoverySnapshot()
        try {
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(blocker))
            assertTrue(writerEntered.await(2, TimeUnit.SECONDS))
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(progressOne))
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(progressTwo))
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(terminal))
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(recovery))
            assertEquals(2L, sink.dropCounts().overflow)
            releaseWriter.countDown()
            sink.close()
            val ids = decodedEventIds(captured)
            assertTrue(ids.contains(blocker.event.eventId))
            assertTrue(ids.contains(terminal.event.eventId))
            assertTrue(ids.contains(recovery.event.eventId))
            assertFalse(ids.contains(progressOne.event.eventId))
            assertFalse(ids.contains(progressTwo.event.eventId))
        } finally {
            releaseWriter.countDown()
            sink.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun saturatedQueueEvictsLowestPriorityForCriticalEvent() {
        val directory = Files.createTempDirectory("atlas-file-sink-priority").toFile()
        val writerEntered = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val captured = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
        val firstWrite = AtomicInteger()
        val sink = FileDiagnosticSink(
            directory,
            config = FileDiagnosticSink.Config(queueCapacity = 2),
            onDiskWrite = { _, bytes ->
                captured += bytes.copyOf()
                if (firstWrite.getAndIncrement() == 0) {
                    writerEntered.countDown()
                    releaseWriter.await(2, TimeUnit.SECONDS)
                }
            }
        )
        val blocker = snapshot()
        val oldestLow = snapshot()
        val newestLow = snapshot()
        val critical = snapshot(severity = EventSeverity.CRITICAL, outcome = EventOutcome.UNKNOWN)
        try {
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(blocker))
            assertTrue(writerEntered.await(2, TimeUnit.SECONDS))
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(oldestLow))
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(newestLow))
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(critical))
            assertEquals(1L, sink.dropCounts().overflow)
            releaseWriter.countDown()
            sink.close()
            val ids = decodedEventIds(captured)
            assertTrue(ids.contains(blocker.event.eventId))
            assertTrue(ids.contains(newestLow.event.eventId))
            assertTrue(ids.contains(critical.event.eventId))
            assertFalse(ids.contains(oldestLow.event.eventId))
        } finally {
            releaseWriter.countDown()
            sink.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun writerFailureDegradesSinkAndDropsPendingRecordsWithoutRetryLoop() {
        val directory = Files.createTempDirectory("atlas-file-sink-failure").toFile()
        val writerEntered = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val attempts = AtomicInteger()
        val sink = FileDiagnosticSink(
            directory,
            config = FileDiagnosticSink.Config(queueCapacity = 4),
            onDiskWrite = { _, _ ->
                attempts.incrementAndGet()
                writerEntered.countDown()
                releaseWriter.await(2, TimeUnit.SECONDS)
                throw IOException("injected writer failure")
            }
        )
        try {
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(snapshot()))
            assertTrue(writerEntered.await(2, TimeUnit.SECONDS))
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(snapshot()))
            releaseWriter.countDown()
            awaitCondition("sink should enter degraded state") { sink.dropCounts().degraded }
            assertEquals(FileWriterHealth.DEGRADED, sink.writerHealth())
            assertEquals(FileAdmissionOutcome.REJECTED_DEGRADED, sink.offer(snapshot()))
            sink.close()
            val counts = sink.dropCounts()
            assertEquals(1L, counts.writeFailures)
            assertEquals(FileWriterHealth.CLOSED, counts.health)
            assertEquals(1L, counts.degradedDrops)
            assertEquals(1, attempts.get())
            assertTrue(counts.rejected >= 1L)
        } finally {
            releaseWriter.countDown()
            sink.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun closeDrainsAcceptedQueueIsIdempotentAndRejectsLaterOffers() {
        val directory = Files.createTempDirectory("atlas-file-sink-close").toFile()
        val writerEntered = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val captured = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
        val firstWrite = AtomicInteger()
        val sink = FileDiagnosticSink(directory, onDiskWrite = { _, bytes ->
            captured += bytes.copyOf()
            if (firstWrite.getAndIncrement() == 0) {
                writerEntered.countDown()
                releaseWriter.await(2, TimeUnit.SECONDS)
            }
        })
        val first = snapshot()
        val second = snapshot()
        val closer = Thread { sink.close() }
        try {
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(first))
            assertTrue(writerEntered.await(2, TimeUnit.SECONDS))
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(second))
            closer.start()
            Thread.sleep(50)
            releaseWriter.countDown()
            closer.join(2_000)
            assertFalse("close should finish after the writer drains", closer.isAlive)
            sink.close()
            assertEquals(setOf(first.event.eventId, second.event.eventId), decodedEventIds(captured))
            assertEquals(FileAdmissionOutcome.REJECTED_CLOSED, sink.offer(snapshot()))
            assertEquals(1L, sink.dropCounts().rejected)
            assertEquals(FileWriterHealth.CLOSED, sink.writerHealth())
        } finally {
            releaseWriter.countDown()
            if (closer.isAlive) closer.join(2_000)
            sink.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun recoversIncompleteTailWithoutRemovingCompletedRecords() {
        val directory = Files.createTempDirectory("atlas-file-sink-tail").toFile()
        val active = File(directory, "atlas-diagnostic-0.log")
        val completeLine = Base64.getEncoder().encodeToString("complete-record".toByteArray(StandardCharsets.UTF_8))
        active.writeText(completeLine + "\npartial-tail", StandardCharsets.US_ASCII)
        val sink = FileDiagnosticSink(directory)
        try {
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(snapshot()))
            sink.close()
            val contents = active.readText(StandardCharsets.US_ASCII)
            assertTrue(contents.startsWith(completeLine + "\n"))
            assertFalse(contents.contains("partial-tail"))
            assertEquals(2, contents.lineSequence().filter { it.isNotEmpty() }.count())
        } finally {
            sink.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun retentionDeletesExpiredRotatedFilesButPreservesOldActiveAndUnownedFiles() {
        val directory = Files.createTempDirectory("atlas-file-sink-retention").toFile()
        val now = 1_700_000_000_000L
        val active = File(directory, "atlas-diagnostic-0.log").apply { writeText("active-record\n") }
        val expired = File(directory, "atlas-diagnostic-1.log").apply { writeText("expired-record\n") }
        val boundary = File(directory, "atlas-diagnostic-2.log").apply { writeText("boundary-record\n") }
        val unowned = File(directory, "atlas-diagnostic-not-owned.log").apply { writeText("keep-me\n") }
        listOf(active, expired, unowned).forEach { it.setLastModified(now - 10_000L) }
        boundary.setLastModified(now - 100L)
        val sink = FileDiagnosticSink(
            directory,
            config = FileDiagnosticSink.Config(maxAgeMs = 100L, maxFileBytes = 16 * 1024L),
            nowEpochMs = { now }
        )
        try {
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(snapshot()))
            sink.close()
            assertTrue("old active file must not be deleted by age alone", active.exists())
            assertFalse("expired rotated file should be removed", expired.exists())
            assertTrue("file exactly at the age boundary should remain", boundary.exists())
            assertTrue("unowned similarly named file must remain untouched", unowned.exists())
        } finally {
            sink.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun rotationFailureDegradesSinkAndDoesNotInvokeWriter() {
        val directory = Files.createTempDirectory("atlas-file-sink-rotation-failure").toFile()
        val active = File(directory, "atlas-diagnostic-0.log")
        active.writeText("x\n".repeat(2_048), StandardCharsets.US_ASCII)
        val blockedRotationTarget = File(directory, "atlas-diagnostic-1.log")
        blockedRotationTarget.mkdirs()
        File(blockedRotationTarget, "do-not-delete").writeText("fixture")
        val writerCalls = AtomicInteger()
        val sink = FileDiagnosticSink(
            directory,
            config = FileDiagnosticSink.Config(maxFileBytes = 4_096L, maxFiles = 2),
            onDiskWrite = { _, _ -> writerCalls.incrementAndGet() }
        )
        try {
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(snapshot()))
            awaitCondition("rotation failure should degrade sink") { sink.dropCounts().degraded }
            sink.close()
            assertEquals(1L, sink.dropCounts().writeFailures)
            assertEquals(0, writerCalls.get())
            assertTrue(File(blockedRotationTarget, "do-not-delete").exists())
        } finally {
            sink.close()
            directory.deleteRecursively()
        }
    }


    @Test
    fun saturatedQueueDropsIncomingEventWhenNoLowerPriorityVictimExists() {
        val directory = Files.createTempDirectory("atlas-file-sink-equal-priority").toFile()
        val writerEntered = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val captured = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
        val firstWrite = AtomicInteger()
        val sink = FileDiagnosticSink(
            directory,
            config = FileDiagnosticSink.Config(queueCapacity = 1),
            onDiskWrite = { _, bytes ->
                captured += bytes.copyOf()
                if (firstWrite.getAndIncrement() == 0) {
                    writerEntered.countDown()
                    releaseWriter.await(2, TimeUnit.SECONDS)
                }
            }
        )
        val blocker = snapshot()
        val warningExecutionId = UUID.randomUUID()
        val queuedWarning = snapshot(executionId = warningExecutionId, severity = EventSeverity.WARNING)
        val droppedWarning = snapshot(executionId = warningExecutionId, severity = EventSeverity.WARNING)
        try {
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(blocker))
            assertTrue(writerEntered.await(2, TimeUnit.SECONDS))
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(queuedWarning))
            assertEquals(FileAdmissionOutcome.DROPPED_OVERFLOW, sink.offer(droppedWarning))
            assertEquals(1L, sink.dropCounts().overflow)
            assertEquals(0L, sink.dropCounts().coalesced)
            releaseWriter.countDown()
            sink.close()
            val ids = decodedEventIds(captured)
            assertTrue(ids.contains(blocker.event.eventId))
            assertTrue(ids.contains(queuedWarning.event.eventId))
            assertFalse(ids.contains(droppedWarning.event.eventId))
        } finally {
            releaseWriter.countDown()
            sink.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun rotationKeepsConfiguredFileCountAndBoundsEachFile() {
        val directory = Files.createTempDirectory("atlas-file-sink-rotation").toFile()
        val sink = FileDiagnosticSink(
            directory,
            config = FileDiagnosticSink.Config(queueCapacity = 8, maxFileBytes = 1_200, maxFiles = 2)
        )
        try {
            repeat(5) { assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(snapshot())) }
            sink.close()
            val files = directory.listFiles()?.filter { it.name.startsWith("atlas-diagnostic-") && it.isFile }.orEmpty()
            assertTrue(files.size <= 2)
            assertTrue(files.all { it.length() <= 1_200L })
        } finally {
            sink.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun offerWaitsBrieflyForAdmissionLockInsteadOfDroppingOnContention() {
        val directory = Files.createTempDirectory("atlas-file-sink-contention").toFile()
        val sink = FileDiagnosticSink(directory)
        val field = FileDiagnosticSink::class.java.getDeclaredField("offerLock").apply {
            isAccessible = true
        }
        val lock = field.get(sink) as ReentrantLock
        val lockHeld = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val holder = Thread {
            lock.lock()
            try {
                lockHeld.countDown()
                releaseLock.await(2, TimeUnit.SECONDS)
            } finally {
                lock.unlock()
            }
        }
        val releaser = Thread {
            try {
                Thread.sleep(50)
            } finally {
                releaseLock.countDown()
            }
        }
        try {
            holder.start()
            assertTrue("lock holder should acquire admission lock", lockHeld.await(2, TimeUnit.SECONDS))
            releaser.start()
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(snapshot()))
            assertEquals(0L, sink.dropCounts().contentionDrops)
        } finally {
            releaseLock.countDown()
            holder.join(2_000)
            releaser.join(2_000)
            assertFalse("lock holder should terminate", holder.isAlive)
            assertFalse("lock releaser should terminate", releaser.isAlive)
            sink.close()
            directory.deleteRecursively()
        }
    }


    @Test
    fun concurrentAdmissionRemainsBoundedAndAccountsForContentionOrOverflow() {
        val directory = Files.createTempDirectory("atlas-file-sink-concurrent").toFile()
        val writerEntered = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val firstWrite = AtomicInteger()
        val sink = FileDiagnosticSink(
            directory,
            config = FileDiagnosticSink.Config(queueCapacity = 8),
            onDiskWrite = { _, _ ->
                if (firstWrite.getAndIncrement() == 0) {
                    writerEntered.countDown()
                    releaseWriter.await(3, TimeUnit.SECONDS)
                }
            }
        )
        val workers = 8
        val ready = CountDownLatch(workers)
        val startGate = CountDownLatch(1)
        val accepted = AtomicInteger()
        val threads = (0 until workers).map {
            Thread {
                ready.countDown()
                startGate.await()
                repeat(50) {
                    if (sink.offer(snapshot()) == FileAdmissionOutcome.ACCEPTED) accepted.incrementAndGet()
                }
            }.apply { start() }
        }
        try {
            assertEquals(FileAdmissionOutcome.ACCEPTED, sink.offer(snapshot()))
            assertTrue(writerEntered.await(2, TimeUnit.SECONDS))
            assertTrue(ready.await(2, TimeUnit.SECONDS))
            val started = System.nanoTime()
            startGate.countDown()
            threads.forEach { it.join(2_000) }
            assertTrue("all admission threads must finish promptly", threads.none { it.isAlive })
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2_000L)
            releaseWriter.countDown()
            sink.close()
            val counts = sink.dropCounts()
            assertTrue(accepted.get() <= workers * 50)
            assertEquals("admission lock contention must not drop records", 0L, counts.contentionDrops)
            assertTrue("bounded queue saturation must be accounted", counts.overflow > 0L)
        } finally {
            releaseWriter.countDown()
            threads.forEach { if (it.isAlive) it.join(2_000) }
            sink.close()
            directory.deleteRecursively()
        }
    }

}
