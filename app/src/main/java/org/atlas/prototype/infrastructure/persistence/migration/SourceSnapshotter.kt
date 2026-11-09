package org.atlas.prototype.infrastructure.persistence.migration

import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

enum class SourceSnapshotFailureCode {
    INVALID_SOURCE_LAYOUT,
    SOURCE_MISSING,
    SOURCE_NOT_REGULAR,
    UNSUPPORTED_SIDECARS,
    UNKNOWN_SIDECAR,
    DESTINATION_ALREADY_EXISTS,
    SOURCE_CHANGED_DURING_CAPTURE,
    SNAPSHOT_VERIFICATION_FAILED,
    IO_FAILURE
}

class SourceSnapshotException(
    val code: SourceSnapshotFailureCode,
    cause: Throwable? = null
) : IOException("Source snapshot operation failed: $code", cause)

/** All paths are explicit; WAL, rollback journal, and SHM are not inferred by the snapshotter. */
data class SourceDatabaseSet(
    val sourceDirectory: File,
    val mainDatabase: File,
    val walFile: File,
    val rollbackJournalFile: File,
    val sharedMemoryFile: File
)

data class SnapshotArtifact(
    val fileName: String,
    val length: Long,
    val sha256: String
)

data class SnapshotManifest(
    val formatVersion: Int,
    val runId: String,
    val artifacts: List<SnapshotArtifact>,
    val fingerprint: String
)

data class VerifiedSnapshot(
    val directory: File,
    val manifest: SnapshotManifest
)

data class WorkingSnapshot(
    val directory: File,
    val mainDatabase: File,
    val sidecarFiles: List<File>,
    val manifest: SnapshotManifest
)

/** Narrow injectable filesystem boundary. No delete, rename, or overwrite operation is exposed. */
interface SnapshotFileOps {
    fun existsNoFollow(file: File): Boolean
    fun isRegularFileNoFollow(file: File): Boolean
    fun isSymbolicLink(file: File): Boolean
    fun listFiles(directory: File): List<File>
    fun createDirectory(directory: File)
    fun copyAndSync(source: File, target: File)
    fun fingerprint(file: File): FileFingerprint
    fun syncDirectory(directory: File)
}

class AndroidSnapshotFileOps : SnapshotFileOps {
    override fun existsNoFollow(file: File): Boolean =
        Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    override fun isRegularFileNoFollow(file: File): Boolean =
        Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    override fun isSymbolicLink(file: File): Boolean =
        Files.isSymbolicLink(file.toPath())

    override fun listFiles(directory: File): List<File> =
        directory.listFiles()?.toList()
            ?: throw SourceSnapshotException(SourceSnapshotFailureCode.IO_FAILURE)

    override fun createDirectory(directory: File) {
        if (!directory.mkdir()) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.IO_FAILURE)
        }
    }

    override fun copyAndSync(source: File, target: File) {
        if (existsNoFollow(target)) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.DESTINATION_ALREADY_EXISTS)
        }
        try {
            FileChannel.open(
                source.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS
            ).use { input ->
                FileChannel.open(
                    target.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS
                ).use { output ->
                    val buffer = ByteBuffer.allocate(COPY_BUFFER_SIZE)
                    while (true) {
                        buffer.clear()
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        buffer.flip()
                        while (buffer.hasRemaining()) output.write(buffer)
                    }
                    output.force(true)
                }
            }
        } catch (failure: SourceSnapshotException) {
            throw failure
        } catch (failure: Exception) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.IO_FAILURE, failure)
        }
    }

    override fun fingerprint(file: File): FileFingerprint {
        if (isSymbolicLink(file)) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.SOURCE_NOT_REGULAR)
        }
        if (!isRegularFileNoFollow(file)) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.SOURCE_NOT_REGULAR)
        }
        try {
            val before = Files.readAttributes(
                file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
            )
            val digest = MessageDigest.getInstance("SHA-256")
            val channel = FileChannel.open(
                file.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS
            )
            val channelSize = channel.use { input ->
                val buffer = ByteBuffer.allocate(COPY_BUFFER_SIZE)
                while (true) {
                    buffer.clear()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > 0) digest.update(buffer.array(), 0, count)
                }
                input.size()
            }
            val after = Files.readAttributes(
                file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
            )
            if (!after.isRegularFile ||
                before.size() != after.size() ||
                before.lastModifiedTime() != after.lastModifiedTime() ||
                (before.fileKey() != null && after.fileKey() != null &&
                    before.fileKey() != after.fileKey()) ||
                channelSize != after.size()
            ) {
                throw SourceSnapshotException(SourceSnapshotFailureCode.SOURCE_CHANGED_DURING_CAPTURE)
            }
            return FileFingerprint(
                MigrationFileType.REGULAR_FILE,
                after.size(),
                digest.digest().toLowerHex()
            )
        } catch (failure: SourceSnapshotException) {
            throw failure
        } catch (failure: Exception) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.IO_FAILURE, failure)
        }
    }

    override fun syncDirectory(directory: File) {
        val descriptor = try {
            Os.open(directory.absolutePath, OsConstants.O_RDONLY, 0)
        } catch (failure: Exception) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.IO_FAILURE, failure)
        }
        try {
            Os.fsync(descriptor)
        } catch (failure: Exception) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.IO_FAILURE, failure)
        } finally {
            Os.close(descriptor)
        }
    }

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

    private companion object {
        const val COPY_BUFFER_SIZE = 64 * 1024
    }
}

interface SourceSnapshotter {
    fun capture(
        source: SourceDatabaseSet,
        runId: String,
        quiescence: SourceQuiescenceLease
    ): VerifiedSnapshot

    fun createWorkingCopy(snapshot: VerifiedSnapshot, runId: String): WorkingSnapshot
}

/**
 * Captures the main DB plus at most one authoritative sidecar into an immutable-by-contract
 * recovery directory, then creates a separate disposable working copy on request.
 *
 * The caller must hold the migration lock as well as the quiescence lease. This class does not
 * open SQLite, checkpoint WAL, mutate the live source, or remove partial output on failure.
 */
class FileSystemSourceSnapshotter(
    private val snapshotParentDirectory: File,
    private val workingCopyParentDirectory: File,
    private val fileOps: SnapshotFileOps,
    private val manifestStore: DurableSnapshotManifestStore =
        DurableSnapshotManifestStore(AndroidSnapshotManifestFileOps(), fileOps)
) : SourceSnapshotter {

    @Suppress("UNUSED_PARAMETER")
    override fun capture(
        source: SourceDatabaseSet,
        runId: String,
        quiescence: SourceQuiescenceLease
    ): VerifiedSnapshot {
        requireValidRunId(runId)
        validateParent(snapshotParentDirectory)
        validateSourceLayout(source)

        // The caller retains ownership of the required quiescence lease for this whole call.

        val sourceFiles = inventorySourceFiles(source)
        val before = fingerprintSet(sourceFiles)
        val destination = File(snapshotParentDirectory, "snapshot-$runId")
        if (fileOps.existsNoFollow(destination)) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.DESTINATION_ALREADY_EXISTS)
        }

        fileOps.createDirectory(destination)
        fileOps.syncDirectory(snapshotParentDirectory)

        val copied = mutableListOf<SnapshotArtifact>()
        sourceFiles.forEach { (name, file) ->
            val target = File(destination, name)
            fileOps.copyAndSync(file, target)
            val targetFingerprint = fileOps.fingerprint(target)
            val sourceFingerprint = before.getValue(name)
            if (targetFingerprint != sourceFingerprint) {
                throw SourceSnapshotException(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED)
            }
            copied += SnapshotArtifact(name, targetFingerprint.length, targetFingerprint.sha256)
        }
        fileOps.syncDirectory(destination)

        val afterFiles = inventorySourceFiles(source)
        val after = fingerprintSet(afterFiles)
        if (before != after || sourceFiles.map { it.first }.toSet() != afterFiles.map { it.first }.toSet()) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.SOURCE_CHANGED_DURING_CAPTURE)
        }

        val manifest = createManifest(runId, copied)
        val reread = copied.map { artifact ->
            val fingerprint = fileOps.fingerprint(File(destination, artifact.fileName))
            SnapshotArtifact(artifact.fileName, fingerprint.length, fingerprint.sha256)
        }
        if (reread != manifest.artifacts) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED)
        }
        manifestStore.persist(destination, manifest)
        return VerifiedSnapshot(destination.canonicalFile, manifest)
    }

    /** Reloads a snapshot and binds its directory and manifest to the durable journal identity. */
    fun loadVerifiedSnapshot(
        directory: File,
        expectedRunId: String,
        expectedManifestFingerprint: String
    ): VerifiedSnapshot {
        validateParent(snapshotParentDirectory)
        if (!RUN_ID_PATTERN.matches(expectedRunId) ||
            fileOps.isSymbolicLink(directory) ||
            !directory.isDirectory ||
            directory.name != "snapshot-$expectedRunId" ||
            directory.parentFile?.canonicalFile != snapshotParentDirectory.canonicalFile
        ) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED)
        }

        // Reject paths outside the owned snapshot root before opening or hashing manifest data.
        val manifest = manifestStore.load(directory, expectedManifestFingerprint)
        if (manifest.runId != expectedRunId) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED)
        }
        val snapshot = VerifiedSnapshot(directory.canonicalFile, manifest)
        validateSnapshot(snapshot)
        return snapshot
    }

    override fun createWorkingCopy(snapshot: VerifiedSnapshot, runId: String): WorkingSnapshot {
        requireValidRunId(runId)
        validateParent(workingCopyParentDirectory)
        validateSnapshot(snapshot)

        val destination = File(workingCopyParentDirectory, "working-$runId")
        if (fileOps.existsNoFollow(destination)) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.DESTINATION_ALREADY_EXISTS)
        }
        fileOps.createDirectory(destination)
        fileOps.syncDirectory(workingCopyParentDirectory)

        snapshot.manifest.artifacts.forEach { artifact ->
            val source = File(snapshot.directory, artifact.fileName)
            val actual = fileOps.fingerprint(source)
            if (actual.length != artifact.length || actual.sha256 != artifact.sha256) {
                throw SourceSnapshotException(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED)
            }
            fileOps.copyAndSync(source, File(destination, artifact.fileName))
        }
        fileOps.syncDirectory(destination)
        validateSnapshot(snapshot)

        val copiedManifest = snapshot.manifest.artifacts.map { artifact ->
            val fingerprint = fileOps.fingerprint(File(destination, artifact.fileName))
            SnapshotArtifact(artifact.fileName, fingerprint.length, fingerprint.sha256)
        }
        if (copiedManifest != snapshot.manifest.artifacts) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED)
        }

        val main = File(destination, snapshot.manifest.artifacts.first().fileName)
        val sidecars = snapshot.manifest.artifacts.drop(1).map { File(destination, it.fileName) }
        return WorkingSnapshot(destination.canonicalFile, main, sidecars, snapshot.manifest)
    }

    private fun validateSourceLayout(source: SourceDatabaseSet) {
        if (fileOps.isSymbolicLink(source.sourceDirectory) ||
            !source.sourceDirectory.isDirectory
        ) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.INVALID_SOURCE_LAYOUT)
        }

        // Reject explicit sidecar symlinks before canonical paths resolve their targets.
        if (fileOps.isSymbolicLink(source.walFile) ||
            fileOps.isSymbolicLink(source.rollbackJournalFile) ||
            fileOps.isSymbolicLink(source.sharedMemoryFile)
        ) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.SOURCE_NOT_REGULAR)
        }

        val directory = source.sourceDirectory.canonicalFile
        if (source.mainDatabase.canonicalFile.parentFile != directory ||
            source.walFile.canonicalFile.parentFile != directory ||
            source.rollbackJournalFile.canonicalFile.parentFile != directory ||
            source.sharedMemoryFile.canonicalFile.parentFile != directory ||
            source.walFile.name != source.mainDatabase.name + "-wal" ||
            source.rollbackJournalFile.name != source.mainDatabase.name + "-journal" ||
            source.sharedMemoryFile.name != source.mainDatabase.name + "-shm"
        ) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.INVALID_SOURCE_LAYOUT)
        }
    }

    private fun inventorySourceFiles(source: SourceDatabaseSet): List<Pair<String, File>> {
        if (fileOps.isSymbolicLink(source.mainDatabase) ||
            !fileOps.existsNoFollow(source.mainDatabase) ||
            !fileOps.isRegularFileNoFollow(source.mainDatabase)
        ) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.SOURCE_MISSING)
        }

        val walPresent = fileOps.existsNoFollow(source.walFile)
        val journalPresent = fileOps.existsNoFollow(source.rollbackJournalFile)
        if (walPresent && journalPresent) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.UNSUPPORTED_SIDECARS)
        }

        val known = setOf(
            source.mainDatabase.name,
            source.walFile.name,
            source.rollbackJournalFile.name,
            source.sharedMemoryFile.name
        )
        val unknownSidecar = fileOps.listFiles(source.sourceDirectory).any {
            it.name.startsWith(source.mainDatabase.name + "-") && it.name !in known
        }
        if (unknownSidecar) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.UNKNOWN_SIDECAR)
        }

        val result = mutableListOf(source.mainDatabase.name to source.mainDatabase)
        if (walPresent) result += source.walFile.name to source.walFile
        if (journalPresent) result += source.rollbackJournalFile.name to source.rollbackJournalFile
        result.forEach { (_, file) ->
            if (fileOps.isSymbolicLink(file) || !fileOps.isRegularFileNoFollow(file)) {
                throw SourceSnapshotException(SourceSnapshotFailureCode.SOURCE_NOT_REGULAR)
            }
        }
        // SHM is intentionally coordination state and is never copied.
        if (fileOps.existsNoFollow(source.sharedMemoryFile) &&
            (fileOps.isSymbolicLink(source.sharedMemoryFile) ||
                !fileOps.isRegularFileNoFollow(source.sharedMemoryFile))
        ) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.SOURCE_NOT_REGULAR)
        }
        return result
    }

    private fun fingerprintSet(files: List<Pair<String, File>>): Map<String, FileFingerprint> =
        files.associate { (name, file) -> name to fileOps.fingerprint(file) }

    private fun validateSnapshot(snapshot: VerifiedSnapshot) {
        // Establish ownership before reading or hashing any caller-supplied snapshot content.
        validateParent(snapshotParentDirectory)
        if (fileOps.isSymbolicLink(snapshot.directory) ||
            !snapshot.directory.isDirectory ||
            snapshot.directory.name != "snapshot-" + snapshot.manifest.runId ||
            snapshot.directory.parentFile?.canonicalFile != snapshotParentDirectory.canonicalFile ||
            !RUN_ID_PATTERN.matches(snapshot.manifest.runId)
        ) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED)
        }

        val persistedManifest = manifestStore.load(snapshot.directory, snapshot.manifest.fingerprint)
        if (persistedManifest != snapshot.manifest ||
            snapshot.manifest.formatVersion != MANIFEST_FORMAT_VERSION ||
            !RUN_ID_PATTERN.matches(snapshot.manifest.runId) ||
            snapshot.manifest.artifacts.isEmpty() ||
            snapshot.manifest.artifacts.map { it.fileName }.distinct().size != snapshot.manifest.artifacts.size ||
            fileOps.listFiles(snapshot.directory).map { it.name }.toSet() !=
                snapshot.manifest.artifacts.map { it.fileName }.toSet() +
                DurableSnapshotManifestStore.FILE_NAME
        ) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED)
        }
        val current = snapshot.manifest.artifacts.map { artifact ->
            val file = File(snapshot.directory, artifact.fileName)
            if (file.parentFile?.canonicalFile != snapshot.directory.canonicalFile ||
                fileOps.isSymbolicLink(file)
            ) throw SourceSnapshotException(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED)
            val fingerprint = fileOps.fingerprint(file)
            SnapshotArtifact(artifact.fileName, fingerprint.length, fingerprint.sha256)
        }
        if (current != snapshot.manifest.artifacts ||
            createManifest(snapshot.manifest.runId, current).fingerprint != snapshot.manifest.fingerprint
        ) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED)
        }
    }

    private fun createManifest(runId: String, artifacts: List<SnapshotArtifact>): SnapshotManifest {
        val ordered = artifacts.sortedBy { it.fileName }
        val canonical = ordered.joinToString("\n") {
            "${it.fileName}\u0000${it.length}\u0000${it.sha256}"
        }.toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return SnapshotManifest(MANIFEST_FORMAT_VERSION, runId, ordered, digest)
    }

    private fun validateParent(parent: File) {
        if (fileOps.isSymbolicLink(parent) || !parent.isDirectory) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.INVALID_SOURCE_LAYOUT)
        }
    }

    private fun requireValidRunId(runId: String) {
        if (!RUN_ID_PATTERN.matches(runId)) {
            throw SourceSnapshotException(SourceSnapshotFailureCode.INVALID_SOURCE_LAYOUT)
        }
    }

    private companion object {
        const val MANIFEST_FORMAT_VERSION = 1
        val RUN_ID_PATTERN = Regex("^[A-Za-z0-9._-]{1,80}$")
    }
}
