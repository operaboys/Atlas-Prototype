package org.atlas.prototype.infrastructure.persistence.migration

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

enum class MigrationFileType {
    REGULAR_FILE
}

data class FileFingerprint(
    val fileType: MigrationFileType,
    val length: Long,
    val sha256: String
)

enum class MigrationFileOpsFailureCode {
    INVALID_LAYOUT,
    PATH_OUTSIDE_ROOT,
    SYMLINK_NOT_ALLOWED,
    NOT_REGULAR_FILE,
    FILE_CHANGED_DURING_READ,
    IO_FAILURE
}

class MigrationFileOpsException(
    val code: MigrationFileOpsFailureCode,
    cause: Throwable? = null
) : IOException("Migration file inspection failed: $code", cause)

/**
 * Explicit, caller-supplied file map for one private migration directory.
 *
 * Every known artifact kind except UNKNOWN must have one direct-child path. The
 * inspector never discovers paths by guessing filenames and never creates them.
 */
data class MigrationFileLayout(
    val rootDirectory: File,
    val artifactPaths: Map<ArtifactKind, File>
)

/**
 * Read-only first slice of MigrationFileOps.
 *
 * This implementation inventories and fingerprints regular files only. Copy, sync,
 * rename, quarantine, and delete primitives are deliberately not implemented here.
 */
interface MigrationFileOps {
    fun inventory(layout: MigrationFileLayout): ArtifactInventory
    fun fingerprint(file: File): FileFingerprint
}

class FileSystemMigrationFileOps(
    private val allowedRoot: File
) : MigrationFileOps {

    override fun inventory(layout: MigrationFileLayout): ArtifactInventory {
        val root = validateRoot(layout.rootDirectory)
        requireSameRoot(root, allowedRoot)

        val expectedKinds = ArtifactKind.entries.filter { it != ArtifactKind.UNKNOWN }.toSet()
        if (layout.artifactPaths.keys != expectedKinds) {
            throw failure(MigrationFileOpsFailureCode.INVALID_LAYOUT)
        }

        val paths = layout.artifactPaths.mapValues { (_, file) ->
            validateDirectChild(root, file)
        }
        if (paths.values.map { it.fileName.toString() }.toSet().size != paths.size) {
            throw failure(MigrationFileOpsFailureCode.INVALID_LAYOUT)
        }

        val artifactStates = ArtifactKind.entries.associateWith { Presence.ABSENT }.toMutableMap()
        val fingerprints = linkedMapOf<ArtifactKind, FileFingerprint>()
        var hasUnknown = false

        paths.forEach { (kind, path) ->
            when (val state = inspectPresence(path)) {
                Presence.ABSENT -> artifactStates[kind] = Presence.ABSENT
                Presence.UNKNOWN -> {
                    artifactStates[kind] = Presence.UNKNOWN
                    hasUnknown = true
                }
                Presence.PRESENT -> {
                    try {
                        artifactStates[kind] = Presence.PRESENT
                        fingerprints[kind] = fingerprintValidated(path)
                    } catch (failure: MigrationFileOpsException) {
                        if (failure.code == MigrationFileOpsFailureCode.NOT_REGULAR_FILE ||
                            failure.code == MigrationFileOpsFailureCode.SYMLINK_NOT_ALLOWED
                        ) {
                            artifactStates[kind] = Presence.UNKNOWN
                            hasUnknown = true
                        } else {
                            throw failure
                        }
                    }
                }
            }
        }

        val expectedNames = paths.values.map { it.fileName.toString() }.toSet()
        val children = root.toFile().listFiles()
            ?: throw failure(MigrationFileOpsFailureCode.IO_FAILURE)
        if (children.any { it.name !in expectedNames }) {
            hasUnknown = true
        }

        artifactStates[ArtifactKind.UNKNOWN] =
            if (hasUnknown) Presence.PRESENT else Presence.ABSENT

        val sourceMainPath = paths.getValue(ArtifactKind.SOURCE_MAIN)
        val sourceKind = when (artifactStates.getValue(ArtifactKind.SOURCE_MAIN)) {
            Presence.ABSENT -> SourceKind.MISSING
            Presence.UNKNOWN -> SourceKind.UNKNOWN
            Presence.PRESENT -> {
                if (ArtifactKind.SOURCE_MAIN !in fingerprints) {
                    SourceKind.UNKNOWN
                } else {
                    classifySource(sourceMainPath)
                }
            }
        }

        return ArtifactInventory(
            sourceKind = sourceKind,
            keyMetadata = KeyMetadataStatus.UNKNOWN,
            artifacts = artifactStates,
            unknownArtifacts = hasUnknown,
            sourceFingerprintMatches = null,
            fileFingerprints = fingerprints
        )
    }

    override fun fingerprint(file: File): FileFingerprint {
        val root = validateRoot(allowedRoot)
        val path = validateDirectChild(root, file)
        return fingerprintValidated(path)
    }

    private fun validateRoot(directory: File): java.nio.file.Path {
        val path = directory.toPath().toAbsolutePath().normalize()
        if (Files.isSymbolicLink(path) ||
            !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
        ) {
            throw failure(MigrationFileOpsFailureCode.INVALID_LAYOUT)
        }
        return try {
            directory.canonicalFile.toPath()
        } catch (error: Exception) {
            throw failure(MigrationFileOpsFailureCode.IO_FAILURE, error)
        }
    }

    private fun requireSameRoot(
        suppliedRoot: java.nio.file.Path,
        configuredRoot: File
    ) {
        val configured = validateRoot(configuredRoot)
        if (suppliedRoot != configured) {
            throw failure(MigrationFileOpsFailureCode.INVALID_LAYOUT)
        }
    }

    private fun validateDirectChild(
        root: java.nio.file.Path,
        file: File
    ): java.nio.file.Path {
        val path = file.toPath().toAbsolutePath().normalize()
        if (path.parent != root.toAbsolutePath().normalize()) {
            throw failure(MigrationFileOpsFailureCode.PATH_OUTSIDE_ROOT)
        }
        if (Files.isSymbolicLink(path)) {
            // Keep the lexical path so inventory can report UNKNOWN without following it.
            return path
        }
        return try {
            val canonical = file.canonicalFile.toPath()
            if (canonical.parent != root) {
                throw failure(MigrationFileOpsFailureCode.PATH_OUTSIDE_ROOT)
            }
            canonical
        } catch (error: MigrationFileOpsException) {
            throw error
        } catch (error: Exception) {
            throw failure(MigrationFileOpsFailureCode.IO_FAILURE, error)
        }
    }

    private fun inspectPresence(path: java.nio.file.Path): Presence {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return Presence.ABSENT
        if (Files.isSymbolicLink(path)) return Presence.UNKNOWN
        return if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            Presence.PRESENT
        } else {
            Presence.UNKNOWN
        }
    }

    private fun fingerprintValidated(path: java.nio.file.Path): FileFingerprint {
        if (Files.isSymbolicLink(path)) {
            throw failure(MigrationFileOpsFailureCode.SYMLINK_NOT_ALLOWED)
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw failure(MigrationFileOpsFailureCode.NOT_REGULAR_FILE)
        }

        return try {
            val before = Files.readAttributes(
                path,
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS
            )
            val digest = MessageDigest.getInstance("SHA-256")
            val channel = FileChannel.open(
                path,
                StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS
            )
            val channelSize = channel.use { input ->
                val size = input.size()
                val buffer = ByteBuffer.allocate(HASH_BUFFER_SIZE)
                while (true) {
                    buffer.clear()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > 0) digest.update(buffer.array(), 0, count)
                }
                size
            }
            val after = Files.readAttributes(
                path,
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS
            )
            if (!after.isRegularFile ||
                before.size() != after.size() ||
                before.lastModifiedTime() != after.lastModifiedTime() ||
                (before.fileKey() != null && after.fileKey() != null &&
                    before.fileKey() != after.fileKey()) ||
                channelSize != after.size()
            ) {
                throw failure(MigrationFileOpsFailureCode.FILE_CHANGED_DURING_READ)
            }

            FileFingerprint(
                fileType = MigrationFileType.REGULAR_FILE,
                length = after.size(),
                sha256 = digest.digest().toLowerHex()
            )
        } catch (error: MigrationFileOpsException) {
            throw error
        } catch (error: Exception) {
            throw failure(MigrationFileOpsFailureCode.IO_FAILURE, error)
        }
    }

    private fun classifySource(path: java.nio.file.Path): SourceKind {
        return try {
            val header = ByteArray(SQLITE_HEADER.size)
            val channel = FileChannel.open(
                path,
                StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS
            )
            val count = channel.use { input ->
                var offset = 0
                while (offset < header.size) {
                    val buffer = ByteBuffer.wrap(header, offset, header.size - offset)
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read > 0) offset += read
                }
                offset
            }
            if (count == SQLITE_HEADER.size && header.contentEquals(SQLITE_HEADER)) {
                SourceKind.SUPPORTED_PLAINTEXT
            } else {
                SourceKind.ENCRYPTED_OR_UNRECOGNIZED
            }
        } catch (_: Exception) {
            SourceKind.UNKNOWN
        }
    }

    private fun ByteArray.toLowerHex(): String {
        val digits = "0123456789abcdef"
        val result = StringBuilder(size * 2)
        for (byte in this) {
            val value = byte.toInt() and 0xff
            result.append(digits[value ushr 4])
            result.append(digits[value and 0x0f])
        }
        return result.toString()
    }

    private fun failure(
        code: MigrationFileOpsFailureCode,
        cause: Throwable? = null
    ) = MigrationFileOpsException(code, cause)

    private companion object {
        const val HASH_BUFFER_SIZE = 64 * 1024
        val SQLITE_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
    }
}
