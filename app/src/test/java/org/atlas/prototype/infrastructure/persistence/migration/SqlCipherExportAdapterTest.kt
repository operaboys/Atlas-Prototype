package org.atlas.prototype.infrastructure.persistence.migration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest

class SqlCipherExportAdapterTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    private val metadata = DatabaseMetadataInventory(4096, "UTF-8", 1, "delete", 17, 1096043603)

    @Test fun exportsWithExactLeaseArrayAndStrictResourceOrder() {
        val fixture = workingSnapshot()
        val target = File(temporaryFolder.root, "encrypted.db")
        val key = ByteArray(32) { (it + 1).toByte() }
        val lease = MigrationPassphraseLease(key)
        val driver = FakeDriver(metadata)

        val result = SqlCipherExportAdapter(driver).export(fixture, EncryptedTempTarget(target), lease)

        assertEquals(listOf(
            "open-source", "source-metadata", "source-integrity", "attach",
            "export-query", "cursor-move", "cursor-close", "detach", "source-close",
            "open-target", "restore-metadata", "target-integrity", "target-metadata", "target-close"
        ), driver.events)
        assertSameArray(key, driver.attachedKey)
        assertSameArray(key, driver.targetKey)
        assertEquals(metadata, result.metadata)
        assertEquals("encrypted-fixture", target.readText())
        assertTrue(result.fingerprint.length > 0)
        assertTrue(key.any { it.toInt() != 0 })
        lease.close()
    }

    @Test fun refusesExistingTargetWithoutOpeningDatabase() {
        val fixture = workingSnapshot()
        val target = File(temporaryFolder.root, "existing.db").apply { writeText("keep") }
        val driver = FakeDriver(metadata)
        expectFailure(SqlCipherExportFailureCode.TARGET_ALREADY_EXISTS) {
            SqlCipherExportAdapter(driver).export(fixture, EncryptedTempTarget(target), lease())
        }
        assertEquals("keep", target.readText())
        assertTrue(driver.events.isEmpty())
    }

    @Test fun rejectsChangedWorkingCopyBeforeCreatingTarget() {
        val fixture = workingSnapshot()
        fixture.mainDatabase.appendText("changed")
        val target = File(temporaryFolder.root, "encrypted.db")
        val driver = FakeDriver(metadata)
        expectFailure(SqlCipherExportFailureCode.INVALID_WORKING_SNAPSHOT) {
            SqlCipherExportAdapter(driver).export(fixture, EncryptedTempTarget(target), lease())
        }
        assertFalse(target.exists())
        assertTrue(driver.events.isEmpty())
    }

    @Test fun attachFailureClosesSourceAndPreservesPartialTarget() {
        val fixture = workingSnapshot()
        val target = File(temporaryFolder.root, "encrypted.db")
        val driver = FakeDriver(metadata, failAt = "attach")
        expectFailure(SqlCipherExportFailureCode.ATTACH_FAILED) {
            SqlCipherExportAdapter(driver).export(fixture, EncryptedTempTarget(target), lease())
        }
        assertEquals(listOf("open-source", "source-metadata", "source-integrity", "attach", "source-close"), driver.events)
        assertTrue(target.isFile)
        assertFalse(driver.events.contains("open-target"))
    }

    @Test fun cursorCloseFailureStillDetachesAndClosesSource() {
        val fixture = workingSnapshot()
        val target = File(temporaryFolder.root, "encrypted.db")
        val driver = FakeDriver(metadata, failAt = "cursor-close")
        expectFailure(SqlCipherExportFailureCode.EXPORT_CURSOR_CLOSE_FAILED) {
            SqlCipherExportAdapter(driver).export(fixture, EncryptedTempTarget(target), lease())
        }
        assertEquals(listOf(
            "open-source", "source-metadata", "source-integrity", "attach",
            "export-query", "cursor-move", "cursor-close", "detach", "source-close"
        ), driver.events)
        assertTrue(target.isFile)
        assertFalse(driver.events.contains("open-target"))
    }

    @Test fun missingExportResultStillClosesCursorDetachesAndClosesSource() {
        val fixture = workingSnapshot()
        val target = File(temporaryFolder.root, "encrypted.db")
        val driver = FakeDriver(metadata, exportHasRow = false)
        expectFailure(SqlCipherExportFailureCode.EXPORT_RESULT_MISSING) {
            SqlCipherExportAdapter(driver).export(fixture, EncryptedTempTarget(target), lease())
        }
        assertTrue(driver.events.contains("cursor-close"))
        assertTrue(driver.events.contains("detach"))
        assertTrue(driver.events.contains("source-close"))
        assertFalse(driver.events.contains("open-target"))
        assertTrue(target.isFile)
    }

    @Test fun detachFailureStillClosesSourceAndBlocksTargetOpen() {
        val fixture = workingSnapshot()
        val target = File(temporaryFolder.root, "encrypted.db")
        val driver = FakeDriver(metadata, failAt = "detach")
        expectFailure(SqlCipherExportFailureCode.DETACH_FAILED) {
            SqlCipherExportAdapter(driver).export(fixture, EncryptedTempTarget(target), lease())
        }
        assertTrue(driver.events.contains("source-close"))
        assertFalse(driver.events.contains("open-target"))
        assertTrue(target.isFile)
    }

    @Test fun sourceCloseFailureBlocksTargetOpen() {
        val fixture = workingSnapshot()
        val target = File(temporaryFolder.root, "encrypted.db")
        val driver = FakeDriver(metadata, failAt = "source-close")
        expectFailure(SqlCipherExportFailureCode.SOURCE_CLOSE_FAILED) {
            SqlCipherExportAdapter(driver).export(fixture, EncryptedTempTarget(target), lease())
        }
        assertFalse(driver.events.contains("open-target"))
        assertTrue(target.isFile)
    }

    @Test fun metadataMismatchClosesTargetAndDoesNotReturnArtifact() {
        val fixture = workingSnapshot()
        val target = File(temporaryFolder.root, "encrypted.db")
        val driver = FakeDriver(metadata, targetMetadata = metadata.copy(userVersion = 18))
        expectFailure(SqlCipherExportFailureCode.METADATA_MISMATCH) {
            SqlCipherExportAdapter(driver).export(fixture, EncryptedTempTarget(target), lease())
        }
        assertEquals("target-close", driver.events.last())
        assertTrue(target.isFile)
    }

    @Test fun targetCloseFailurePreventsOutputFingerprinting() {
        val fixture = workingSnapshot()
        val target = File(temporaryFolder.root, "encrypted.db")
        val fileOps = CountingFileOps()
        val driver = FakeDriver(metadata, failAt = "target-close")
        expectFailure(SqlCipherExportFailureCode.TARGET_CLOSE_FAILED) {
            SqlCipherExportAdapter(driver, fileOps).export(fixture, EncryptedTempTarget(target), lease())
        }
        assertEquals(1, fileOps.fingerprintCalls) // Working snapshot only.
        assertTrue(target.isFile)
    }

    private fun lease() = MigrationPassphraseLease(ByteArray(32) { 1 })

    private fun assertSameArray(expected: ByteArray, actual: ByteArray?) {
        assertTrue("Passphrase array identity must be preserved", expected === actual)
    }

    private fun workingSnapshot(): WorkingSnapshot {
        val directory = temporaryFolder.newFolder()
        val main = File(directory, "source.db").apply { writeText("plaintext-fixture") }
        val artifact = SnapshotArtifact(main.name, main.length(), sha256(main.readBytes()))
        val canonical = artifact.fileName + "\u0000" + artifact.length + "\u0000" + artifact.sha256
        val manifestHash = sha256(canonical.toByteArray())
        return WorkingSnapshot(directory, main, emptyList(), SnapshotManifest(1, "test-run", listOf(artifact), manifestHash))
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            "%02x".format(it.toInt() and 0xff)
        }

    private fun expectFailure(code: SqlCipherExportFailureCode, block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected $code")
        } catch (error: SqlCipherExportException) {
            assertEquals(code, error.code)
        }
    }

    private class FakeDriver(
        private val sourceMetadata: DatabaseMetadataInventory,
        private val failAt: String? = null,
        private val exportHasRow: Boolean = true,
        private val targetMetadata: DatabaseMetadataInventory = sourceMetadata
    ) : SqlCipherExportDriver {
        val events = mutableListOf<String>()
        var attachedKey: ByteArray? = null
        var targetKey: ByteArray? = null

        override fun openPlaintext(path: String): SqlCipherExportConnection {
            event("open-source")
            return FakeConnection(false)
        }

        override fun openEncrypted(path: String, passphrase: ByteArray): SqlCipherExportConnection {
            event("open-target")
            targetKey = passphrase
            return FakeConnection(true)
        }

        private fun event(name: String) {
            events += name
            if (failAt == name) throw IOException("injected")
        }

        private inner class FakeConnection(private val encrypted: Boolean) : SqlCipherExportConnection {
            override fun readMetadata(): DatabaseMetadataInventory {
                event(if (encrypted) "target-metadata" else "source-metadata")
                return if (encrypted) targetMetadata else sourceMetadata
            }
            override fun verifyIntegrity() = event(if (encrypted) "target-integrity" else "source-integrity")
            override fun attachEncrypted(targetPath: String, passphrase: ByteArray) {
                event("attach")
                attachedKey = passphrase
                File(targetPath).writeText("encrypted-fixture")
            }
            override fun queryExport(): SqlCipherExportCursor {
                event("export-query")
                return object : SqlCipherExportCursor {
                    override fun moveToFirst(): Boolean {
                        event("cursor-move")
                        return exportHasRow
                    }
                    override fun close() = event("cursor-close")
                }
            }
            override fun detachEncrypted() = event("detach")
            override fun restoreMetadata(metadata: DatabaseMetadataInventory) = event("restore-metadata")
            override fun close() = event(if (encrypted) "target-close" else "source-close")
        }
    }

    private class CountingFileOps : SqlCipherExportFileOps by AndroidSqlCipherExportFileOps() {
        var fingerprintCalls = 0
        override fun fingerprint(file: File): FileFingerprint {
            fingerprintCalls++
            return AndroidSqlCipherExportFileOps().fingerprint(file)
        }
    }
}
