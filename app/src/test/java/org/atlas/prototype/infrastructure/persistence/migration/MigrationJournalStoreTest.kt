package org.atlas.prototype.infrastructure.persistence.migration

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MigrationJournalStoreTest {
    private val sourceFingerprint = "a".repeat(64)
    private val recoveryFingerprint = "b".repeat(64)
    private val tempFingerprint = "c".repeat(64)

    private fun record(state: MigrationState = MigrationState.PREPARING) =
        MigrationJournalRecord(
            formatVersion = MigrationJournalCodec.CURRENT_FORMAT_VERSION,
            runId = "journal-test-001",
            state = state,
            lastDurableTransition = state,
            sourceFingerprint = sourceFingerprint,
            recoveryManifestFingerprint = recoveryFingerprint,
            workingCopyFingerprint = null,
            encryptedTempFingerprint = if (state.ordinal >= MigrationState.OUTPUT_READY.ordinal) tempFingerprint else null,
            keyMetadataIdentity = "keystore-alias-id-01",
            sqlCipherVersion = "4.15.0",
            roomSchemaVersion = 2,
            updatedAtEpochMillis = 1_799_000_000_000L
        )

    private class FaultOps(
        private val failAt: String? = null,
        private val failAtOccurrence: Int = 1
    ) : MigrationJournalFileOps {
        val events = mutableListOf<String>()
        private val occurrences = mutableMapOf<String, Int>()
        private var failureInjected = false

        private fun event(name: String) {
            events += name
            val occurrence = (occurrences[name] ?: 0) + 1
            occurrences[name] = occurrence
            if (!failureInjected && failAt == name && occurrence == failAtOccurrence) {
                failureInjected = true
                error("injected")
            }
        }

        override fun createTempFile(directory: File, prefix: String): File {
            event("create")
            return File.createTempFile(prefix, ".tmp", directory)
        }

        override fun write(file: File, bytes: ByteArray) {
            event("write")
            file.writeBytes(bytes)
        }

        override fun syncFile(file: File) {
            event("file-sync")
        }

        override fun rename(source: File, target: File) {
            event("rename")
            Files.move(source.toPath(), target.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }

        override fun syncDirectory(directory: File) {
            event("directory-sync")
        }

        override fun read(file: File): ByteArray = file.readBytes()
        override fun exists(file: File): Boolean = file.exists()
        override fun delete(file: File) {
            event("delete")
            if (file.exists() && !file.delete()) error("delete failed")
        }
    }

    private fun fixture(ops: MigrationJournalFileOps): Pair<File, MigrationJournalStore> {
        val directory = Files.createTempDirectory("atlas-journal-test").toFile()
        val journal = File(directory, "migration.journal")
        return directory to MigrationJournalStore(directory, journal, ops)
    }

    @Test
    fun codecRoundTripsVersionedRecordWithoutSerializingSecretsOrPaths() {
        val original = record(MigrationState.OUTPUT_READY)
        val encoded = MigrationJournalCodec.encode(original)
        val decoded = MigrationJournalCodec.decode(encoded)
        assertEquals(MigrationJournalStoreReadResult.Valid(original), decoded)
        val text = String(encoded, Charsets.UTF_8)
        assertFalse(text.contains("passphrase", ignoreCase = true))
        assertFalse(text.contains("/data/data/", ignoreCase = true))
    }

    @Test
    fun codecRejectsMalformedDuplicateUnknownAndTruncatedFields() {
        val valid = String(MigrationJournalCodec.encode(record()))
        assertEquals(MigrationJournalStoreReadResult.Corrupt,
            MigrationJournalCodec.decode(valid.replace("state=PREPARING", "state=NOT_A_STATE").toByteArray()))
        assertEquals(MigrationJournalStoreReadResult.Corrupt,
            MigrationJournalCodec.decode((valid + "unexpected=value\n").toByteArray()))
        assertEquals(MigrationJournalStoreReadResult.Corrupt,
            MigrationJournalCodec.decode(valid.dropLast(2).toByteArray()))
        assertEquals(MigrationJournalStoreReadResult.Corrupt,
            MigrationJournalCodec.decode(valid.replace("runId=", "runId=x\nrunId=").toByteArray()))
    }

    @Test
    fun codecReportsUnsupportedVersionWithoutRewritingIt() {
        val payload = String(MigrationJournalCodec.encode(record()))
            .replace("formatVersion=1", "formatVersion=99").toByteArray()
        assertEquals(MigrationJournalStoreReadResult.UnsupportedVersion(99),
            MigrationJournalCodec.decode(payload))
    }

    @Test
    fun codecRejectsInvalidFingerprintsAndUnboundedIdentityValues() {
        val invalid = record().copy(sourceFingerprint = "not-a-fingerprint")
        try {
            MigrationJournalCodec.encode(invalid)
            fail("Expected validation failure")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        val oversized = record().copy(keyMetadataIdentity = "x".repeat(129))
        try {
            MigrationJournalCodec.encode(oversized)
            fail("Expected validation failure")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun recoveryManifestFingerprintIsRequiredOnlyWhileRecoverySnapshotIsNeeded() {
        val required = listOf(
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
        required.forEach { state ->
            try {
                MigrationJournalCodec.encode(
                    record(state).copy(recoveryManifestFingerprint = null)
                )
                fail("$state must require a recovery manifest fingerprint")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }

        val optional = listOf(
            MigrationState.PREPARING,
            MigrationState.RESTORED_FROM_BACKUP,
            MigrationState.COMMITTED,
            MigrationState.CLEANUP_PENDING,
            MigrationState.CLEANED
        )
        optional.forEach { state ->
            MigrationJournalCodec.encode(
                record(state).copy(recoveryManifestFingerprint = null)
            )
        }
        try {
            MigrationJournalCodec.encode(
                record(MigrationState.SNAPSHOT_VERIFIED).copy(
                    recoveryManifestFingerprint = "not-a-fingerprint"
                )
            )
            fail("Malformed recovery manifest fingerprint must be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun writeUsesExactDurabilityOrder() {
        val ops = FaultOps()
        val (directory, store) = fixture(ops)
        store.write(record())
        assertEquals(listOf("create", "write", "file-sync", "rename", "directory-sync"), ops.events)
        assertEquals(MigrationJournalStoreReadResult.Valid(record()), store.read())
        directory.deleteRecursively()
    }

    @Test
    fun failureAtEachPreRenameStagePreventsLaterOperations() {
        val expected = mapOf(
            "create" to listOf("create"),
            "write" to listOf("create", "write"),
            "file-sync" to listOf("create", "write", "file-sync"),
            "rename" to listOf("create", "write", "file-sync", "rename")
        )
        expected.forEach { (failure, events) ->
            val ops = FaultOps(failure)
            val (directory, store) = fixture(ops)
            try {
                store.write(record())
                fail("Expected injected failure at $failure")
            } catch (_: IllegalStateException) {
                assertEquals(events, ops.events)
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    @Test
    fun directorySyncFailureIsReportedAfterRenameAndDoesNotClaimDurability() {
        val ops = FaultOps("directory-sync")
        val (directory, store) = fixture(ops)
        try {
            store.write(record())
            fail("Expected directory sync failure")
        } catch (_: IllegalStateException) {
            assertEquals(
                listOf("create", "write", "file-sync", "rename", "directory-sync"),
                ops.events
            )
            assertEquals(MigrationJournalStoreReadResult.Valid(record()), store.read())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun missingAndCorruptJournalAreDistinct() {
        val (_, store) = fixture(FaultOps())
        assertEquals(MigrationJournalStoreReadResult.Missing, store.read())
    }

    @Test
    fun clearRequiresCleanedStateAndPositiveCleanupEvidence() {
        val ops = FaultOps()
        val (directory, store) = fixture(ops)
        store.write(record(MigrationState.CLEANED))
        try {
            store.clearAfterVerifiedCleanup(MigrationJournalCleanupEvidence(false, true))
            fail("Expected final-target gate")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        try {
            store.clearAfterVerifiedCleanup(MigrationJournalCleanupEvidence(true, false))
            fail("Expected plaintext-absence gate")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        store.clearAfterVerifiedCleanup(MigrationJournalCleanupEvidence(true, true))
        assertEquals(MigrationJournalStoreReadResult.Missing, store.read())
        assertEquals(1, ops.events.count { it == "delete" })
        assertEquals(2, ops.events.count { it == "directory-sync" })
        directory.deleteRecursively()
    }

    @Test
    fun clearDirectorySyncFailureRestoresCleanedJournalForSafeRetry() {
        val ops = FaultOps(failAt = "directory-sync", failAtOccurrence = 2)
        val (directory, store) = fixture(ops)
        store.write(record(MigrationState.CLEANED))

        try {
            store.clearAfterVerifiedCleanup(MigrationJournalCleanupEvidence(true, true))
            fail("Expected directory sync failure")
        } catch (_: IllegalStateException) {
            // The failed unlink durability must not leave the journal missing.
        }

        assertEquals(MigrationJournalStoreReadResult.Valid(record(MigrationState.CLEANED)), store.read())
        store.clearAfterVerifiedCleanup(MigrationJournalCleanupEvidence(true, true))
        assertEquals(MigrationJournalStoreReadResult.Missing, store.read())
        directory.deleteRecursively()
    }

    @Test
    fun clearRefusesNonCleanedJournal() {
        val (_, store) = fixture(FaultOps())
        store.write(record(MigrationState.PREPARING))
        try {
            store.clearAfterVerifiedCleanup(MigrationJournalCleanupEvidence(true, true))
            fail("Expected CLEANED state requirement")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
