package org.atlas.prototype.infrastructure.persistence.migration

import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.StandardOpenOption
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.Base64

/**
 * Filesystem boundary for the durable snapshot manifest. Implementations must not follow links
 * for existence/type checks and must provide same-directory atomic rename plus directory fsync.
 */
interface SnapshotManifestFileOps {
    fun existsNoFollow(file: File): Boolean
    fun isSymbolicLink(file: File): Boolean
    fun isRegularFileNoFollow(file: File): Boolean
    fun listFiles(directory: File): List<File>
    fun createTempFile(directory: File, prefix: String): File
    fun write(file: File, bytes: ByteArray)
    fun syncFile(file: File)
    fun rename(source: File, target: File)
    fun syncDirectory(directory: File)
    fun read(file: File): ByteArray
}

/** Android implementation of temp-write -> file fsync -> atomic rename -> directory fsync. */
class AndroidSnapshotManifestFileOps : SnapshotManifestFileOps {
    override fun existsNoFollow(file: File): Boolean =
        Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    override fun isSymbolicLink(file: File): Boolean = Files.isSymbolicLink(file.toPath())

    override fun isRegularFileNoFollow(file: File): Boolean =
        Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    override fun listFiles(directory: File): List<File> =
        directory.listFiles()?.toList() ?: throw IllegalStateException("Snapshot directory unreadable")

    override fun createTempFile(directory: File, prefix: String): File =
        File.createTempFile(prefix, ".tmp", directory)

    override fun write(file: File, bytes: ByteArray) {
        FileOutputStream(file, false).use { output ->
            output.write(bytes)
            output.flush()
        }
    }

    override fun syncFile(file: File) {
        FileOutputStream(file, true).use { it.fd.sync() }
    }

    override fun rename(source: File, target: File) {
        require(source.canonicalFile.parentFile == target.canonicalFile.parentFile) {
            "Snapshot manifest rename must remain in one directory"
        }
        Os.rename(source.absolutePath, target.absolutePath)
    }

    override fun syncDirectory(directory: File) {
        val descriptor = Os.open(directory.absolutePath, OsConstants.O_RDONLY, 0)
        try {
            Os.fsync(descriptor)
        } finally {
            Os.close(descriptor)
        }
    }

    override fun read(file: File): ByteArray {
        FileChannel.open(
            file.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS
        ).use { channel ->
            val size = channel.size()
            if (size !in 1..DurableSnapshotManifestStore.MAX_MANIFEST_BYTES.toLong()) {
                throw IllegalStateException("Snapshot manifest size invalid")
            }
            val buffer = ByteBuffer.allocate(size.toInt())
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) <= 0) {
                    throw IllegalStateException("Snapshot manifest truncated")
                }
            }
            return buffer.array()
        }
    }
}

/**
 * Persists and reloads the snapshot's exact artifact inventory. The caller supplies the durable
 * journal fingerprint on reload; a missing, malformed, ambiguous, or mismatched manifest fails
 * closed. No cleanup/delete operation is exposed.
 */
class DurableSnapshotManifestStore(
    private val fileOps: SnapshotManifestFileOps,
    private val artifactFileOps: SnapshotFileOps
) {
    fun persist(directory: File, manifest: SnapshotManifest) {
        validateDirectory(directory)
        validateManifest(manifest)
        val target = File(directory, FILE_NAME)
        if (fileOps.existsNoFollow(target)) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.DESTINATION_ALREADY_EXISTS)
        }

        val payload = encode(manifest)
        val temporary = fileOps.createTempFile(directory, ".atlas-manifest-")
        if (fileOps.isSymbolicLink(temporary) ||
            temporary.canonicalFile.parentFile != directory.canonicalFile
        ) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED)
        }
        fileOps.write(temporary, payload)
        fileOps.syncFile(temporary)
        // Snapshot directories are exclusively created and owned by this capture run.
        if (fileOps.existsNoFollow(target)) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.DESTINATION_ALREADY_EXISTS)
        }
        fileOps.rename(temporary, target)
        fileOps.syncDirectory(directory)
    }

    fun load(directory: File, expectedFingerprint: String): SnapshotManifest {
        validateDirectory(directory)
        if (!FINGERPRINT_PATTERN.matches(expectedFingerprint)) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED)
        }
        val manifestFile = File(directory, FILE_NAME)
        if (fileOps.isSymbolicLink(manifestFile) ||
            !fileOps.isRegularFileNoFollow(manifestFile)
        ) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED)
        }

        val manifest = try {
            decode(fileOps.read(manifestFile))
        } catch (failure: Exception) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED, failure)
        }
        validateManifest(manifest)
        if (manifest.fingerprint != expectedFingerprint) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED)
        }

        val expectedNames = manifest.artifacts.map { it.fileName }.toSet() + FILE_NAME
        val actualNames = fileOps.listFiles(directory).map { it.name }.toSet()
        if (actualNames != expectedNames) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED)
        }

        manifest.artifacts.forEach { artifact ->
            val file = File(directory, artifact.fileName)
            if (fileOps.isSymbolicLink(file) ||
                !artifactFileOps.isRegularFileNoFollow(file)
            ) {
                throw SourceSnapshotException(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED)
            }
            val actual = artifactFileOps.fingerprint(file)
            if (actual.length != artifact.length || actual.sha256 != artifact.sha256) {
                throw SourceSnapshotException(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED)
            }
        }
        return manifest
    }

    private fun validateDirectory(directory: File) {
        if (fileOps.isSymbolicLink(directory) || !directory.isDirectory) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.INVALID_SOURCE_LAYOUT)
        }
    }

    private fun validateManifest(manifest: SnapshotManifest) {
        if (manifest.formatVersion != FORMAT_VERSION ||
            !RUN_ID_PATTERN.matches(manifest.runId) ||
            manifest.artifacts.isEmpty() ||
            manifest.artifacts.size > MAX_ARTIFACTS ||
            manifest.artifacts != manifest.artifacts.sortedBy { it.fileName } ||
            manifest.artifacts.map { it.fileName }.distinct().size != manifest.artifacts.size ||
            manifest.artifacts.any {
                !ARTIFACT_NAME_PATTERN.matches(it.fileName) ||
                    it.fileName == FILE_NAME || it.length < 0 ||
                    !FINGERPRINT_PATTERN.matches(it.sha256)
            } ||
            (manifest.artifacts.size == 2 &&
                manifest.artifacts[1].fileName != manifest.artifacts[0].fileName + "-wal" &&
                manifest.artifacts[1].fileName != manifest.artifacts[0].fileName + "-journal") ||
            !FINGERPRINT_PATTERN.matches(manifest.fingerprint) ||
            fingerprint(manifest.artifacts) != manifest.fingerprint
        ) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED)
        }
    }

    private fun encode(manifest: SnapshotManifest): ByteArray {
        val text = buildString {
            append(HEADER).append('\n')
            append("formatVersion=").append(manifest.formatVersion).append('\n')
            append("runId=").append(encodeText(manifest.runId)).append('\n')
            append("artifactCount=").append(manifest.artifacts.size).append('\n')
            manifest.artifacts.forEach { artifact ->
                append("artifact=")
                    .append(encodeText(artifact.fileName)).append(',')
                    .append(artifact.length).append(',')
                    .append(artifact.sha256).append('\n')
            }
            append("fingerprint=").append(manifest.fingerprint).append('\n')
        }
        return text.toByteArray(StandardCharsets.UTF_8).also {
            if (it.size > MAX_MANIFEST_BYTES) {
                throw SourceSnapshotException(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED)
            }
        }
    }

    private fun decode(bytes: ByteArray): SnapshotManifest {
        if (bytes.isEmpty() || bytes.size > MAX_MANIFEST_BYTES) {
            throw IllegalArgumentException("Manifest size invalid")
        }
        val text = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
        if (!text.endsWith('\n')) throw IllegalArgumentException("Manifest terminator missing")
        val lines = text.dropLast(1).split('\n')
        if (lines.size < 5 || lines.first() != HEADER) throw IllegalArgumentException("Manifest header invalid")
        var index = 1
        fun field(name: String): String {
            val line = lines.getOrNull(index++) ?: throw IllegalArgumentException("Manifest field missing")
            val prefix = "$name="
            if (!line.startsWith(prefix)) throw IllegalArgumentException("Manifest field order invalid")
            return line.removePrefix(prefix)
        }
        val version = field("formatVersion").toInt()
        val runId = decodeText(field("runId"))
        val count = field("artifactCount").toInt()
        if (count !in 1..MAX_ARTIFACTS || lines.size != count + 5) {
            throw IllegalArgumentException("Manifest artifact count invalid")
        }
        val artifacts = (0 until count).map {
            val parts = field("artifact").split(',')
            if (parts.size != 3) throw IllegalArgumentException("Manifest artifact malformed")
            SnapshotArtifact(decodeText(parts[0]), parts[1].toLong(), parts[2])
        }
        val fingerprint = field("fingerprint")
        if (index != lines.size) throw IllegalArgumentException("Unexpected manifest fields")
        return SnapshotManifest(version, runId, artifacts, fingerprint)
    }

    private fun fingerprint(artifacts: List<SnapshotArtifact>): String {
        val canonical = artifacts.sortedBy { it.fileName }.joinToString("\n") {
            "${it.fileName}\u0000${it.length}\u0000${it.sha256}"
        }.toByteArray(StandardCharsets.UTF_8)
        return MessageDigest.getInstance("SHA-256").digest(canonical).toLowerHex()
    }

    private fun encodeText(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(StandardCharsets.UTF_8))

    private fun decodeText(value: String): String =
        String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8)

    private fun ByteArray.toLowerHex(): String {
        val digits = "0123456789abcdef"
        return buildString(size * 2) {
            for (byte in this@toLowerHex) {
                val value = byte.toInt() and 0xff
                append(digits[value ushr 4])
                append(digits[value and 0x0f])
            }
        }
    }

    companion object {
        const val FILE_NAME = ".atlas-snapshot-manifest"
        const val MAX_MANIFEST_BYTES = 16 * 1024
        private const val FORMAT_VERSION = 1
        private const val MAX_ARTIFACTS = 2
        private const val HEADER = "ATLAS-SNAPSHOT-MANIFEST"
        private val RUN_ID_PATTERN = Regex("^[A-Za-z0-9._-]{1,80}$")
        private val ARTIFACT_NAME_PATTERN = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
        private val FINGERPRINT_PATTERN = Regex("^[0-9a-f]{64}$")
    }
}
