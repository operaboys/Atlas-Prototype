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
    val ownedPlaintextAbsent: Boolean? = null,
    val fileFingerprints: Map<ArtifactKind, FileFingerprint> = emptyMap(),
    val snapshotManifestRunId: String? = null,
    val snapshotManifestFingerprint: String? = null)
) {
    fun has(kind: ArtifactKind) = artifacts[kind] == Presence.PRESENT
    fun absent(kind: ArtifactKind) = artifacts[kind] == Presence.ABSENT
}

data class MigrationJournal(
    val formatVersion: Int,
    val runId: String,
    val state: MigrationState,
    val sourceFingerprint: String?,
    val recoveryManifestFingerprint: String?,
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
    SOURCE_SUPPORTED_AND_UNCHANGED, SUPPORTED_PLAINTEXT_SOURCE, KEY_METADATA_CONSISTENT, SNAPSHOT_MANIFEST_VALID,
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
    private val prePromotionStates = setOf(
        MigrationState.PREPARING,
        MigrationState.SNAPSHOT_VERIFIED,
        MigrationState.WORKING_COPY_READY,
        MigrationState.EXPORT_IN_PROGRESS,
        MigrationState.OUTPUT_READY,
        MigrationState.OUTPUT_VALIDATED,
        MigrationState.ROOM_VALIDATED,
        MigrationState.BACKUP_VERIFIED
    )

    private val statesRequiringRecoverySnapshot = setOf(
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

    private val fingerprintPattern = Regex("^[0-9a-f]{64}$")

    private val statesRequiringTempFingerprint = setOf(
        MigrationState.OUTPUT_READY,
        MigrationState.OUTPUT_VALIDATED,
        MigrationState.ROOM_VALIDATED,
        MigrationState.BACKUP_VERIFIED,
        MigrationState.PROMOTION_INTENT,
        MigrationState.PROMOTED,
        MigrationState.RESTORE_INTENT,
        MigrationState.RESTORED_FROM_BACKUP,
        MigrationState.FINAL_VERIFIED,
        MigrationState.COMMITTED,
        MigrationState.CLEANUP_PENDING,
        MigrationState.CLEANED
    )

    fun decide(journalResult: JournalReadResult, inventory: ArtifactInventory): RecoveryDecision {
        if (ArtifactKind.entries.any { it !in inventory.artifacts }) return block(RecoveryDiagnostic.UNKNOWN_ARTIFACTS)
        if (inventory.unknownArtifacts || inventory.has(ArtifactKind.UNKNOWN) ||
            inventory.artifacts.values.any { it == Presence.UNKNOWN }
        ) return block(RecoveryDiagnostic.UNKNOWN_ARTIFACTS)

        if (inventory.keyMetadata != KeyMetadataStatus.CONSISTENT) {
            return block(RecoveryDiagnostic.SOURCE_OR_KEY_UNSUPPORTED)
        }
        if (inventory.sourceKind == SourceKind.UNKNOWN ||
            (inventory.sourceKind == SourceKind.MISSING && inventory.has(ArtifactKind.SOURCE_MAIN)) ||
            (inventory.sourceKind != SourceKind.MISSING && !inventory.has(ArtifactKind.SOURCE_MAIN))
        ) {
            return block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)
        }

        return when (journalResult) {
            JournalReadResult.Corrupt -> block(RecoveryDiagnostic.JOURNAL_CORRUPT)
            is JournalReadResult.UnsupportedVersion -> block(RecoveryDiagnostic.VERSION_UNSUPPORTED)
            JournalReadResult.Missing -> missingJournal(inventory)
            is JournalReadResult.Valid -> recorded(journalResult.journal, inventory)
        }
    }

    private fun missingJournal(i: ArtifactInventory): RecoveryDecision {
        val leftovers = i.artifacts.any { (kind, presence) ->
            kind !in setOf(ArtifactKind.SOURCE_MAIN, ArtifactKind.SOURCE_WAL, ArtifactKind.SOURCE_JOURNAL, ArtifactKind.UNKNOWN) &&
                presence != Presence.ABSENT
        }
        if (leftovers) return block(RecoveryDiagnostic.UNKNOWN_ARTIFACTS)
        if (i.sourceKind != SourceKind.SUPPORTED_PLAINTEXT || !i.has(ArtifactKind.SOURCE_MAIN)) {
            return block(RecoveryDiagnostic.SOURCE_OR_KEY_UNSUPPORTED)
        }
        return decision(
            RecoveryAction.CLEAN_IDLE,
            setOf(RecoveryEvidence.SUPPORTED_PLAINTEXT_SOURCE)
        )
    }

    private fun recorded(j: MigrationJournal, i: ArtifactInventory): RecoveryDecision {
        if (j.formatVersion != FORMAT_VERSION || j.runId.isBlank() || j.sourceFingerprint.isNullOrBlank()) {
            return block(RecoveryDiagnostic.VERSION_UNSUPPORTED)
        }
        if (j.state in statesRequiringRecoverySnapshot) {
            val expectedFingerprint = j.recoveryManifestFingerprint
            if (expectedFingerprint == null || !fingerprintPattern.matches(expectedFingerprint) ||
                j.runId != i.snapshotManifestRunId ||
                expectedFingerprint != i.snapshotManifestFingerprint ||
                i.snapshotValid != true
            ) {
                return block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)
            }
        }
        if (j.state in statesRequiringTempFingerprint && j.encryptedTempFingerprint.isNullOrBlank()) {
            return block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)
        }
        if (j.state in prePromotionStates &&
            (i.sourceKind != SourceKind.SUPPORTED_PLAINTEXT || i.sourceFingerprintMatches != true)
        ) {
            return block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)
        }

        return when (j.state) {
            MigrationState.PREPARING -> if (i.snapshotValid == false) {
                decision(
                    RecoveryAction.DISCARD_INCOMPLETE_SNAPSHOT_AND_RESTART_CAPTURE,
                    setOf(RecoveryEvidence.SOURCE_SUPPORTED_AND_UNCHANGED),
                    setOf(ArtifactKind.SNAPSHOT),
                    MigrationState.PREPARING
                )
            } else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

            MigrationState.SNAPSHOT_VERIFIED -> if (i.snapshotValid == true) {
                decision(
                    RecoveryAction.CREATE_OR_REBUILD_WORKING_COPY,
                    setOf(RecoveryEvidence.SNAPSHOT_MANIFEST_VALID),
                    setOf(ArtifactKind.WORKING_COPY)
                )
            } else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

            MigrationState.WORKING_COPY_READY -> if (
                i.workingCopyValid == true && i.absent(ArtifactKind.ENCRYPTED_TEMP)
            ) {
                decision(
                    RecoveryAction.START_EXPORT,
                    setOf(RecoveryEvidence.WORKING_COPY_VALID),
                    setOf(ArtifactKind.ENCRYPTED_TEMP),
                    MigrationState.EXPORT_IN_PROGRESS
                )
            } else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

            MigrationState.EXPORT_IN_PROGRESS -> if (
                i.workingCopyValid == true &&
                (i.absent(ArtifactKind.ENCRYPTED_TEMP) ||
                    (i.has(ArtifactKind.ENCRYPTED_TEMP) && i.encryptedTempValid == false))
            ) {
                decision(
                    RecoveryAction.REMOVE_OWNED_PARTIAL_TEMP_AND_RESTART_EXPORT,
                    setOf(RecoveryEvidence.WORKING_COPY_VALID),
                    setOf(ArtifactKind.ENCRYPTED_TEMP),
                    MigrationState.WORKING_COPY_READY
                )
            } else if (
                i.has(ArtifactKind.ENCRYPTED_TEMP) && i.encryptedTempValid == true
            ) {
                decision(
                    RecoveryAction.REVALIDATE_FROM_OUTPUT_READY,
                    setOf(RecoveryEvidence.ENCRYPTED_TEMP_FINGERPRINT_VALID),
                    next = MigrationState.OUTPUT_READY
                )
            } else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

            MigrationState.OUTPUT_READY -> if (
                i.has(ArtifactKind.ENCRYPTED_TEMP) && i.encryptedTempValid == true
            ) {
                decision(
                    RecoveryAction.RUN_OUTPUT_VALIDATORS,
                    setOf(RecoveryEvidence.ENCRYPTED_TEMP_FINGERPRINT_VALID),
                    next = MigrationState.OUTPUT_VALIDATED
                )
            } else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

            MigrationState.OUTPUT_VALIDATED -> if (
                i.has(ArtifactKind.ENCRYPTED_TEMP) && i.encryptedTempValid == true
            ) {
                decision(
                    RecoveryAction.RUN_ROOM_STAGING_VALIDATION,
                    setOf(RecoveryEvidence.ENCRYPTED_TEMP_FINGERPRINT_VALID),
                    setOf(ArtifactKind.ROOM_STAGING),
                    MigrationState.ROOM_VALIDATED
                )
            } else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

            MigrationState.ROOM_VALIDATED -> if (
                i.snapshotValid == true && i.sourceFingerprintMatches == true &&
                i.has(ArtifactKind.ENCRYPTED_TEMP) && i.encryptedTempValid == true &&
                i.has(ArtifactKind.ROOM_STAGING)
            ) {
                decision(
                    RecoveryAction.VERIFY_BACKUP_AND_PROMOTION_PRECONDITIONS,
                    setOf(
                        RecoveryEvidence.SNAPSHOT_MANIFEST_VALID,
                        RecoveryEvidence.SOURCE_SUPPORTED_AND_UNCHANGED,
                        RecoveryEvidence.ENCRYPTED_TEMP_FINGERPRINT_VALID
                    ),
                    next = MigrationState.BACKUP_VERIFIED
                )
            } else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

            MigrationState.BACKUP_VERIFIED -> if (
                i.snapshotValid == true && i.sourceFingerprintMatches == true &&
                i.has(ArtifactKind.ENCRYPTED_TEMP) && i.encryptedTempValid == true
            ) {
                decision(
                    RecoveryAction.WRITE_PROMOTION_INTENT,
                    setOf(
                        RecoveryEvidence.SNAPSHOT_MANIFEST_VALID,
                        RecoveryEvidence.SOURCE_SUPPORTED_AND_UNCHANGED,
                        RecoveryEvidence.ENCRYPTED_TEMP_FINGERPRINT_VALID
                    ),
                    next = MigrationState.PROMOTION_INTENT
                )
            } else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

            MigrationState.PROMOTION_INTENT -> {
                if (i.sidecarPlacementUnambiguous != true ||
                    !i.has(ArtifactKind.ENCRYPTED_TEMP) || i.encryptedTempValid != true
                ) return block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

                when {
                    i.finalTargetValid == true &&
                        i.sourceKind == SourceKind.ENCRYPTED_OR_UNRECOGNIZED &&
                        i.has(ArtifactKind.SOURCE_MAIN) -> decision(
                            RecoveryAction.RECORD_PROMOTED_AND_VERIFY_FINAL_PATH,
                            setOf(
                                RecoveryEvidence.SIDECAR_PLACEMENTS_UNAMBIGUOUS,
                                RecoveryEvidence.ENCRYPTED_TEMP_FINGERPRINT_VALID,
                                RecoveryEvidence.FINAL_TARGET_VALID
                            ),
                            next = MigrationState.PROMOTED
                        )

                    i.finalTargetValid == false &&
                        i.sourceKind == SourceKind.SUPPORTED_PLAINTEXT &&
                        i.sourceFingerprintMatches == true &&
                        i.has(ArtifactKind.SOURCE_MAIN) -> decision(
                            RecoveryAction.RESUME_SIDECAR_QUARANTINE_OR_ATOMIC_REPLACE,
                            setOf(
                                RecoveryEvidence.SIDECAR_PLACEMENTS_UNAMBIGUOUS,
                                RecoveryEvidence.SOURCE_SUPPORTED_AND_UNCHANGED,
                                RecoveryEvidence.ENCRYPTED_TEMP_FINGERPRINT_VALID
                            ),
                            setOf(
                                ArtifactKind.SOURCE_MAIN,
                                ArtifactKind.SOURCE_WAL,
                                ArtifactKind.SOURCE_JOURNAL,
                                ArtifactKind.QUARANTINE
                            )
                        )

                    else -> block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)
                }
            }

            MigrationState.PROMOTED -> when {
                i.finalTargetValid == true &&
                    i.sourceKind == SourceKind.ENCRYPTED_OR_UNRECOGNIZED &&
                    i.snapshotValid == true && i.has(ArtifactKind.SOURCE_MAIN) -> decision(
                    RecoveryAction.VERIFY_FINAL_AND_COMMIT,
                    setOf(RecoveryEvidence.FINAL_TARGET_VALID, RecoveryEvidence.SNAPSHOT_MANIFEST_VALID),
                    next = MigrationState.FINAL_VERIFIED
                )

                i.finalTargetValid == false &&
                    i.sourceKind != SourceKind.UNKNOWN &&
                    i.sourceKind != SourceKind.SUPPORTED_PLAINTEXT &&
                    i.snapshotValid == true -> decision(
                    RecoveryAction.WRITE_RESTORE_INTENT,
                    setOf(RecoveryEvidence.SNAPSHOT_MANIFEST_VALID),
                    next = MigrationState.RESTORE_INTENT
                )

                else -> block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)
            }

            MigrationState.RESTORE_INTENT -> when {
                i.snapshotValid != true -> block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)
                i.restoredSourceValid == true &&
                    i.sourceKind == SourceKind.SUPPORTED_PLAINTEXT &&
                    i.has(ArtifactKind.SOURCE_MAIN) -> decision(
                    RecoveryAction.RECORD_RESTORED_FROM_BACKUP,
                    setOf(RecoveryEvidence.SNAPSHOT_MANIFEST_VALID, RecoveryEvidence.RESTORED_SOURCE_VALID),
                    next = MigrationState.RESTORED_FROM_BACKUP
                )

                i.restoredSourceValid == false &&
                    i.sourceKind != SourceKind.UNKNOWN &&
                    i.sidecarPlacementUnambiguous == true -> decision(
                    RecoveryAction.REBUILD_RESTORE_STAGING_AND_RESTORE,
                    setOf(
                        RecoveryEvidence.SNAPSHOT_MANIFEST_VALID,
                        RecoveryEvidence.SIDECAR_PLACEMENTS_UNAMBIGUOUS
                    ),
                    setOf(ArtifactKind.SOURCE_MAIN, ArtifactKind.SOURCE_WAL, ArtifactKind.SOURCE_JOURNAL)
                )

                else -> block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)
            }

            MigrationState.RESTORED_FROM_BACKUP -> if (
                i.restoredSourceValid == true &&
                i.sourceKind == SourceKind.SUPPORTED_PLAINTEXT &&
                i.has(ArtifactKind.SOURCE_MAIN)
            ) {
                decision(
                    RecoveryAction.RETURN_RESTORED_FROM_BACKUP,
                    setOf(RecoveryEvidence.RESTORED_SOURCE_VALID)
                )
            } else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

            MigrationState.FINAL_VERIFIED -> if (
                i.finalTargetValid == true &&
                i.sourceKind == SourceKind.ENCRYPTED_OR_UNRECOGNIZED &&
                i.snapshotValid == true && i.has(ArtifactKind.SOURCE_MAIN)
            ) {
                decision(
                    RecoveryAction.COMMIT_AND_BEGIN_CLEANUP,
                    setOf(RecoveryEvidence.FINAL_TARGET_VALID, RecoveryEvidence.SNAPSHOT_MANIFEST_VALID),
                    next = MigrationState.COMMITTED
                )
            } else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

            MigrationState.COMMITTED, MigrationState.CLEANUP_PENDING -> if (
                i.finalTargetValid == true &&
                i.sourceKind == SourceKind.ENCRYPTED_OR_UNRECOGNIZED &&
                i.has(ArtifactKind.SOURCE_MAIN)
            ) {
                decision(
                    RecoveryAction.RETRY_OWNED_PLAINTEXT_CLEANUP_ONLY,
                    setOf(RecoveryEvidence.FINAL_TARGET_VALID),
                    setOf(
                        ArtifactKind.SNAPSHOT,
                        ArtifactKind.WORKING_COPY,
                        ArtifactKind.QUARANTINE,
                        ArtifactKind.DIGEST_SPOOL,
                        ArtifactKind.ROOM_STAGING
                    ),
                    MigrationState.CLEANUP_PENDING
                )
            } else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)

            MigrationState.CLEANED -> if (
                i.finalTargetValid == true &&
                i.sourceKind == SourceKind.ENCRYPTED_OR_UNRECOGNIZED &&
                i.has(ArtifactKind.SOURCE_MAIN) &&
                i.ownedPlaintextAbsent == true
            ) {
                decision(
                    RecoveryAction.CLEAR_JOURNAL_ONLY,
                    setOf(RecoveryEvidence.FINAL_TARGET_VALID, RecoveryEvidence.OWNED_PLAINTEXT_ABSENT)
                )
            } else block(RecoveryDiagnostic.EVIDENCE_MISSING_OR_MISMATCHED)
        }
    }

    private fun decision(
        action: RecoveryAction,
        evidence: Set<RecoveryEvidence>,
        mutable: Set<ArtifactKind> = emptySet(),
        next: MigrationState? = null
    ) = RecoveryDecision(
        action = action,
        requiredEvidence = evidence + RecoveryEvidence.KEY_METADATA_CONSISTENT,
        mutableArtifacts = mutable,
        nextState = next
    )

    private fun block(code: RecoveryDiagnostic) =
        RecoveryDecision(RecoveryAction.BLOCK, diagnostic = code)

    companion object {
        const val FORMAT_VERSION = 1
    }
}
