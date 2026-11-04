package org.atlas.prototype.infrastructure.persistence.migration

import net.zetetic.database.sqlcipher.SQLiteDatabase
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

data class EncryptedTempTarget(val file: File)

data class DatabaseMetadataInventory(
    val pageSize: Int,
    val encoding: String,
    val autoVacuum: Int,
    val journalMode: String,
    val userVersion: Int,
    val applicationId: Int
)

data class ExportArtifact(
    val file: File,
    val fingerprint: FileFingerprint,
    val metadata: DatabaseMetadataInventory
)

enum class SqlCipherExportFailureCode {
    INVALID_WORKING_SNAPSHOT,
    INVALID_TARGET_LAYOUT,
    TARGET_ALREADY_EXISTS,
    TARGET_CREATE_FAILED,
    SOURCE_OPEN_FAILED,
    SOURCE_METADATA_FAILED,
    SOURCE_INTEGRITY_FAILED,
    ATTACH_FAILED,
    EXPORT_QUERY_FAILED,
    EXPORT_RESULT_MISSING,
    EXPORT_CURSOR_CLOSE_FAILED,
    DETACH_FAILED,
    SOURCE_CLOSE_FAILED,
    TARGET_OPEN_FAILED,
    TARGET_METADATA_RESTORE_FAILED,
    TARGET_INTEGRITY_FAILED,
    METADATA_MISMATCH,
    TARGET_CLOSE_FAILED,
    OUTPUT_SIDECARS_PRESENT,
    OUTPUT_FINGERPRINT_FAILED
}

class SqlCipherExportException(
    val code: SqlCipherExportFailureCode,
    cause: Throwable? = null
) : IOException("SQLCipher export failed: $code", cause)

interface SqlCipherExportCursor : AutoCloseable {
    fun moveToFirst(): Boolean
}

interface SqlCipherExportConnection : AutoCloseable {
    fun readMetadata(): DatabaseMetadataInventory
    fun verifyIntegrity()
    fun attachEncrypted(targetPath: String, passphrase: ByteArray)
    fun queryExport(): SqlCipherExportCursor
    fun detachEncrypted()
    fun restoreMetadata(metadata: DatabaseMetadataInventory)
}

interface SqlCipherExportDriver {
    fun openPlaintext(path: String): SqlCipherExportConnection
    fun openEncrypted(path: String, passphrase: ByteArray): SqlCipherExportConnection
}

interface SqlCipherExportFileOps {
    fun existsNoFollow(file: File): Boolean
    fun isRegularFileNoFollow(file: File): Boolean
    fun isSymbolicLink(file: File): Boolean
    fun listChildren(directory: File): List<File>
    fun createNewFile(file: File): Boolean
    fun fingerprint(file: File): FileFingerprint
}

class AndroidSqlCipherExportFileOps : SqlCipherExportFileOps {
    override fun existsNoFollow(file: File): Boolean =
        Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    override fun isRegularFileNoFollow(file: File): Boolean =
        Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    override fun isSymbolicLink(file: File): Boolean =
        Files.isSymbolicLink(file.toPath())

    override fun listChildren(directory: File): List<File> =
        directory.listFiles()?.toList()
            ?: throw IOException("Unable to inspect target directory.")

    override fun createNewFile(file: File): Boolean = file.createNewFile()

    override fun fingerprint(file: File): FileFingerprint {
        if (isSymbolicLink(file) || !isRegularFileNoFollow(file)) {
            throw IOException("Output is not a regular file.")
        }
        val before = Files.readAttributes(
            file.toPath(),
            java.nio.file.attribute.BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS
        )
        val digest = MessageDigest.getInstance("SHA-256")
        val length = FileInputStream(file).use { input ->
            val buffer = ByteArray(HASH_BUFFER_SIZE)
            var total = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                digest.update(buffer, 0, count)
                total += count
            }
            total
        }
        val after = Files.readAttributes(
            file.toPath(),
            java.nio.file.attribute.BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS
        )
        if (!after.isRegularFile ||
            before.size() != after.size() ||
            before.lastModifiedTime() != after.lastModifiedTime() ||
            length != after.size()
        ) {
            throw IOException("Output changed while fingerprinting.")
        }
        return FileFingerprint(
            MigrationFileType.REGULAR_FILE,
            length,
            digest.digest().toLowerHex()
        )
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
        const val HASH_BUFFER_SIZE = 64 * 1024
    }
}

/**
 * Exports only a validated disposable WorkingSnapshot. The caller must have completed
 * recovery/inspection and closed all writers to that working copy before invoking export.
 *
 * This adapter never deletes partial output, never owns/closes the passphrase lease, and
 * has no authority to promote an output or access Atlas's active database.
 */
class SqlCipherExportAdapter(
    private val driver: SqlCipherExportDriver = AndroidSqlCipherExportDriver(),
    private val fileOps: SqlCipherExportFileOps = AndroidSqlCipherExportFileOps()
) {
    fun export(
        source: WorkingSnapshot,
        encryptedTarget: EncryptedTempTarget,
        passphrase: MigrationPassphraseLease
    ): ExportArtifact {
        validateWorkingSnapshot(source)
        val target = validateTarget(encryptedTarget.file)
        try {
            if (!fileOps.createNewFile(target)) {
                throw failure(SqlCipherExportFailureCode.TARGET_ALREADY_EXISTS)
            }
        } catch (error: SqlCipherExportException) {
            throw error
        } catch (error: Exception) {
            throw failure(SqlCipherExportFailureCode.TARGET_CREATE_FAILED, error)
        }

        val key = try {
            passphrase.bytes
        } catch (error: Exception) {
            throw failure(SqlCipherExportFailureCode.ATTACH_FAILED, error)
        }

        val sourceDb = try {
            driver.openPlaintext(source.mainDatabase.absolutePath)
        } catch (error: Exception) {
            throw failure(SqlCipherExportFailureCode.SOURCE_OPEN_FAILED, error)
        }

        var metadata: DatabaseMetadataInventory? = null
        var attached = false
        var sourceFailure: SqlCipherExportException? = null
        try {
            metadata = stage(SqlCipherExportFailureCode.SOURCE_METADATA_FAILED) {
                sourceDb.readMetadata()
            }
            stage(SqlCipherExportFailureCode.SOURCE_INTEGRITY_FAILED) {
                sourceDb.verifyIntegrity()
            }
            stage(SqlCipherExportFailureCode.ATTACH_FAILED) {
                sourceDb.attachEncrypted(target.absolutePath, key)
                attached = true
            }

            val cursor = stage(SqlCipherExportFailureCode.EXPORT_QUERY_FAILED) {
                sourceDb.queryExport()
            }
            try {
                val hasRow = stage(SqlCipherExportFailureCode.EXPORT_QUERY_FAILED) {
                    cursor.moveToFirst()
                }
                if (!hasRow) throw failure(SqlCipherExportFailureCode.EXPORT_RESULT_MISSING)
            } finally {
                stage(SqlCipherExportFailureCode.EXPORT_CURSOR_CLOSE_FAILED) {
                    cursor.close()
                }
            }
        } catch (error: SqlCipherExportException) {
            sourceFailure = error
        } catch (error: Exception) {
            sourceFailure = failure(SqlCipherExportFailureCode.EXPORT_QUERY_FAILED, error)
        } finally {
            if (attached) {
                try {
                    stage(SqlCipherExportFailureCode.DETACH_FAILED) {
                        sourceDb.detachEncrypted()
                    }
                } catch (error: SqlCipherExportException) {
                    sourceFailure = error
                }
            }
            try {
                stage(SqlCipherExportFailureCode.SOURCE_CLOSE_FAILED) {
                    sourceDb.close()
                }
            } catch (error: SqlCipherExportException) {
                sourceFailure = error
            }
        }
        sourceFailure?.let { throw it }

        val sourceMetadata = metadata
            ?: throw failure(SqlCipherExportFailureCode.SOURCE_METADATA_FAILED)

        val targetDb = try {
            driver.openEncrypted(target.absolutePath, key)
        } catch (error: Exception) {
            throw failure(SqlCipherExportFailureCode.TARGET_OPEN_FAILED, error)
        }

        var targetFailure: SqlCipherExportException? = null
        var targetMetadata: DatabaseMetadataInventory? = null
        try {
            stage(SqlCipherExportFailureCode.TARGET_METADATA_RESTORE_FAILED) {
                targetDb.restoreMetadata(sourceMetadata)
            }
            stage(SqlCipherExportFailureCode.TARGET_INTEGRITY_FAILED) {
                targetDb.verifyIntegrity()
            }
            targetMetadata = stage(SqlCipherExportFailureCode.TARGET_METADATA_RESTORE_FAILED) {
                targetDb.readMetadata()
            }
            if (targetMetadata != sourceMetadata) {
                throw failure(SqlCipherExportFailureCode.METADATA_MISMATCH)
            }
        } catch (error: SqlCipherExportException) {
            targetFailure = error
        } catch (error: Exception) {
            targetFailure = failure(SqlCipherExportFailureCode.TARGET_METADATA_RESTORE_FAILED, error)
        } finally {
            try {
                stage(SqlCipherExportFailureCode.TARGET_CLOSE_FAILED) {
                    targetDb.close()
                }
            } catch (error: SqlCipherExportException) {
                targetFailure = error
            }
        }
        targetFailure?.let { throw it }

        val sidecars = listOf("-wal", "-shm", "-journal")
            .map { File(target.path + it) }
        if (sidecars.any(fileOps::existsNoFollow)) {
            throw failure(SqlCipherExportFailureCode.OUTPUT_SIDECARS_PRESENT)
        }
        val fingerprint = stage(SqlCipherExportFailureCode.OUTPUT_FINGERPRINT_FAILED) {
            fileOps.fingerprint(target)
        }
        if (fingerprint.length <= 0L) {
            throw failure(SqlCipherExportFailureCode.OUTPUT_FINGERPRINT_FAILED)
        }
        return ExportArtifact(target.canonicalFile, fingerprint, targetMetadata!!)
    }

    private fun validateTarget(file: File): File {
        val parent = file.parentFile ?: throw failure(SqlCipherExportFailureCode.INVALID_TARGET_LAYOUT)
        if (fileOps.isSymbolicLink(parent) || !parent.isDirectory) {
            throw failure(SqlCipherExportFailureCode.INVALID_TARGET_LAYOUT)
        }
        val canonicalParent = try {
            parent.canonicalFile
        } catch (error: Exception) {
            throw failure(SqlCipherExportFailureCode.INVALID_TARGET_LAYOUT, error)
        }
        if (file.name.isBlank() || file.name == "." || file.name == "..") {
            throw failure(SqlCipherExportFailureCode.INVALID_TARGET_LAYOUT)
        }
        // Resolve the candidate under the canonical parent before checking it.
        // Comparing a normalized absolute parent to canonicalParent is invalid
        // on Android, where /data/data may alias /data/user/0.
        val candidate = File(canonicalParent, file.name)
        if (fileOps.isSymbolicLink(candidate) || fileOps.existsNoFollow(candidate)) {
            throw failure(SqlCipherExportFailureCode.TARGET_ALREADY_EXISTS)
        }
        return candidate
    }

    private fun validateWorkingSnapshot(snapshot: WorkingSnapshot) {
        try {
            val directory = snapshot.directory.canonicalFile
            if (fileOps.isSymbolicLink(snapshot.directory) || !directory.isDirectory ||
                snapshot.manifest.formatVersion != 1 ||
                !RUN_ID_PATTERN.matches(snapshot.manifest.runId) ||
                snapshot.manifest.artifacts.isEmpty()
            ) throw failure(SqlCipherExportFailureCode.INVALID_WORKING_SNAPSHOT)

            val names = snapshot.manifest.artifacts.map { it.fileName }
            if (names.distinct().size != names.size ||
                names.any { it.isBlank() || File(it).name != it || it == "." || it == ".." } ||
                fileOps.listChildren(directory).map { it.name }.toSet() != names.toSet()
            ) throw failure(SqlCipherExportFailureCode.INVALID_WORKING_SNAPSHOT)

            val main = snapshot.mainDatabase.canonicalFile
            if (main.parentFile != directory ||
                names.firstOrNull() != snapshot.mainDatabase.name ||
                snapshot.sidecarFiles.map { it.name }.toSet() != names.drop(1).toSet() ||
                snapshot.sidecarFiles.size != names.size - 1 ||
                snapshot.sidecarFiles.any { it.canonicalFile.parentFile != directory }
            ) throw failure(SqlCipherExportFailureCode.INVALID_WORKING_SNAPSHOT)

            val actualArtifacts = snapshot.manifest.artifacts.map { artifact ->
                val file = File(directory, artifact.fileName)
                if (fileOps.isSymbolicLink(file) || !fileOps.isRegularFileNoFollow(file) ||
                    file.canonicalFile.parentFile != directory
                ) throw failure(SqlCipherExportFailureCode.INVALID_WORKING_SNAPSHOT)
                val actual = fileOps.fingerprint(file)
                if (actual.length != artifact.length || actual.sha256 != artifact.sha256) {
                    throw failure(SqlCipherExportFailureCode.INVALID_WORKING_SNAPSHOT)
                }
                artifact
            }
            val canonical = actualArtifacts.sortedBy { it.fileName }.joinToString("\n") {
                "${it.fileName}\u0000${it.length}\u0000${it.sha256}"
            }.toByteArray(Charsets.UTF_8)
            val digest = MessageDigest.getInstance("SHA-256").digest(canonical).toLowerHex()
            if (digest != snapshot.manifest.fingerprint) {
                throw failure(SqlCipherExportFailureCode.INVALID_WORKING_SNAPSHOT)
            }
        } catch (error: SqlCipherExportException) {
            throw error
        } catch (error: Exception) {
            throw failure(SqlCipherExportFailureCode.INVALID_WORKING_SNAPSHOT, error)
        }
    }

    private fun File.normalizeFile(): File = toPath().toAbsolutePath().normalize().toFile()

    private fun <T> stage(code: SqlCipherExportFailureCode, block: () -> T): T = try {
        block()
    } catch (error: SqlCipherExportException) {
        throw error
    } catch (error: Exception) {
        throw failure(code, error)
    }

    private fun failure(
        code: SqlCipherExportFailureCode,
        cause: Throwable? = null
    ) = SqlCipherExportException(code, cause)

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
        val RUN_ID_PATTERN = Regex("^[A-Za-z0-9._-]{1,80}$")
    }
}

class AndroidSqlCipherExportDriver : SqlCipherExportDriver {
    override fun openPlaintext(path: String): SqlCipherExportConnection {
        System.loadLibrary("sqlcipher")
        val database = SQLiteDatabase.openDatabase(
            path,
            null as SQLiteDatabase.CursorFactory?,
            SQLiteDatabase.OPEN_READWRITE
        )
        return AndroidConnection(database, encrypted = false)
    }

    override fun openEncrypted(path: String, passphrase: ByteArray): SqlCipherExportConnection {
        System.loadLibrary("sqlcipher")
        val database = SQLiteDatabase.openDatabase(
            path,
            passphrase,
            null,
            SQLiteDatabase.OPEN_READWRITE,
            null
        )
        return AndroidConnection(database, encrypted = true)
    }

    private class AndroidConnection(
        private val database: SQLiteDatabase,
        private val encrypted: Boolean
    ) : SqlCipherExportConnection {
        override fun readMetadata(): DatabaseMetadataInventory = DatabaseMetadataInventory(
            pageSize = pragmaInt("page_size"),
            encoding = pragmaString("encoding"),
            autoVacuum = pragmaInt("auto_vacuum"),
            journalMode = pragmaString("journal_mode"),
            userVersion = pragmaInt("user_version"),
            applicationId = pragmaInt("application_id")
        )

        override fun verifyIntegrity() {
            database.rawQuery("PRAGMA integrity_check", emptyArray<String>()).use { cursor ->
                check(cursor.moveToFirst() && cursor.getString(0).equals("ok", ignoreCase = true)) {
                    "Database integrity check failed."
                }
            }
        }

        override fun attachEncrypted(targetPath: String, passphrase: ByteArray) {
            check(!encrypted) { "ATTACH is only valid on the plaintext source." }
            database.execSQL(
                "ATTACH DATABASE ? AS encrypted KEY ?",
                arrayOf<Any>(targetPath, passphrase)
            )
        }

        override fun queryExport(): SqlCipherExportCursor {
            check(!encrypted) { "Export is only valid on the plaintext source." }
            val cursor = database.rawQuery(
                "SELECT sqlcipher_export('encrypted')",
                emptyArray<String>()
            )
            return object : SqlCipherExportCursor {
                override fun moveToFirst(): Boolean = cursor.moveToFirst()
                override fun close() = cursor.close()
            }
        }

        override fun detachEncrypted() {
            check(!encrypted) { "DETACH is only valid on the plaintext source." }
            database.execSQL("DETACH DATABASE encrypted")
        }

        override fun restoreMetadata(metadata: DatabaseMetadataInventory) {
            check(encrypted) { "Metadata restoration is only valid on the encrypted target." }
            SqlCipherExportMetadataRestorer.restore(
                database = database,
                autoVacuum = metadata.autoVacuum,
                userVersion = metadata.userVersion,
                applicationId = metadata.applicationId
            )
        }

        override fun close() = database.close()

        private fun pragmaInt(name: String): Int =
            database.rawQuery("PRAGMA $name", emptyArray<String>()).use { cursor ->
                check(cursor.moveToFirst()) { "PRAGMA $name returned no row." }
                cursor.getInt(0)
            }

        private fun pragmaString(name: String): String =
            database.rawQuery("PRAGMA $name", emptyArray<String>()).use { cursor ->
                check(cursor.moveToFirst()) { "PRAGMA $name returned no row." }
                cursor.getString(0)
            }
    }
}
