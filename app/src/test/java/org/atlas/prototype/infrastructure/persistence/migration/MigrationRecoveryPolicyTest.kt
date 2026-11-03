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
        sourceMatches: Boolean? = null,
        snapshotValid: Boolean? = null,
        workingValid: Boolean? = null,
        tempValid: Boolean? = null,
        finalValid: Boolean? = null,
        restoredValid: Boolean? = null,
        placementsClear: Boolean? = null,
        ownedPlaintextAbsent: Boolean? = null,
    ): ArtifactInventory {
        val observed = ArtifactKind.entries.associateWith { Presence.ABSENT }.toMutableMap()
        observed[ArtifactKind.SOURCE_MAIN] = Presence.PRESENT
        observed.putAll(artifacts)
        return ArtifactInventory(source, key, observed, unknown, sourceMatches, snapshotValid, workingValid, tempValid, finalValid, restoredValid, placementsClear, ownedPlaintextAbsent)
    }

    private fun journal(state: MigrationState) = JournalReadResult.Valid(
        MigrationJournal(MigrationRecoveryPolicy.FORMAT_VERSION, "test-run", state, "source-fp", "target-fp")
    )

    @Test fun missingJournalWithSupportedCleanSourceReturnsIdle() {
        val result = policy.decide(JournalReadResult.Missing, inventory())
        assertEquals(RecoveryAction.CLEAN_IDLE, result.action)
        assertFalse(result.blocked)
        assertTrue(result.requiredEvidence.contains(RecoveryEvidence.KEY_METADATA_CONSISTENT))
    }

    @Test fun missingJournalWithMigrationArtifactBlocksWithoutMutation() {
        val result = policy.decide(JournalReadResult.Missing, inventory(artifacts = mapOf(ArtifactKind.SNAPSHOT to Presence.PRESENT)))
        assertEquals(RecoveryAction.BLOCK, result.action)
        assertTrue(result.mutableArtifacts.isEmpty())
    }

    @Test fun encryptedOrUnknownSourceAndMissingKeyMetadataBlocks() {
        assertTrue(policy.decide(JournalReadResult.Missing, inventory(source = SourceKind.ENCRYPTED_OR_UNRECOGNIZED)).blocked)
        assertTrue(policy.decide(JournalReadResult.Missing, inventory(key = KeyMetadataStatus.MISSING)).blocked)\n        assertTrue(policy.decide(JournalReadResult.Missing, inventory(artifacts = mapOf(ArtifactKind.SOURCE_MAIN to Presence.ABSENT))).blocked)
    }

    @Test fun corruptAndUnsupportedJournalsFailClosed() {
        assertEquals(RecoveryDiagnostic.JOURNAL_CORRUPT, policy.decide(JournalReadResult.Corrupt, inventory()).diagnostic)
        assertEquals(RecoveryDiagnostic.VERSION_UNSUPPORTED, policy.decide(JournalReadResult.UnsupportedVersion(77), inventory()).diagnostic)
    }

    @Test fun unknownArtifactsBlockEveryState() {
        assertTrue(policy.decide(journal(MigrationState.PREPARING), inventory(unknown = true)).blocked)
        assertTrue(policy.decide(journal(MigrationState.PREPARING), inventory(artifacts = mapOf(ArtifactKind.UNKNOWN to Presence.PRESENT))).blocked)\n        assertTrue(policy.decide(journal(MigrationState.PREPARING), inventory(artifacts = mapOf(ArtifactKind.ENCRYPTED_TEMP to Presence.UNKNOWN))).blocked)
    }

    @Test fun preparingOnlyDiscardsIncompleteSnapshotWhenSourceStillMatches() {
        val safe = policy.decide(journal(MigrationState.PREPARING), inventory(sourceMatches = true, snapshotValid = false))
        assertEquals(RecoveryAction.DISCARD_INCOMPLETE_SNAPSHOT_AND_RESTART_CAPTURE, safe.action)
        assertEquals(setOf(ArtifactKind.SNAPSHOT), safe.mutableArtifacts)
        assertTrue(policy.decide(journal(MigrationState.PREPARING), inventory(sourceMatches = false, snapshotValid = false)).blocked)
        assertTrue(policy.decide(journal(MigrationState.PREPARING), inventory(sourceMatches = null, snapshotValid = false)).blocked)
    }

    @Test fun verifiedSnapshotRequiresManifestBeforeWorkingCopy() {
        assertEquals(RecoveryAction.CREATE_OR_REBUILD_WORKING_COPY, policy.decide(journal(MigrationState.SNAPSHOT_VERIFIED), inventory(snapshotValid = true)).action)
        assertTrue(policy.decide(journal(MigrationState.SNAPSHOT_VERIFIED), inventory(snapshotValid = false)).blocked)
    }

    @Test fun workingCopyCanStartExportOnlyWhenTempIsAbsent() {
        val result = policy.decide(journal(MigrationState.WORKING_COPY_READY), inventory(workingValid = true, artifacts = mapOf(ArtifactKind.ENCRYPTED_TEMP to Presence.ABSENT)))
        assertEquals(RecoveryAction.START_EXPORT, result.action)
        assertEquals(MigrationState.EXPORT_IN_PROGRESS, result.nextState)
        assertTrue(policy.decide(journal(MigrationState.WORKING_COPY_READY), inventory(workingValid = false)).blocked)
    }

    @Test fun cleanupPendingOnlyRetriesCleanupForVerifiedFinalTarget() {
        val result = policy.decide(journal(MigrationState.CLEANUP_PENDING), inventory(finalValid = true))
        assertEquals(RecoveryAction.RETRY_OWNED_PLAINTEXT_CLEANUP_ONLY, result.action)
        assertEquals(MigrationState.CLEANUP_PENDING, result.nextState)
        assertTrue(policy.decide(journal(MigrationState.CLEANUP_PENDING), inventory(finalValid = false)).blocked)
    }

    @Test fun cleanedOnlyClearsJournalWhenOwnedPlaintextIsAbsent() {
        assertEquals(RecoveryAction.CLEAR_JOURNAL_ONLY, policy.decide(journal(MigrationState.CLEANED), inventory(ownedPlaintextAbsent = true)).action)
        assertTrue(policy.decide(journal(MigrationState.CLEANED), inventory(ownedPlaintextAbsent = false)).blocked)
    }

    @Test fun decisionsAreDeterministicAndBlockedDecisionMutatesNothing() {
        val input = inventory(sourceMatches = false, snapshotValid = true)
        val first = policy.decide(journal(MigrationState.BACKUP_VERIFIED), input)
        assertEquals(first, policy.decide(journal(MigrationState.BACKUP_VERIFIED), input))
        assertEquals(RecoveryAction.BLOCK, first.action)
        assertTrue(first.mutableArtifacts.isEmpty())
    }

    @Test fun invalidJournalIdentityBlocks() {
        val bad = JournalReadResult.Valid(MigrationJournal(1, "", MigrationState.PREPARING, null, null))
        assertTrue(policy.decide(bad, inventory()).blocked)
    }
}
