package org.atlas.prototype.observability.sink

import org.atlas.prototype.observability.codec.AtlasEventCodec
import org.atlas.prototype.observability.codec.SafeEventSnapshot
import org.atlas.prototype.observability.model.EventOutcome
import org.atlas.prototype.observability.model.EventPhase
import org.atlas.prototype.observability.model.EventSeverity
import org.atlas.prototype.observability.model.EventType
import org.atlas.prototype.observability.model.ComponentCode
import org.atlas.prototype.observability.model.DiagnosticCode
import org.atlas.prototype.observability.model.ExecutionAttributes
import org.atlas.prototype.observability.privacy.EventPrivacyPolicy
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

enum class FileAdmissionOutcome {
    ACCEPTED, ACCEPTED_AFTER_COALESCING, DROPPED_CONTENTION, DROPPED_OVERFLOW,
    REJECTED_POLICY, REJECTED_INVALID, REJECTED_OVERSIZE, REJECTED_CLOSED, REJECTED_DEGRADED
}

enum class FileWriterHealth { HEALTHY, DEGRADED, CLOSED }


/**
 * Best-effort, bounded asynchronous diagnostic file sink. Admission is serialized only for
 * short in-memory queue operations; disk I/O is performed exclusively by the sink worker.
 *
 * The caller must inject an owned directory. This class does not discover an application path,
 * open a database, or participate in execution outcomes. Records contain only the canonical
 * safe snapshot encoding, wrapped as one Base64 line to avoid multiline/partial-record ambiguity.
 */
class FileDiagnosticSink(
    private val directory: File,
    private val config: Config = Config(),
    private val onDiskWrite: (File, ByteArray) -> Unit = { file, bytes ->
        FileOutputStream(file, true).use { stream ->
            stream.write(bytes)
        }
    },
    private val nowEpochMs: () -> Long = System::currentTimeMillis
) : AutoCloseable {

    data class Config(
        val queueCapacity: Int = 512,
        val maxFileBytes: Long = 256L * 1024L,
        val maxFiles: Int = 3,
        val maxAgeMs: Long = TimeUnit.DAYS.toMillis(7),
        val filePrefix: String = "atlas-diagnostic"
    ) {
        init {
            require(queueCapacity in 1..MAX_QUEUE_CAPACITY) { "queueCapacity must be between 1 and $MAX_QUEUE_CAPACITY" }
            require(maxFileBytes > 0)
            require(maxFiles >= 1)
            require(maxAgeMs > 0)
            require(filePrefix.matches(Regex("[A-Za-z0-9_-]{1,48}")))
        }
    }

    data class DropCounts(
        val overflow: Long,
        val rejected: Long,
        val writeFailures: Long,
        val coalesced: Long,
        val degradedDrops: Long,
        val contentionDrops: Long,
        val degraded: Boolean,
        val queueHighWaterMark: Long,
        val health: FileWriterHealth
    )

    data class HealthSnapshot(
        val state: FileWriterHealth,
        val writeFailures: Long,
        val overflowDrops: Long,
        val policyRejections: Long,
        val invalidRejections: Long,
        val oversizeRejections: Long,
        val closedRejections: Long,
        val degradedRejections: Long,
        val contentionDrops: Long,
        val coalescedEvents: Long,
        val degradedQueueDrops: Long,
        val queueHighWaterMark: Long,
        val queueSize: Int,
        val queueCapacity: Int
    )

    private data class ProgressKey(
        val executionId: UUID,
        val source: ComponentCode,
        val phase: EventPhase,
        val diagnosticCode: DiagnosticCode?,
        val execution: ExecutionAttributes
    )

    private data class FlushBarrier(val latch: CountDownLatch = CountDownLatch(1), val successful: AtomicBoolean = AtomicBoolean(false)) {
        fun complete(success: Boolean) { successful.set(success); latch.countDown() }
    }

    private data class Entry(
        val encoded: ByteArray?,
        val priority: Int = Int.MAX_VALUE,
        val progressKey: ProgressKey? = null,
        val barrier: FlushBarrier? = null
    )

    // Fair admission lock prevents concurrent producers from losing events to tryLock contention.
    // It protects only bounded in-memory queue operations; the worker owns all disk I/O.
    private val offerLock = ReentrantLock(true)
    private val queue = LinkedBlockingDeque<Entry>(config.queueCapacity)
    private val closed = AtomicBoolean(false)
    private val degraded = AtomicBoolean(false)
    private val overflowDrops = AtomicLong()
    private val rejectedDrops = AtomicLong()
    private val writeFailures = AtomicLong()
    private val coalescedDrops = AtomicLong()
    private val degradedQueueDrops = AtomicLong()
    private val contentionDrops = AtomicLong()
    private val policyRejections = AtomicLong()
    private val invalidRejections = AtomicLong()
    private val oversizeRejections = AtomicLong()
    private val closedRejections = AtomicLong()
    private val degradedRejections = AtomicLong()
    private val queueHighWaterMark = AtomicLong()
    private val worker = Thread(::drain, "atlas-file-diagnostic-sink").apply {
        isDaemon = true
        start()
    }

    /** Bounded admission only; disk I/O is performed exclusively by the sink worker. */
    fun offer(snapshot: SafeEventSnapshot): FileAdmissionOutcome {
        if (closed.get()) {
            closedRejections.incrementAndGet(); rejectedDrops.incrementAndGet()
            return FileAdmissionOutcome.REJECTED_CLOSED
        }
        if (degraded.get()) {
            degradedRejections.incrementAndGet(); rejectedDrops.incrementAndGet()
            return FileAdmissionOutcome.REJECTED_DEGRADED
        }
        val event = snapshot.event
        if (!EventPrivacyPolicy.allowsP0P1Only(event)) {
            policyRejections.incrementAndGet(); rejectedDrops.incrementAndGet()
            return FileAdmissionOutcome.REJECTED_POLICY
        }
        val encoded = try {
            val bytes = AtlasEventCodec.encode(snapshot).toByteArray(StandardCharsets.UTF_8)
            if (bytes.size > MAX_RECORD_BYTES) {
                oversizeRejections.incrementAndGet(); rejectedDrops.incrementAndGet()
                return FileAdmissionOutcome.REJECTED_OVERSIZE
            }
            (Base64.getEncoder().encodeToString(bytes) + "\n").toByteArray(StandardCharsets.US_ASCII).also {
                if (it.size.toLong() > config.maxFileBytes) {
                    oversizeRejections.incrementAndGet(); rejectedDrops.incrementAndGet()
                    return FileAdmissionOutcome.REJECTED_OVERSIZE
                }
            }
        } catch (_: Exception) {
            invalidRejections.incrementAndGet(); rejectedDrops.incrementAndGet()
            return FileAdmissionOutcome.REJECTED_INVALID
        }

        val entry = Entry(encoded, priority(snapshot), progressKey(snapshot))
        offerLock.lock()
        try {
            if (closed.get()) {
                closedRejections.incrementAndGet(); rejectedDrops.incrementAndGet()
                return FileAdmissionOutcome.REJECTED_CLOSED
            }
            if (degraded.get()) {
                degradedRejections.incrementAndGet(); rejectedDrops.incrementAndGet()
                return FileAdmissionOutcome.REJECTED_DEGRADED
            }

            var replacedProgress = false
            entry.progressKey?.let { key ->
                val previous = queue.firstOrNull { it.progressKey == key }
                if (previous != null && queue.remove(previous)) replacedProgress = true
            }

            if (queue.remainingCapacity() == 0) {
                val lowestPriority = queue.asSequence()
                    .filter { it.priority < entry.priority }
                    .minOfOrNull { it.priority }
                val victim = lowestPriority?.let { priority ->
                    queue.firstOrNull { it.priority == priority }
                }
                if (victim == null || !queue.remove(victim)) {
                    overflowDrops.incrementAndGet()
                    return FileAdmissionOutcome.DROPPED_OVERFLOW
                }
                overflowDrops.incrementAndGet()
            }
            if (!queue.offerLast(entry)) {
                overflowDrops.incrementAndGet()
                return FileAdmissionOutcome.DROPPED_OVERFLOW
            }
            if (replacedProgress) coalescedDrops.incrementAndGet()
            updateQueueHighWaterMark(queue.size)
            return if (replacedProgress) FileAdmissionOutcome.ACCEPTED_AFTER_COALESCING
                else FileAdmissionOutcome.ACCEPTED
        } finally {
            offerLock.unlock()
        }
    }

    /** Waits for all records admitted before this ordered queue barrier, with a hard timeout. */
    fun flush(timeoutMs: Long): Boolean {
        if (timeoutMs <= 0L || closed.get() || degraded.get()) return false
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val barrier = FlushBarrier()
        val locked = try { offerLock.tryLock((deadline - System.nanoTime()).coerceAtLeast(0L), TimeUnit.NANOSECONDS) }
        catch (_: InterruptedException) { Thread.currentThread().interrupt(); return false }
        if (!locked) return false
        val queued = try {
            if (closed.get() || degraded.get()) false
            else queue.offerLast(Entry(encoded = null, barrier = barrier), (deadline - System.nanoTime()).coerceAtLeast(0L), TimeUnit.NANOSECONDS)
        } catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
        finally { offerLock.unlock() }
        if (!queued) return false
        val completed = try { barrier.latch.await((deadline - System.nanoTime()).coerceAtLeast(0L), TimeUnit.NANOSECONDS) }
        catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
        return completed && barrier.successful.get() && !degraded.get()
    }

    fun dropCounts(): DropCounts = DropCounts(
        overflow = overflowDrops.get(),
        rejected = rejectedDrops.get(),
        writeFailures = writeFailures.get(),
        coalesced = coalescedDrops.get(),
        degradedDrops = degradedQueueDrops.get(),
        contentionDrops = contentionDrops.get(),
        degraded = degraded.get(),
        queueHighWaterMark = queueHighWaterMark.get(),
        health = writerHealth()
    )

    fun writerHealth(): FileWriterHealth = when {
        closed.get() -> FileWriterHealth.CLOSED
        degraded.get() -> FileWriterHealth.DEGRADED
        else -> FileWriterHealth.HEALTHY
    }

    /** Safe, bounded counters only: no paths, exception text, or event payloads. */
    fun healthSnapshot(): HealthSnapshot = HealthSnapshot(
        state = writerHealth(),
        writeFailures = writeFailures.get(),
        overflowDrops = overflowDrops.get(),
        policyRejections = policyRejections.get(),
        invalidRejections = invalidRejections.get(),
        oversizeRejections = oversizeRejections.get(),
        closedRejections = closedRejections.get(),
        degradedRejections = degradedRejections.get(),
        contentionDrops = contentionDrops.get(),
        coalescedEvents = coalescedDrops.get(),
        degradedQueueDrops = degradedQueueDrops.get(),
        queueHighWaterMark = queueHighWaterMark.get(),
        queueSize = queue.size,
        queueCapacity = config.queueCapacity
    )

    private fun updateQueueHighWaterMark(size: Int) {
        while (true) {
            val current = queueHighWaterMark.get()
            if (size.toLong() <= current || queueHighWaterMark.compareAndSet(current, size.toLong())) return
        }
    }

    private fun drain() {
        while (true) {
            if (degraded.get()) return
            val entry = try {
                queue.poll(100, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                if (closed.get() || degraded.get()) return
                continue
            }
            if (entry == null) {
                if (closed.get() || degraded.get()) return
                continue
            }
            val barrier = entry.barrier
            if (barrier != null) {
                barrier.complete(!degraded.get())
                continue
            }
            val encoded = entry.encoded ?: continue
            try {
                writeRecord(encoded)
            } catch (_: Exception) {
                writeFailures.incrementAndGet()
                offerLock.lock()
                try {
                    degraded.set(true)
                    queue.forEach { it.barrier?.complete(false) }
                    degradedQueueDrops.addAndGet(queue.size.toLong())
                    queue.clear()
                } finally {
                    offerLock.unlock()
                }
                return
            }
        }
    }

    @Throws(IOException::class)
    private fun writeRecord(bytes: ByteArray) {
        if (!directory.exists() && !directory.mkdirs()) throw IOException("sink directory unavailable")
        if (!directory.isDirectory) throw IOException("sink directory invalid")
        recoverActiveTail()
        rotateIfNeeded(bytes.size.toLong())
        val active = File(directory, "${config.filePrefix}-0.log")
        onDiskWrite(active, bytes)
        enforceRetention()
    }

    /**
     * A process may stop during append. Preserve all complete newline-terminated records and
     * truncate only the incomplete tail of the sink-owned active file.
     */
    private fun recoverActiveTail() {
        val active = File(directory, "${config.filePrefix}-0.log")
        if (!active.exists()) return
        if (!active.isFile) throw IOException("active diagnostic path is not a file")
        RandomAccessFile(active, "rw").use { file ->
            val length = file.length()
            if (length == 0L) return
            file.seek(length - 1)
            if (file.read() == NEWLINE_BYTE) return
            var position = length - 1
            while (position >= 0L) {
                file.seek(position)
                if (file.read() == NEWLINE_BYTE) {
                    file.setLength(position + 1)
                    return
                }
                position--
            }
            file.setLength(0L)
        }
    }

    private fun rotateIfNeeded(incomingBytes: Long) {
        val active = File(directory, "${config.filePrefix}-0.log")
        if (!active.exists() || active.length() + incomingBytes <= config.maxFileBytes) return
        for (index in config.maxFiles - 1 downTo 1) {
            val from = File(directory, "${config.filePrefix}-${index - 1}.log")
            val to = File(directory, "${config.filePrefix}-${index}.log")
            if (to.exists() && !to.delete()) throw IOException("rotation delete failed")
            if (from.exists() && !from.renameTo(to)) throw IOException("rotation rename failed")
        }
        if (active.exists() && !active.delete()) throw IOException("rotation active delete failed")
    }

    private fun enforceRetention() {
        val now = nowEpochMs()
        // Age retention applies to rotated files only. The active file is not removed merely
        // because it is old; it remains available until ordinary size-based rotation.
        rotatedFiles().forEach { file ->
            if (now - file.lastModified() > config.maxAgeMs && !file.delete()) {
                throw IOException("retention age delete failed")
            }
        }
        ownedFiles().sortedByDescending { it.lastModified() }
            .drop(config.maxFiles)
            .forEach { if (!it.delete()) throw IOException("retention cap delete failed") }
    }

    private fun ownedFiles(): List<File> =
        directory.listFiles()?.filter {
            it.isFile && it.name.matches(Regex("${Regex.escape(config.filePrefix)}-[0-9]+\\.log"))
        } ?: emptyList()

    private fun rotatedFiles(): List<File> = ownedFiles().filter { file ->
        file.name.removePrefix("${config.filePrefix}-").removeSuffix(".log").toIntOrNull()?.let { it > 0 } == true
    }

    private fun progressKey(snapshot: SafeEventSnapshot): ProgressKey? {
        val event = snapshot.event
        if (event.eventType != EventType.EXECUTION_PHASE_CHANGED || event.outcome != null ||
            event.severity == EventSeverity.WARNING || event.severity == EventSeverity.ERROR ||
            event.severity == EventSeverity.CRITICAL) return null
        val phase = event.phase ?: return null
        if (phase in TERMINAL_PHASES) return null
        val execution = event.payload as? ExecutionAttributes ?: return null
        val executionId = event.executionId ?: return null
        return ProgressKey(
            executionId = executionId,
            source = event.source,
            phase = phase,
            diagnosticCode = event.diagnosticCode,
            execution = execution
        )
    }

    private fun priority(snapshot: SafeEventSnapshot): Int {
        val event = snapshot.event
        if (event.outcome == EventOutcome.UNKNOWN || event.severity == EventSeverity.CRITICAL) return 4
        if (event.outcome != null ||
            event.eventType == EventType.EXECUTION_FAILED ||
            event.eventType == EventType.EXECUTION_COMPLETED ||
            event.eventType == EventType.RECOVERY_PERFORMED ||
            event.severity == EventSeverity.ERROR) return 3
        if (event.severity == EventSeverity.WARNING) return 2
        return 1
    }

    override fun close() {
        offerLock.lock()
        try {
            closed.set(true)
        } finally {
            offerLock.unlock()
        }
        if (Thread.currentThread() !== worker) worker.join(WORKER_JOIN_TIMEOUT_MS)
    }

    companion object {
        const val MAX_QUEUE_CAPACITY = 512
        private const val MAX_RECORD_BYTES = 32 * 1024
        private const val NEWLINE_BYTE = 10
        private const val WORKER_JOIN_TIMEOUT_MS = 1_000L
        private val TERMINAL_PHASES = setOf(
            EventPhase.COMPLETED,
            EventPhase.FAILED,
            EventPhase.CANCELLED,
            EventPhase.UNKNOWN,
            EventPhase.RECOVERED
        )
    }
}
