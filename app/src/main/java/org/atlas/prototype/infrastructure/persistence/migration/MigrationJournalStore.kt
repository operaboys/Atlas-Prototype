package org.atlas.prototype.infrastructure.persistence.migration

import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Versioned, privacy-bounded journal payload. It deliberately contains identifiers and
 * fingerprints only; never paths, key bytes, SQL, row values, or arbitrary exception text.
 */
data class MigrationJournalRecord(
    val formatVersion: Int,
    val runId: String,
    val state: MigrationState,
    val lastDurableTransition: MigrationState,
    val sourceFingerprint: String,
    val recoveryManifestFingerprint: String?,
    val workingCopyFingerprint: String?,
    val encryptedTempFingerprint: String?,
    val keyMetadataIdentity: String,
    val sqlCipherVersion: String,
    val roomSchemaVersion: Int,
    val updatedAtEpochMillis: Long,
    val failureCode: MigrationJournalFailureCode = MigrationJournalFailureCode.NONE
)

enum class MigrationJournalFailureCode {
    NONE,
    IO_FAILURE,
    VALIDATION_FAILURE,
    LOCK_UNAVAILABLE,
    SOURCE_CHANGED,
    RECOVERY_BLOCKED
}

sealed interface MigrationJournalStoreReadResult {
    data object Missing : MigrationJournalStoreReadResult
    data class Valid(val record: MigrationJournalRecord) : MigrationJournalStoreReadResult
    data class UnsupportedVersion(val version: Int) : MigrationJournalStoreReadResult
    data object Corrupt : MigrationJournalStoreReadResult
}

data class MigrationJournalCleanupEvidence(
    val finalTargetVerified: Boolean,
    val ownedPlaintextArtifactsAbsent: Boolean
)

/** Narrow filesystem boundary; tests inject failures at every durability stage. */
interface MigrationJournalFileOps {
    fun createTempFile(directory: File, prefix: String): File
    fun write(file: File, bytes: ByteArray)
    fun syncFile(file: File)
    fun rename(source: File, target: File)
    fun syncDirectory(directory: File)
    fun read(file: File): ByteArray
    fun exists(file: File): Boolean
    fun delete(file: File)
}

/**
 * Android implementation of the selected durability protocol:
 * same-directory temp -> file sync -> Os.rename -> parent-directory fsync.
 */
class AndroidMigrationJournalFileOps : MigrationJournalFileOps {
    override fun createTempFile(directory: File, prefix: String): File =
        File.createTempFile(prefix, ".tmp", directory)

    override fun write(file: File, bytes: ByteArray) {
        FileOutputStream(file, false).use { output ->
            output.write(bytes)
            output.flush()
        }
    }

    override fun syncFile(file: File) {
        FileOutputStream(file, true).use { output -> output.fd.sync() }
    }

    override fun rename(source: File, target: File) {
        require(source.canonicalFile.parentFile == target.canonicalFile.parentFile) {
            "Journal rename must remain in one directory"
        }
        Os.rename(source.absolutePath, target.absolutePath)
    }

    override fun syncDirectory(directory: File) {
        val descriptor = Os.open(
            directory.absolutePath,
            OsConstants.O_RDONLY,
            0
        )
        try {
            Os.fsync(descriptor)
        } finally {
            Os.close(descriptor)
        }
    }

    override fun read(file: File): ByteArray = FileInputStream(file).use { it.readBytes() }

    override fun exists(file: File): Boolean = file.exists()

    override fun delete(file: File) {
        if (file.exists() && !file.delete()) {
            throw IllegalStateException("Journal unlink failed")
        }
    }
}

/** Strict deterministic codec. Unknown, duplicate, missing, or malformed fields fail closed. */
object MigrationJournalCodec {
    const val CURRENT_FORMAT_VERSION = 1
    const val MAX_RECORD_BYTES = 16 * 1024
    private const val HEADER = "ATLAS-MIGRATION-JOURNAL"
    private val fingerprintPattern = Regex("^[0-9a-f]{64}$")
    private val runIdPattern = Regex("^[A-Za-z0-9._-]{1,80}$")
    private val identityPattern = Regex("^[A-Za-z0-9._:-]{1,128}$")
    private val versionPattern = Regex("^[0-9]+(\\.[0-9]+){1,3}$")

    fun encode(record: MigrationJournalRecord): ByteArray {
        validate(record)
        val fields = listOf(
            "formatVersion" to record.formatVersion.toString(),
            "runId" to encodeText(record.runId),
            "state" to record.state.name,
            "lastDurableTransition" to record.lastDurableTransition.name,
            "sourceFingerprint" to record.sourceFingerprint,
            "recoveryManifestFingerprint" to encodeNullable(record.recoveryManifestFingerprint),
            "workingCopyFingerprint" to encodeNullable(record.workingCopyFingerprint),
            "encryptedTempFingerprint" to encodeNullable(record.encryptedTempFingerprint),
            "keyMetadataIdentity" to encodeText(record.keyMetadataIdentity),
            "sqlCipherVersion" to encodeText(record.sqlCipherVersion),
            "roomSchemaVersion" to record.roomSchemaVersion.toString(),
            "updatedAtEpochMillis" to record.updatedAtEpochMillis.toString(),
            "failureCode" to record.failureCode.name
        )
        val text = buildString {
            append(HEADER).append('\n')
            fields.forEach { (key, value) -> append(key).append('=').append(value).append('\n') }
        }
        return text.toByteArray(StandardCharsets.UTF_8).also {
            require(it.size <= MAX_RECORD_BYTES) { "Journal record exceeds size limit" }
        }
    }

    fun decode(bytes: ByteArray): MigrationJournalStoreReadResult {
        if (bytes.isEmpty() || bytes.size > MAX_RECORD_BYTES) return MigrationJournalStoreReadResult.Corrupt
        return try {
            val text = String(bytes, StandardCharsets.UTF_8)
            if (!text.endsWith('\n')) return MigrationJournalStoreReadResult.Corrupt
            val lines = text.dropLast(1).split('\n')
            if (lines.size != FIELD_NAMES.size + 1 || lines.first() != HEADER) {
                return MigrationJournalStoreReadResult.Corrupt
            }
            val values = LinkedHashMap<String, String>()
            lines.drop(1).forEachIndexed { index, line ->
                val separator = line.indexOf('=')
                if (separator <= 0) return MigrationJournalStoreReadResult.Corrupt
                val key = line.substring(0, separator)
                val value = line.substring(separator + 1)
                if (key != FIELD_NAMES[index] || values.put(key, value) != null) {
                    return MigrationJournalStoreReadResult.Corrupt
                }
            }
            val formatVersion = values.getValue("formatVersion").toIntOrNull()
                ?: return MigrationJournalStoreReadResult.Corrupt
            if (formatVersion != CURRENT_FORMAT_VERSION) {
                return MigrationJournalStoreReadResult.UnsupportedVersion(formatVersion)
            }
            val record = MigrationJournalRecord(
                formatVersion = formatVersion,
                runId = decodeText(values.getValue("runId")),
                state = MigrationState.valueOf(values.getValue("state")),
                lastDurableTransition = MigrationState.valueOf(values.getValue("lastDurableTransition")),
                sourceFingerprint = values.getValue("sourceFingerprint"),
                recoveryManifestFingerprint = decodeNullable(values.getValue("recoveryManifestFingerprint")),
                workingCopyFingerprint = decodeNullable(values.getValue("workingCopyFingerprint")),
                encryptedTempFingerprint = decodeNullable(values.getValue("encryptedTempFingerprint")),
                keyMetadataIdentity = decodeText(values.getValue("keyMetadataIdentity")),
                sqlCipherVersion = decodeText(values.getValue("sqlCipherVersion")),
                roomSchemaVersion = values.getValue("roomSchemaVersion").toInt(),
                updatedAtEpochMillis = values.getValue("updatedAtEpochMillis").toLong(),
                failureCode = MigrationJournalFailureCode.valueOf(values.getValue("failureCode"))
            )
            validate(record)
            MigrationJournalStoreReadResult.Valid(record)
        } catch (_: Exception) {
            MigrationJournalStoreReadResult.Corrupt
        }
    }

    private val FIELD_NAMES = listOf(
        "formatVersion", "runId", "state", "lastDurableTransition", "sourceFingerprint",
        "recoveryManifestFingerprint", "workingCopyFingerprint", "encryptedTempFingerprint",
        "keyMetadataIdentity", "sqlCipherVersion", "roomSchemaVersion",
        "updatedAtEpochMillis", "failureCode"
    )

    private val statesRequiringRecoveryManifest = setOf(
        MigrationState.SNAPSHOT_VERIFIED,
        MigrationState.WORKING_COPY_READY,
        MigrationState.EXPORT_IN_PROGRESS,
        MigrationState.OUTPUT_READY,
        MigrationState.OUTPUT_VALIDATED,
        MigrationState.ROOM_VALIDATED,
        MigrationState.BACKUP_VERIFIED,
        MigrationState.PROMOTION_INTENT,
        MigrationState.PROMOTED,
        MigrationState.RESTORE_INTENT,
        MigrationState.FINAL_VERIFIED
    )

    private fun validate(record: MigrationJournalRecord) {
        require(record.formatVersion == CURRENT_FORMAT_VERSION)
        require(runIdPattern.matches(record.runId))
        require(fingerprintPattern.matches(record.sourceFingerprint))
        require(
            if (record.state in statesRequiringRecoveryManifest) {
                record.recoveryManifestFingerprint != null &&
                    fingerprintPattern.matches(record.recoveryManifestFingerprint)
            } else {
                record.recoveryManifestFingerprint == null ||
                    fingerprintPattern.matches(record.recoveryManifestFingerprint)
            }
        )
        require(record.workingCopyFingerprint == null ||
            fingerprintPattern.matches(record.workingCopyFingerprint))
        require(record.encryptedTempFingerprint == null ||
            fingerprintPattern.matches(record.encryptedTempFingerprint))
        require(identityPattern.matches(record.keyMetadataIdentity))
        require(versionPattern.matches(record.sqlCipherVersion))
        require(record.roomSchemaVersion > 0)
        require(record.updatedAtEpochMillis >= 0)
    }

    private fun encodeText(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(StandardCharsets.UTF_8))

    private fun decodeText(value: String): String =
        String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8)

    private fun encodeNullable(value: String?): String = value?.let(::encodeText) ?: "~"

    private fun decodeNullable(value: String): String? = if (value == "~") null else decodeText(value)
}

/**
 * Owns journal write ordering only. It does not execute migration actions or touch a database.
 * A failed durability stage stops the sequence immediately; recovery must re-inventory later.
 */
class MigrationJournalStore(
    private val directory: File,
    private val journalFile: File,
    private val fileOps: MigrationJournalFileOps
) {
    init {
        require(directory.isDirectory) { "Journal directory must already exist" }
        require(journalFile.parentFile?.canonicalFile == directory.canonicalFile) {
            "Journal file must be directly inside its journal directory"
        }
        require(journalFile.canonicalFile == File(directory.canonicalPath, journalFile.name)) {
            "Journal file must not be a symlink"
        }
    }

    fun read(): MigrationJournalStoreReadResult {
        if (!fileOps.exists(journalFile)) return MigrationJournalStoreReadResult.Missing
        if (!journalFile.isFile || journalFile.length() > MigrationJournalCodec.MAX_RECORD_BYTES) {
            return MigrationJournalStoreReadResult.Corrupt
        }
        return MigrationJournalCodec.decode(fileOps.read(journalFile))
    }

    fun write(record: MigrationJournalRecord) {
        val payload = MigrationJournalCodec.encode(record)
        val temporary = fileOps.createTempFile(directory, ".${journalFile.name}.")
        require(temporary.canonicalFile.parentFile == directory.canonicalFile) {
            "Journal temp file escaped its directory"
        }
        fileOps.write(temporary, payload)
        fileOps.syncFile(temporary)
        fileOps.rename(temporary, journalFile)
        fileOps.syncDirectory(directory)
    }

    fun clearAfterVerifiedCleanup(evidence: MigrationJournalCleanupEvidence) {
        require(evidence.finalTargetVerified && evidence.ownedPlaintextArtifactsAbsent) {
            "Journal cleanup requires verified final target and absent owned plaintext artifacts"
        }
        val current = read()
        require(current is MigrationJournalStoreReadResult.Valid &&
            current.record.state == MigrationState.CLEANED
        ) { "Only a valid CLEANED journal may be cleared" }
        try {
            fileOps.delete(journalFile)
            fileOps.syncDirectory(directory)
        } catch (failure: Exception) {
            // If unlink happened but directory fsync failed, restore the CLEANED record
            // through the full durable write protocol before propagating the failure.
            try {
                if (!fileOps.exists(journalFile)) {
                    write(current.record)
                }
            } catch (restoreFailure: Exception) {
                failure.addSuppressed(restoreFailure)
            }
            throw failure
        }
    }
}
