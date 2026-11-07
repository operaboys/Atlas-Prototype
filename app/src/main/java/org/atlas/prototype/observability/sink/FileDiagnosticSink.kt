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
import org.atlas.prototype.observability.model.RecordingClass
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

/**
 * Best-effort, non-blocking diagnostic file sink.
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
            require(queueCapacity > 0)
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
        val degraded: Boolean
    )

    private data class ProgressKey(
        val executionId: UUID,
        val source: ComponentCode,
        val phase: EventPhase,
        val diagnosticCode: DiagnosticCode?,
        val execution: ExecutionAttributes
    )

    private data class Entry(
        val encoded: ByteArray,
        val priority: Int,
        val progressKey: ProgressKey?
    )

    private val offerLock = ReentrantLock()
    private val queue = LinkedBlockingDeque<Entry>(config.queueCapacity)
    private val closed = AtomicBoolean(false)
    private val degraded = AtomicBoolean(false)
    private val overflowDrops = AtomicLong()
    private val rejectedDrops = AtomicLong()
    private val writeFailures = AtomicLong()
    private val coalescedDrops = AtomicLong()
    private val degradedQueueDrops = AtomicLong()
    private val contentionDrops = AtomicLong()
    private val worker = Thread(::drain, "atlas-file-diagnostic-sink").apply {
        isDaemon = true
        start()
    }

    /** Returns without waiting for disk I/O. False means rejected or dropped. */
    fun offer(snapshot: SafeEventSnapshot): Boolean {
        if (closed.get() || degraded.get()) {
            rejectedDrops.incrementAndGet()
            return false
        }
        val event = snapshot.event
        if (event.recordingClass == RecordingClass.P2 || event.recordingClass == RecordingClass.P3) {
            rejectedDrops.incrementAndGet()
            return false
        }
        val encoded = try {
            val safeText = AtlasEventCodec.encode(snapshot)
            val bytes = safeText.toByteArray(StandardCharsets.UTF_8)
            if (bytes.size > MAX_RECORD_BYTES) {
                rejectedDrops.incrementAndGet()
                return false
            }
            val line = Base64.getEncoder().encodeToString(bytes) + "\n"
            line.toByteArray(StandardCharsets.US_ASCII).also {
                if (it.size.toLong() > config.maxFileBytes) {
                    rejectedDrops.incrementAndGet()
                    return false
                }
            }
        } catch (_: Exception) {
            rejectedDrops.incrementAndGet()
            return false
        }

        val entry = Entry(encoded, priority(snapshot), progressKey(snapshot))
        if (!offerLock.tryLock()) {
            contentionDrops.incrementAndGet()
            return false
        }
        try {
            if (closed.get() || degraded.get()) {
                rejectedDrops.incrementAndGet()
                return false
            }

            // Repeated non-terminal progress for the same execution/phase is replaceable.
            // Terminal, UNKNOWN, warning and error events are never coalesced by this key.
            val key = entry.progressKey
            if (key != null) {
                val previous = queue.firstOrNull { it.progressKey == key }
                if (previous != null && queue.remove(previous)) {
                    coalescedDrops.incrementAndGet()
                }
            }

            if (queue.remainingCapacity() == 0) {
                // Evict the oldest event at the lowest priority strictly below the incoming one.
                val lowestPriority = queue.asSequence()
                    .filter { it.priority < entry.priority }
                    .minOfOrNull { it.priority }
                val victim = if (lowestPriority == null) null
                    else queue.firstOrNull { it.priority == lowestPriority }
                if (victim == null || !queue.remove(victim)) {
                    overflowDrops.incrementAndGet()
                    return false
                }
                overflowDrops.incrementAndGet()
            }
            if (!queue.offerLast(entry)) {
                overflowDrops.incrementAndGet()
                return false
            }
        } finally {
            offerLock.unlock()
        }
        return true
    }

    fun dropCounts(): DropCounts = DropCounts(
        overflow = overflowDrops.get(),
        rejected = rejectedDrops.get(),
        writeFailures = writeFailures.get(),
        coalesced = coalescedDrops.get(),
        degradedDrops = degradedQueueDrops.get(),
        contentionDrops = contentionDrops.get(),
        degraded = degraded.get()
    )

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
            try {
                writeRecord(entry.encoded)
            } catch (_: Exception) {
                writeFailures.incrementAndGet()
                offerLock.lock()
                try {
                    degraded.set(true)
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
