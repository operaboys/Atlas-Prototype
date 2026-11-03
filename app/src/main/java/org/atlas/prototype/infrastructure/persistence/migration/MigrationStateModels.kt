package org.atlas.prototype.infrastructure.persistence.migration

enum class MigrationState {
    PREPARING, SNAPSHOT_VERIFIED, WORKING_COPY_READY, EXPORT_IN_PROGRESS,
    OUTPUT_READY, OUTPUT_VALIDATED, ROOM_VALIDATED, BACKUP_VERIFIED,
    PROMOTION_INTENT, PROMOTED, RESTORE_INTENT, RESTORED_FROM_BACKUP,
    FINAL_VERIFIED, COMMITTED, CLEANUP_PENDING, CLEANED
}

enum class ArtifactKind { SOURCE_MAIN, SOURCE_WAL, SOURCE_JOURNAL, SNAPSHOT, WORKING_COPY, ENCRYPTED_TEMP, ROOM_STAGING, QUARANTINE, DIGEST_SPOOL, JOURNAL_TEMP, UNKNOWN }
enum class Presence { ABSENT, PRESENT, UNKNOWN }
enum class SourceKind { SUPPORTED_PLAINTEXT, ENCRYPTED_OR_UNRECOGNIZED, MISSING, UNKNOWN }
enum class KeyMetadataStatus { CONSISTENT, MISSING, CORRUPT, UNKNOWN }

data class ArtifactInventory(
    val sourceKind: SourceKind,
    val keyMetadata: KeyMetadataStatus,
    val artifacts: Map<ArtifactKind, Presence>,
    val unknownArtifacts: Boolean = false,
    val sourceFingerprintMatches: Boolean? = null,
    val snapshotValid: Boolean? = null,
    val workingCopyValid: Boolean? = null,
    val encryptedTempValid: Boolean? = null,
    val finalTargetValid: Boolean? = null,
    val restoredSourceValid: Boolean? = null,
    val sidecarPlacementUnambiguous: Boolean? = null,
    val ownedPlaintextAbsent: Boolean? = null
) {
    fun has(kind: ArtifactKind) = artifacts[kind] == Presence.PRESENT
    fun absent(kind: ArtifactKind) = artifacts[kind] == Presence.ABSENT
}

data class MigrationJournal(
    val formatVersion: Int,
    val runId: String,
    val state: MigrationState,
    val sourceFingerprint: String?,
    val encryptedTempFingerprint: String?
)

sealed interface JournalReadResult {
    data object Missing : JournalReadResult
    data class Valid(val journal: MigrationJournal) : JournalReadResult
    data object Corrupt : JournalReadResult
    data class UnsupportedVersion(val version: Int) : JournalReadResult
}

enum class RecoveryAction {
    CLEAN_IDLE, BLOCK, DISCARD_INCOMPLETE_SNAPSHOT_AND_RESTART_CAPTURE,
    CREATE_OR_REBUILD_WORKING_COPY, START_EXPORT,
    REMOVE_OWNED_PARTIAL_TEMP_AND_RESTART_EXPORT, REVALIDATE_FROM_OUTPUT_READY,
    RUN_OUTPUT_VALIDATORS, RUN_ROOM_STAGING_VALIDATION,
    VERIFY_BACKUP_AND_PROMOTION_PRECONDITIONS, WRITE_PROMOTION_INTENT,
    RESUME_SIDECAR_QUARANTINE_OR_ATOMIC_REPLACE,
    RECORD_PROMOTED_AND_VERIFY_FINAL_PATH, WRITE_RESTORE_INTENT,
    REBUILD_RESTORE_STAGING_AND_RESTORE, RECORD_RESTORED_FROM_BACKUP,
    RETURN_RESTORED_FROM_BACKUP, VERIFY_FINAL_AND_COMMIT,
    COMMIT_AND_BEGIN_CLEANUP, RETRY_OWNED_PLAINTEXT_CLEANUP_ONLY,
    CLEAR_JOURNAL_ONLY
}

enum class RecoveryEvidence {
    SOURCE_SUPPORTED_AND_UNCHANGED, KEY_METADATA_CONSISTENT, SNAPSHOT_MANIFEST_VALID,
    WORKING_COPY_VALID, ENCRYPTED_TEMP_FINGERPRINT_VALID, FINAL_TARGET_VALID,
    RESTORED_SOURCE_VALID, SIDECAR_PLACEMENTS_UNAMBIGUOUS, OWNED_PLAINTEXT_ABSENT
}

enum class RecoveryDiagnostic { NONE, JOURNAL_CORRUPT, VERSION_UNSUPPORTED, SOURCE_OR_KEY_UNSUPPORTED, UNKNOWN_ARTIFACTS, EVIDENCE_MISSING_OR_MISMATCHED }

data class RecoveryDecision(
    val action: RecoveryAction,
    val requiredEvidence: Set<RecoveryEvidence> = emptySet(),
    val mutableArtifacts: Set<ArtifactKind> = emptySet(),
    val nextState: MigrationState? = null,
    val diagnostic: RecoveryDiagnostic = RecoveryDiagnostic.NONE
) {
    val blocked get() = action == RecoveryAction.BLOCK
}

/** Deterministic policy only: no filesystem, database, key, logger, or journal dependency. */
class MigrationRecoveryPolicy {
    fun decide(journalResult: JournalReadResult, inventory: ArtifactInventory): RecoveryDecision {
        if (inventory.unknownArtifacts || inventory.has(ArtifactKind.UNKNOWN) || inventory.artifacts.values.any { it == Presence.UNKNOWN }) return block(RecoveryDiagnostic.UNKNOWN_ARTIFACTS)
        return when (journalResult) {
            JournalReadResult.Corrupt -> block(RecoveryDiagnostic.JOURNAL_CORRUPT)
            is JournalReadResult.UnsupportedVersion -> block(RecoveryDiagnostic.VERSION_UNSUPPORTED)
            JournalReadResult.Missing -> missingJournal(inventory)
            is JournalReadResult.Valid -> recorded(journalResult.journal, inventory)
        }
    }

    private fun missingJournal(i: ArtifactInventory): RecoveryDecision {
        val leftovers = i.artifacts.any { (kind, presence) ->
            kind !in setOf(ArtifactKind.SOURCE_MAIN, ArtifactKind.SOURCE_WAL, ArtifactKind.SOURCE_JOURNAL, ArtifactKind.UNKNOWN) && presence != Presence.ABSENT
        }
        if (leftovers) return block(RecoveryDiagnostic.UNKNOWN_ARTIFACTS)
        if (i.sourceKind != SourceKind.SUPPORTED_PLAINTEXT || i.keyMetadata != KeyMetadataStatus.CONSISTENT || !i.has(ArtifactKind.SOURCE_MAIN))
            return block(RecoveryDiagnostic.SOURCE_OR_KEY_UNSUPPORTED)
        return RecoveryDecision(RecoveryAction.CLEAN_IDLE, setOf(RecoveryEvidence.SOURCE_SUPPORTED_AND_UNCHANGED, RecoveryEvidence.KEY_METADATA_CONSISTENT))
    }

    private fun recorded(j: MigrationJournal, i: ArtifactInventory): RecoveryDecision {
        if (j.formatVersion != FORMAT_VERSION || j.runId.isBlank()) return block(RecoveryDiagnostic.VERSION_UNSUPPORTED)
        return when (j.state) {
            MigrationState.PREPARING -> if (i.sourceFingerprintMatches == true && i.snapshotValid != true)
                decision(RecoveryAction.DISCARD_INCOMPLETE_SNAPSHOT_AND_RESTART_CAPTURE, RecoveryEvidence.SOURCE_SUPPORTED_AND_UNCHANGED, setOf(ArtifactKind.SNAPSHOT), MigrationState.PREPARING)
            else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

            MigrationState.SNAPSHOT_VERIFIED -> if (i.snapshotValid == true)
                decision(RecoveryAction.CREATE_OR_REBUILD_WORKING_COPY, RecoveryEvidence.SNAPSHOT_MANIFEST_VALID, setOf(ArtifactKind.WORKING_COPY))
            else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

            MigrationState.WORKING_COPY_READY -> if (i.workingCopyValid == true && !i.has(ArtifactKind.ENCRYPTED_TEMP))
                decision(RecoveryAction.START_EXPORT, RecoveryEvidence.WORKING_COPY_VALID, setOf(ArtifactKind.ENCRYPTED_TEMP), MigrationState.EXPORT_IN_PROGRESS)
            else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

            MigrationState.EXPORT_IN_PROGRESS -> if (i.workingCopyValid == true && (i.absent(ArtifactKind.ENCRYPTED_TEMP) || i.encryptedTempValid == false))
                decision(RecoveryAction.REMOVE_OWNED_PARTIAL_TEMP_AND_RESTART_EXPORT, RecoveryEvidence.WORKING_COPY_VALID, setOf(ArtifactKind.ENCRYPTED_TEMP), MigrationState.WORKING_COPY_READY)
            else if (i.encryptedTempValid == true) decision(RecoveryAction.REVALIDATE_FROM_OUTPUT_READY, RecoveryEvidence.ENCRYPTED_TEMP_FINGERPRINT_VALID, next = MigrationState.OUTPUT_READY)
            else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

            MigrationState.OUTPUT_READY -> check(i.encryptedTempValid, RecoveryAction.RUN_OUTPUT_VALIDATORS, RecoveryEvidence.ENCRYPTED_TEMP_FINGERPRINT_VALID, next = MigrationState.OUTPUT_VALIDATED)
            MigrationState.OUTPUT_VALIDATED -> check(i.encryptedTempValid, RecoveryAction.RUN_ROOM_STAGING_VALIDATION, RecoveryEvidence.ENCRYPTED_TEMP_FINGERPRINT_VALID, setOf(ArtifactKind.ROOM_STAGING), MigrationState.ROOM_VALIDATED)

            MigrationState.ROOM_VALIDATED -> if (i.snapshotValid == true && i.sourceFingerprintMatches == true)
                decision(RecoveryAction.VERIFY_BACKUP_AND_PROMOTION_PRECONDITIONS, RecoveryEvidence.SNAPSHOT_MANIFEST_VALID, next = MigrationState.BACKUP_VERIFIED)
            else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

            MigrationState.BACKUP_VERIFIED -> if (i.snapshotValid == true && i.sourceFingerprintMatches == true && i.encryptedTempValid == true)
                decision(RecoveryAction.WRITE_PROMOTION_INTENT, RecoveryEvidence.SNAPSHOT_MANIFEST_VALID, next = MigrationState.PROMOTION_INTENT)
            else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

            MigrationState.PROMOTION_INTENT -> if (i.sidecarPlacementUnambiguous == true && i.encryptedTempValid == true) {
                if (i.finalTargetValid == true) decision(RecoveryAction.RECORD_PROMOTED_AND_VERIFY_FINAL_PATH, RecoveryEvidence.SIDECAR_PLACEMENTS_UNAMBIGUOUS, next = MigrationState.PROMOTED)
                else if (i.sourceFingerprintMatches == true) decision(RecoveryAction.RESUME_SIDECAR_QUARANTINE_OR_ATOMIC_REPLACE, RecoveryEvidence.SOURCE_SUPPORTED_AND_UNCHANGED, setOf(ArtifactKind.SOURCE_MAIN, ArtifactKind.SOURCE_WAL, ArtifactKind.SOURCE_JOURNAL, ArtifactKind.QUARANTINE))
                else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)
            } else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

            MigrationState.PROMOTED -> if (i.finalTargetValid == true && i.snapshotValid == true)
                decision(RecoveryAction.VERIFY_FINAL_AND_COMMIT, RecoveryEvidence.FINAL_TARGET_VALID, next = MigrationState.FINAL_VERIFIED)
            else if (i.snapshotValid == true) decision(RecoveryAction.WRITE_RESTORE_INTENT, RecoveryEvidence.SNAPSHOT_MANIFEST_VALID, next = MigrationState.RESTORE_INTENT)
            else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

            MigrationState.RESTORE_INTENT -> if (i.snapshotValid != true) block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)
            else if (i.restoredSourceValid == true) decision(RecoveryAction.RECORD_RESTORED_FROM_BACKUP, RecoveryEvidence.RESTORED_SOURCE_VALID, next = MigrationState.RESTORED_FROM_BACKUP)
            else decision(RecoveryAction.REBUILD_RESTORE_STAGING_AND_RESTORE, RecoveryEvidence.SNAPSHOT_MANIFEST_VALID, setOf(ArtifactKind.SOURCE_MAIN, ArtifactKind.SOURCE_WAL, ArtifactKind.SOURCE_JOURNAL))

            MigrationState.RESTORED_FROM_BACKUP -> check(i.restoredSourceValid, RecoveryAction.RETURN_RESTORED_FROM_BACKUP, RecoveryEvidence.RESTORED_SOURCE_VALID)
            MigrationState.FINAL_VERIFIED -> if (i.finalTargetValid == true && i.snapshotValid == true)
                decision(RecoveryAction.COMMIT_AND_BEGIN_CLEANUP, RecoveryEvidence.FINAL_TARGET_VALID, next = MigrationState.COMMITTED)
            else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

            MigrationState.COMMITTED, MigrationState.CLEANUP_PENDING -> if (i.finalTargetValid == true)
                RecoveryDecision(RecoveryAction.RETRY_OWNED_PLAINTEXT_CLEANUP_ONLY, setOf(RecoveryEvidence.FINAL_TARGET_VALID), setOf(ArtifactKind.SNAPSHOT, ArtifactKind.WORKING_COPY, ArtifactKind.QUARANTINE, ArtifactKind.DIGEST_SPOOL, ArtifactKind.ROOM_STAGING), MigrationState.CLEANUP_PENDING)
            else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

            MigrationState.CLEANED -> check(i.ownedPlaintextAbsent, RecoveryAction.CLEAR_JOURNAL_ONLY, RecoveryEvidence.OWNED_PLAINTEXT_ABSENT)
        }
    }

    private fun check(ok: Boolean?, action: RecoveryAction, evidence: RecoveryEvidence, mutable: Set<ArtifactKind> = emptySet(), next: MigrationState? = null) =
        if (ok == true) decision(action, evidence, mutable, next) else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

    private fun decision(action: RecoveryAction, evidence: RecoveryEvidence, mutable: Set<ArtifactKind> = emptySet(), next: MigrationState? = null) =
        RecoveryDecision(action, setOf(evidence), mutable, next)

    private fun block(code: RecoveryDiagnostic) = RecoveryDecision(RecoveryAction.BLOCK, diagnostic = code)

    companion object { const val FORMAT_VERSION = 1 }
}
