package org.atlas.prototype.infrastructure.persistence.migration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MigrationRecoveryPolicyTest {
    private val policy = MigrationRecoveryPolicy()

    private fun inventory(
        source: SourceKind = SourceKind.SUPPORTED_PLAINTEXT,
        key: KeyMetadataStatus = KeyMetadataStatus.CONSISTENT,
        artifacts: Map<ArtifactKind, Presence> = emptyMap(),
        unknown: Boolean = false,
        sourceMatches: Boolean? = true,
        snapshotValid: Boolean? = null,
        workingValid: Boolean? = null,
        tempValid: Boolean? = null,
        finalValid: Boolean? = null,
        restoredValid: Boolean? = null,
        placementsClear: Boolean? = null,
        ownedPlaintextAbsent: Boolean? = null,
        snapshotManifestRunId: String? = "test-run",
        snapshotManifestFingerprint: String? = "d".repeat(64)
    ): ArtifactInventory {
        val observed = ArtifactKind.entries.associateWith { Presence.ABSENT }.toMutableMap()
        observed[ArtifactKind.SOURCE_MAIN] = Presence.PRESENT
        observed.putAll(artifacts)
        return ArtifactInventory(
            source, key, observed, unknown, sourceMatches, snapshotValid, workingValid,
            tempValid, finalValid, restoredValid, placementsClear, ownedPlaintextAbsent,
            snapshotManifestRunId = snapshotManifestRunId,
            snapshotManifestFingerprint = snapshotManifestFingerprint
        )
    }

    private fun journal(
        state: MigrationState,
        sourceFingerprint: String? = "source-fp",
        tempFingerprint: String? = "target-fp",
        recoveryManifestFingerprint: String? = "d".repeat(64),
        runId: String = "test-run"
    ) = JournalReadResult.Valid(
        MigrationJournal(
            MigrationRecoveryPolicy.FORMAT_VERSION,
            runId,
            state,
            sourceFingerprint,
            recoveryManifestFingerprint,
            tempFingerprint
        )
    )

    private fun encryptedTemp() = mapOf(ArtifactKind.ENCRYPTED_TEMP to Presence.PRESENT)

    @Test
    fun missingJournalWithSupportedCleanSourceReturnsIdle() {
        val result = policy.decide(JournalReadResult.Missing, inventory())
        assertEquals(RecoveryAction.CLEAN_IDLE, result.action)
        assertFalse(result.blocked)
        assertTrue(result.requiredEvidence.contains(RecoveryEvidence.KEY_METADATA_CONSISTENT))
        assertTrue(result.requiredEvidence.contains(RecoveryEvidence.SUPPORTED_PLAINTEXT_SOURCE))
    }

    @Test
    fun missingJournalWithMigrationArtifactBlocksWithoutMutation() {
        val result = policy.decide(
            JournalReadResult.Missing,
            inventory(artifacts = mapOf(ArtifactKind.SNAPSHOT to Presence.PRESENT))
        )
        assertEquals(RecoveryAction.BLOCK, result.action)
        assertTrue(result.mutableArtifacts.isEmpty())
    }

    @Test
    fun keyMetadataMustBeConsistentForEveryPersistedState() {
        MigrationState.entries.forEach { state ->
            val result = policy.decide(
                journal(state),
                inventory(key = KeyMetadataStatus.MISSING)
            )
            assertTrue("$state must fail closed on missing key metadata", result.blocked)
            assertEquals(RecoveryDiagnostic.SOURCE_OR_KEY_UNSUPPORTED, result.diagnostic)
        }
    }

    @Test
    fun incompleteInventoryBlocksInsteadOfAssumingMissingArtifactsAreAbsent() {
        val incomplete = inventory().artifacts - ArtifactKind.QUARANTINE
        val result = policy.decide(
            journal(MigrationState.PREPARING),
            ArtifactInventory(
                SourceKind.SUPPORTED_PLAINTEXT,
                KeyMetadataStatus.CONSISTENT,
                incomplete,
                sourceFingerprintMatches = true,
                snapshotValid = false
            )
        )
        assertTrue(result.blocked)
        assertEquals(RecoveryDiagnostic.UNKNOWN_ARTIFACTS, result.diagnostic)
    }

    @Test
    fun unknownArtifactsBlockEveryStateWithoutMutation() {
        val result = policy.decide(
            journal(MigrationState.PREPARING),
            inventory(
                unknown = true,
                artifacts = mapOf(ArtifactKind.UNKNOWN to Presence.PRESENT)
            )
        )
        assertTrue(result.blocked)
        assertTrue(result.mutableArtifacts.isEmpty())
    }

    @Test
    fun sourceKindMustAgreeWithSourceMainPresence() {
        assertTrue(policy.decide(
            journal(MigrationState.PREPARING),
            inventory(source = SourceKind.MISSING, snapshotValid = false)
        ).blocked)
        assertTrue(policy.decide(
            journal(MigrationState.PREPARING),
            inventory(source = SourceKind.UNKNOWN, snapshotValid = false)
        ).blocked)
        assertTrue(policy.decide(
            journal(MigrationState.PROMOTED),
            inventory(
                source = SourceKind.MISSING,
                snapshotValid = true,
                finalValid = false,
                artifacts = mapOf(ArtifactKind.SOURCE_MAIN to Presence.PRESENT)
            )
        ).blocked)
    }

    @Test
    fun corruptAndUnsupportedJournalsFailClosed() {
        assertEquals(
            RecoveryDiagnostic.JOURNAL_CORRUPT,
            policy.decide(JournalReadResult.Corrupt, inventory()).diagnostic
        )
        assertEquals(
            RecoveryDiagnostic.VERSION_UNSUPPORTED,
            policy.decide(JournalReadResult.UnsupportedVersion(77), inventory()).diagnostic
        )
    }

    @Test
    fun invalidJournalIdentityAndMissingSourceFingerprintBlock() {
        val blankRun = JournalReadResult.Valid(
            MigrationJournal(1, " ", MigrationState.PREPARING, "source-fp", null, null)
        )
        val missingSource = journal(MigrationState.PREPARING, sourceFingerprint = null)
        assertTrue(policy.decide(blankRun, inventory(snapshotValid = false)).blocked)
        assertTrue(policy.decide(missingSource, inventory(snapshotValid = false)).blocked)
    }

    @Test
    fun preparingDiscardsOnlyKnownIncompleteSnapshotWhenSourceMatches() {
        val safe = policy.decide(
            journal(MigrationState.PREPARING),
            inventory(snapshotValid = false)
        )
        assertEquals(
            RecoveryAction.DISCARD_INCOMPLETE_SNAPSHOT_AND_RESTART_CAPTURE,
            safe.action
        )
        assertEquals(setOf(ArtifactKind.SNAPSHOT), safe.mutableArtifacts)
        assertTrue(policy.decide(
            journal(MigrationState.PREPARING),
            inventory(sourceMatches = false, snapshotValid = false)
        ).blocked)
        assertTrue(policy.decide(
            journal(MigrationState.PREPARING),
            inventory(snapshotValid = null)
        ).blocked)
    }

    @Test
    fun everyPrePromotionStateRequiresTheOriginalPlaintextSourceFingerprint() {
        val states = listOf(
            MigrationState.PREPARING,
            MigrationState.SNAPSHOT_VERIFIED,
            MigrationState.WORKING_COPY_READY,
            MigrationState.EXPORT_IN_PROGRESS,
            MigrationState.OUTPUT_READY,
            MigrationState.OUTPUT_VALIDATED,
            MigrationState.ROOM_VALIDATED,
            MigrationState.BACKUP_VERIFIED
        )
        states.forEach { state ->
            val result = policy.decide(
                journal(state),
                inventory(source = SourceKind.ENCRYPTED_OR_UNRECOGNIZED, sourceMatches = true)
            )
            assertTrue("$state must reject a non-plaintext source", result.blocked)
        }
    }

    @Test
    fun recoverySnapshotEvidenceMustMatchJournalRunIdAndFingerprint() {
        assertEquals(
            RecoveryAction.CREATE_OR_REBUILD_WORKING_COPY,
            policy.decide(journal(MigrationState.SNAPSHOT_VERIFIED), inventory(snapshotValid = true)).action
        )
        assertTrue(policy.decide(
            journal(MigrationState.SNAPSHOT_VERIFIED, recoveryManifestFingerprint = null),
            inventory(snapshotValid = true)
        ).blocked)
        assertTrue(policy.decide(
            journal(MigrationState.SNAPSHOT_VERIFIED, recoveryManifestFingerprint = "bad"),
            inventory(snapshotValid = true)
        ).blocked)
        assertTrue(policy.decide(
            journal(MigrationState.SNAPSHOT_VERIFIED, runId = "other-run"),
            inventory(snapshotValid = true)
        ).blocked)
        assertTrue(policy.decide(
            journal(MigrationState.SNAPSHOT_VERIFIED, recoveryManifestFingerprint = "e".repeat(64)),
            inventory(snapshotValid = true)
        ).blocked)
        assertTrue(policy.decide(
            journal(MigrationState.SNAPSHOT_VERIFIED),
            inventory(snapshotValid = false)
        ).blocked)
    }

    @Test
    fun verifiedSnapshotRequiresItsManifestBeforeWorkingCopy() {
        val safe = policy.decide(
            journal(MigrationState.SNAPSHOT_VERIFIED),
            inventory(snapshotValid = true)
        )
        assertEquals(RecoveryAction.CREATE_OR_REBUILD_WORKING_COPY, safe.action)
        assertEquals(setOf(ArtifactKind.WORKING_COPY), safe.mutableArtifacts)
        assertTrue(policy.decide(
            journal(MigrationState.SNAPSHOT_VERIFIED),
            inventory(snapshotValid = false)
        ).blocked)
    }

    @Test
    fun workingCopyCanStartExportOnlyWhenTempIsExplicitlyAbsent() {
        val safe = policy.decide(
            journal(MigrationState.WORKING_COPY_READY),
            inventory(workingValid = true)
        )
        assertEquals(RecoveryAction.START_EXPORT, safe.action)
        assertEquals(MigrationState.EXPORT_IN_PROGRESS, safe.nextState)
        assertTrue(policy.decide(
            journal(MigrationState.WORKING_COPY_READY),
            inventory(
                workingValid = true,
                artifacts = mapOf(ArtifactKind.ENCRYPTED_TEMP to Presence.PRESENT)
            )
        ).blocked)
    }

    @Test
    fun exportInProgressRestartsOnlyForAbsentOrExplicitlyInvalidTemp() {
        val absent = policy.decide(
            journal(MigrationState.EXPORT_IN_PROGRESS, tempFingerprint = null),
            inventory(workingValid = true)
        )
        assertEquals(RecoveryAction.REMOVE_OWNED_PARTIAL_TEMP_AND_RESTART_EXPORT, absent.action)

        val partial = policy.decide(
            journal(MigrationState.EXPORT_IN_PROGRESS),
            inventory(
                workingValid = true,
                tempValid = false,
                artifacts = encryptedTemp()
            )
        )
        assertEquals(RecoveryAction.REMOVE_OWNED_PARTIAL_TEMP_AND_RESTART_EXPORT, partial.action)

        assertTrue(policy.decide(
            journal(MigrationState.EXPORT_IN_PROGRESS),
            inventory(workingValid = true, tempValid = null, artifacts = encryptedTemp())
        ).blocked)
    }

    @Test
    fun completeTempDuringExportMustBeRevalidated() {
        val result = policy.decide(
            journal(MigrationState.EXPORT_IN_PROGRESS),
            inventory(workingValid = true, tempValid = true, artifacts = encryptedTemp())
        )
        assertEquals(RecoveryAction.REVALIDATE_FROM_OUTPUT_READY, result.action)
        assertEquals(MigrationState.OUTPUT_READY, result.nextState)
    }

    @Test
    fun outputReadyAndOutputValidatedRequirePresentFingerprintVerifiedTemp() {
        val ready = policy.decide(
            journal(MigrationState.OUTPUT_READY),
            inventory(tempValid = true, artifacts = encryptedTemp())
        )
        assertEquals(RecoveryAction.RUN_OUTPUT_VALIDATORS, ready.action)
        assertEquals(MigrationState.OUTPUT_VALIDATED, ready.nextState)

        val room = policy.decide(
            journal(MigrationState.OUTPUT_VALIDATED),
            inventory(tempValid = true, artifacts = encryptedTemp())
        )
        assertEquals(RecoveryAction.RUN_ROOM_STAGING_VALIDATION, room.action)
        assertEquals(setOf(ArtifactKind.ROOM_STAGING), room.mutableArtifacts)
        assertTrue(policy.decide(
            journal(MigrationState.OUTPUT_READY),
            inventory(tempValid = true)
        ).blocked)
        assertTrue(policy.decide(
            journal(MigrationState.OUTPUT_READY, tempFingerprint = null),
            inventory(tempValid = true, artifacts = encryptedTemp())
        ).blocked)
    }

    @Test
    fun roomAndBackupValidationRequireSnapshotSourceAndEncryptedTempEvidence() {
        val roomInventory = inventory(
            snapshotValid = true,
            tempValid = true,
            artifacts = encryptedTemp() + mapOf(ArtifactKind.ROOM_STAGING to Presence.PRESENT)
        )
        val room = policy.decide(journal(MigrationState.ROOM_VALIDATED), roomInventory)
        assertEquals(RecoveryAction.VERIFY_BACKUP_AND_PROMOTION_PRECONDITIONS, room.action)
        assertTrue(room.requiredEvidence.contains(RecoveryEvidence.SOURCE_SUPPORTED_AND_UNCHANGED))
        assertTrue(room.requiredEvidence.contains(RecoveryEvidence.SNAPSHOT_MANIFEST_VALID))
        assertTrue(room.requiredEvidence.contains(RecoveryEvidence.ENCRYPTED_TEMP_FINGERPRINT_VALID))

        val backup = policy.decide(
            journal(MigrationState.BACKUP_VERIFIED),
            inventory(snapshotValid = true, tempValid = true, artifacts = encryptedTemp())
        )
        assertEquals(RecoveryAction.WRITE_PROMOTION_INTENT, backup.action)
        assertTrue(policy.decide(
            journal(MigrationState.BACKUP_VERIFIED),
            inventory(
                sourceMatches = false,
                snapshotValid = true,
                tempValid = true,
                artifacts = encryptedTemp()
            )
        ).blocked)
    }

    @Test
    fun promotionIntentDistinguishesOriginalSourceFromAlreadyPromotedTarget() {
        val resume = policy.decide(
            journal(MigrationState.PROMOTION_INTENT),
            inventory(
                tempValid = true,
                finalValid = false,
                placementsClear = true,
                artifacts = encryptedTemp()
            )
        )
        assertEquals(RecoveryAction.RESUME_SIDECAR_QUARANTINE_OR_ATOMIC_REPLACE, resume.action)
        assertTrue(resume.mutableArtifacts.contains(ArtifactKind.SOURCE_MAIN))
        assertTrue(resume.mutableArtifacts.contains(ArtifactKind.QUARANTINE))

        val alreadyPromoted = policy.decide(
            journal(MigrationState.PROMOTION_INTENT),
            inventory(
                source = SourceKind.ENCRYPTED_OR_UNRECOGNIZED,
                tempValid = true,
                finalValid = true,
                placementsClear = true,
                artifacts = encryptedTemp()
            )
        )
        assertEquals(RecoveryAction.RECORD_PROMOTED_AND_VERIFY_FINAL_PATH, alreadyPromoted.action)
        assertEquals(MigrationState.PROMOTED, alreadyPromoted.nextState)

        assertTrue(policy.decide(
            journal(MigrationState.PROMOTION_INTENT),
            inventory(tempValid = true, finalValid = null, placementsClear = true, artifacts = encryptedTemp())
        ).blocked)
        assertTrue(policy.decide(
            journal(MigrationState.PROMOTION_INTENT),
            inventory(tempValid = true, finalValid = false, placementsClear = false, artifacts = encryptedTemp())
        ).blocked)
    }

    @Test
    fun promotedStateEitherVerifiesFinalOrRestoresFromVerifiedSnapshot() {
        val verify = policy.decide(
            journal(MigrationState.PROMOTED),
            inventory(
                source = SourceKind.ENCRYPTED_OR_UNRECOGNIZED,
                snapshotValid = true,
                finalValid = true
            )
        )
        assertEquals(RecoveryAction.VERIFY_FINAL_AND_COMMIT, verify.action)
        assertEquals(MigrationState.FINAL_VERIFIED, verify.nextState)

        val restore = policy.decide(
            journal(MigrationState.PROMOTED),
            inventory(
                source = SourceKind.MISSING,
                snapshotValid = true,
                finalValid = false,
                artifacts = mapOf(ArtifactKind.SOURCE_MAIN to Presence.ABSENT)
            )
        )
        assertEquals(RecoveryAction.WRITE_RESTORE_INTENT, restore.action)
        assertEquals(MigrationState.RESTORE_INTENT, restore.nextState)

        assertTrue(policy.decide(
            journal(MigrationState.PROMOTED),
            inventory(source = SourceKind.UNKNOWN, snapshotValid = true, finalValid = false)
        ).blocked)
    }

    @Test
    fun restoreIntentRequiresExplicitValidationOutcome() {
        val restored = policy.decide(
            journal(MigrationState.RESTORE_INTENT),
            inventory(
                source = SourceKind.SUPPORTED_PLAINTEXT,
                snapshotValid = true,
                restoredValid = true
            )
        )
        assertEquals(RecoveryAction.RECORD_RESTORED_FROM_BACKUP, restored.action)
        assertEquals(MigrationState.RESTORED_FROM_BACKUP, restored.nextState)

        val rebuild = policy.decide(
            journal(MigrationState.RESTORE_INTENT),
            inventory(
                source = SourceKind.MISSING,
                snapshotValid = true,
                restoredValid = false,
                placementsClear = true,
                artifacts = mapOf(ArtifactKind.SOURCE_MAIN to Presence.ABSENT)
            )
        )
        assertEquals(RecoveryAction.REBUILD_RESTORE_STAGING_AND_RESTORE, rebuild.action)
        assertTrue(rebuild.mutableArtifacts.contains(ArtifactKind.SOURCE_MAIN))
        assertTrue(rebuild.requiredEvidence.contains(RecoveryEvidence.SIDECAR_PLACEMENTS_UNAMBIGUOUS))

        assertTrue(policy.decide(
            journal(MigrationState.RESTORE_INTENT),
            inventory(snapshotValid = true, restoredValid = null)
        ).blocked)
    }

    @Test
    fun restoreIntentBlocksRebuildWhenSidecarPlacementIsAmbiguous() {
        listOf(false, null).forEach { placementIsClear ->
            val result = policy.decide(
                journal(MigrationState.RESTORE_INTENT),
                inventory(
                    source = SourceKind.MISSING,
                    snapshotValid = true,
                    restoredValid = false,
                    placementsClear = placementIsClear,
                    artifacts = mapOf(ArtifactKind.SOURCE_MAIN to Presence.ABSENT)
                )
            )
            assertEquals(RecoveryAction.BLOCK, result.action)
            assertTrue(result.mutableArtifacts.isEmpty())
        }
    }

    @Test
    fun restoreIntentAllowsRebuildOnlyWithUnambiguousSidecarPlacement() {
        val result = policy.decide(
            journal(MigrationState.RESTORE_INTENT),
            inventory(
                source = SourceKind.MISSING,
                snapshotValid = true,
                restoredValid = false,
                placementsClear = true,
                artifacts = mapOf(ArtifactKind.SOURCE_MAIN to Presence.ABSENT)
            )
        )
        assertEquals(RecoveryAction.REBUILD_RESTORE_STAGING_AND_RESTORE, result.action)
        assertTrue(result.requiredEvidence.contains(RecoveryEvidence.SIDECAR_PLACEMENTS_UNAMBIGUOUS))
        assertTrue(result.mutableArtifacts.contains(ArtifactKind.SOURCE_MAIN))
    }

    @Test
    fun restoredFromBackupRequiresVerifiedPlaintextSource() {
        val result = policy.decide(
            journal(MigrationState.RESTORED_FROM_BACKUP),
            inventory(restoredValid = true)
        )
        assertEquals(RecoveryAction.RETURN_RESTORED_FROM_BACKUP, result.action)
        assertTrue(policy.decide(
            journal(MigrationState.RESTORED_FROM_BACKUP),
            inventory(source = SourceKind.ENCRYPTED_OR_UNRECOGNIZED, restoredValid = true)
        ).blocked)
    }

    @Test
    fun finalVerifiedRequiresEncryptedFinalTargetAndValidSnapshot() {
        val result = policy.decide(
            journal(MigrationState.FINAL_VERIFIED),
            inventory(
                source = SourceKind.ENCRYPTED_OR_UNRECOGNIZED,
                snapshotValid = true,
                finalValid = true
            )
        )
        assertEquals(RecoveryAction.COMMIT_AND_BEGIN_CLEANUP, result.action)
        assertEquals(MigrationState.COMMITTED, result.nextState)
        assertTrue(policy.decide(
            journal(MigrationState.FINAL_VERIFIED),
            inventory(
                source = SourceKind.ENCRYPTED_OR_UNRECOGNIZED,
                snapshotValid = true,
                finalValid = false
            )
        ).blocked)
    }

    @Test
    fun committedAndCleanupPendingRetryOnlyWhenFinalTargetIsVerified() {
        listOf(MigrationState.COMMITTED, MigrationState.CLEANUP_PENDING).forEach { state ->
            val result = policy.decide(
                journal(state),
                inventory(
                    source = SourceKind.ENCRYPTED_OR_UNRECOGNIZED,
                    finalValid = true
                )
            )
            assertEquals(RecoveryAction.RETRY_OWNED_PLAINTEXT_CLEANUP_ONLY, result.action)
            assertEquals(MigrationState.CLEANUP_PENDING, result.nextState)
            assertEquals(
                setOf(
                    ArtifactKind.SNAPSHOT,
                    ArtifactKind.WORKING_COPY,
                    ArtifactKind.QUARANTINE,
                    ArtifactKind.DIGEST_SPOOL,
                    ArtifactKind.ROOM_STAGING
                ),
                result.mutableArtifacts
            )
        }
        assertTrue(policy.decide(
            journal(MigrationState.CLEANUP_PENDING),
            inventory(finalValid = false)
        ).blocked)
    }

    @Test
    fun cleanedClearsJournalOnlyAfterPlaintextAbsenceAndFinalTargetVerification() {
        val result = policy.decide(
            journal(MigrationState.CLEANED),
            inventory(
                source = SourceKind.ENCRYPTED_OR_UNRECOGNIZED,
                finalValid = true,
                ownedPlaintextAbsent = true
            )
        )
        assertEquals(RecoveryAction.CLEAR_JOURNAL_ONLY, result.action)
        assertTrue(result.requiredEvidence.contains(RecoveryEvidence.FINAL_TARGET_VALID))
        assertTrue(result.requiredEvidence.contains(RecoveryEvidence.OWNED_PLAINTEXT_ABSENT))

        assertTrue(policy.decide(
            journal(MigrationState.CLEANED),
            inventory(
                source = SourceKind.ENCRYPTED_OR_UNRECOGNIZED,
                finalValid = false,
                ownedPlaintextAbsent = true
            )
        ).blocked)
        assertTrue(policy.decide(
            journal(MigrationState.CLEANED),
            inventory(
                source = SourceKind.ENCRYPTED_OR_UNRECOGNIZED,
                finalValid = true,
                ownedPlaintextAbsent = null
            )
        ).blocked)
    }

    @Test
    fun blockedDecisionIsDeterministicAndNeverAuthorizesMutation() {
        val input = inventory(sourceMatches = false, snapshotValid = true)
        val first = policy.decide(journal(MigrationState.BACKUP_VERIFIED), input)
        assertEquals(first, policy.decide(journal(MigrationState.BACKUP_VERIFIED), input))
        assertEquals(RecoveryAction.BLOCK, first.action)
        assertTrue(first.mutableArtifacts.isEmpty())
    }
}
