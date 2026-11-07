package org.atlas.prototype.observability.sink

import org.atlas.prototype.observability.codec.AtlasEventCodec
import org.atlas.prototype.observability.codec.SafeEventSnapshot
import org.atlas.prototype.observability.model.EventOutcome
import org.atlas.prototype.observability.model.EventSeverity
import org.atlas.prototype.observability.model.EventType
import org.atlas.prototype.observability.model.RecordingClass
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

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
            stream.fd.sync()
        }
    }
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

    data class DropCounts(val overflow: Long, val rejected: Long, val writeFailures: Long)

    private data class Entry(val snapshot: SafeEventSnapshot, val encoded: ByteArray, val priority: Int)

    private val lock = Any()
    private val queue = ArrayDeque<Entry>()
    private val closed = AtomicBoolean(false)
    private val overflowDrops = AtomicLong()
    private val rejectedDrops = AtomicLong()
    private val writeFailures = AtomicLong()
    private val worker = Thread(::drain, "atlas-file-diagnostic-sink").apply {
        isDaemon = true
        start()
    }

    /** Returns immediately. False means rejected or dropped; neither case affects caller behavior. */
    fun offer(snapshot: SafeEventSnapshot): Boolean {
        if (closed.get()) {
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
            Base64.getEncoder().encode(bytes).let { encodedBytes ->
                (String(encodedBytes, StandardCharsets.US_ASCII) + "\n")
                    .toByteArray(StandardCharsets.US_ASCII)
                    .also {
                        if (it.size.toLong() > config.maxFileBytes) {
                            rejectedDrops.incrementAndGet()
                            return false
                        }
                    }
            }
        } catch (_: Exception) {
            rejectedDrops.incrementAndGet()
            return false
        }
        val entry = Entry(snapshot, encoded, priority(snapshot))
        synchronized(lock) {
            if (closed.get()) {
                rejectedDrops.incrementAndGet()
                return false
            }
            if (queue.size >= config.queueCapacity) {
                val lowerPriority = queue.indexOfFirst { it.priority < entry.priority }
                if (lowerPriority >= 0) {
                    removeAt(lowerPriority)
                    overflowDrops.incrementAndGet()
                } else {
                    overflowDrops.incrementAndGet()
                    return false
                }
            }
            queue.addLast(entry)
            lock.notifyAll()
        }
        return true
    }

    fun dropCounts(): DropCounts = DropCounts(
        overflow = overflowDrops.get(),
        rejected = rejectedDrops.get(),
        writeFailures = writeFailures.get()
    )

    private fun drain() {
        while (true) {
            val entry = synchronized(lock) {
                while (queue.isEmpty() && !closed.get()) lock.wait()
                if (queue.isEmpty() && closed.get()) return
                queue.removeFirst()
            }
            try {
                writeRecord(entry.encoded)
            } catch (_: Exception) {
                writeFailures.incrementAndGet()
            }
        }
    }

    @Throws(IOException::class)
    private fun writeRecord(bytes: ByteArray) {
        if (!directory.exists() && !directory.mkdirs()) throw IOException("sink directory unavailable")
        if (!directory.isDirectory) throw IOException("sink directory invalid")
        rotateIfNeeded(bytes.size.toLong())
        val active = File(directory, "${config.filePrefix}-0.log")
        onDiskWrite(active, bytes)
        enforceRetention()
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
        val now = System.currentTimeMillis()
        val files = ownedFiles().sortedByDescending { it.lastModified() }
        files.forEach { file ->
            if (now - file.lastModified() > config.maxAgeMs && !file.delete()) {
                throw IOException("retention delete failed")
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

    private fun priority(snapshot: SafeEventSnapshot): Int {
        val event = snapshot.event
        if (event.outcome == EventOutcome.UNKNOWN || event.severity == EventSeverity.CRITICAL) return 4
        if (event.eventType == EventType.EXECUTION_FAILED ||
            event.eventType == EventType.EXECUTION_COMPLETED ||
            event.severity == EventSeverity.ERROR) return 3
        if (event.severity == EventSeverity.WARNING) return 2
        return 1
    }

    private fun removeAt(index: Int) {
        val iterator = queue.iterator()
        var current = 0
        while (iterator.hasNext()) {
            iterator.next()
            if (current++ == index) {
                iterator.remove()
                return
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lock) { lock.notifyAll() }
        worker.join(1_000L)
    }

    companion object {
        private const val MAX_RECORD_BYTES = 32 * 1024
    }
}
