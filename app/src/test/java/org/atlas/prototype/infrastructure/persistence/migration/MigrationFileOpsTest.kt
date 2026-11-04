package org.atlas.prototype.infrastructure.persistence.migration

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MigrationFileOpsTest {

    private data class Fixture(
        val root: File,
        val layout: MigrationFileLayout,
        val ops: FileSystemMigrationFileOps
    )

    private fun fixture(): Fixture {
        val root = Files.createTempDirectory("atlas-file-ops-test").toFile()
        val paths = ArtifactKind.entries
            .filter { it != ArtifactKind.UNKNOWN }
            .associateWith { kind -> File(root, "\${kind.name.lowercase()}.artifact") }
        return Fixture(
            root = root,
            layout = MigrationFileLayout(root, paths),
            ops = FileSystemMigrationFileOps(root)
        )
    }

    private fun Fixture.write(kind: ArtifactKind, bytes: ByteArray): File {
        val file = layout.artifactPaths.getValue(kind)
        file.writeBytes(bytes)
        return file
    }

    @Test
    fun inventoryReportsMainAndSidecarsAndFingerprintsRegularFiles() {
        val fixture = fixture()
        try {
            val sqliteHeader = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
            val mainBytes = sqliteHeader + byteArrayOf(1, 2, 3)
            fixture.write(ArtifactKind.SOURCE_MAIN, mainBytes)
            fixture.write(ArtifactKind.SOURCE_WAL, byteArrayOf(4, 5))
            fixture.write(ArtifactKind.SOURCE_JOURNAL, byteArrayOf(6))

            val inventory = fixture.ops.inventory(fixture.layout)

            assertEquals(SourceKind.SUPPORTED_PLAINTEXT, inventory.sourceKind)
            assertEquals(KeyMetadataStatus.UNKNOWN, inventory.keyMetadata)
            assertEquals(Presence.PRESENT, inventory.artifacts[ArtifactKind.SOURCE_MAIN])
            assertEquals(Presence.PRESENT, inventory.artifacts[ArtifactKind.SOURCE_WAL])
            assertEquals(Presence.PRESENT, inventory.artifacts[ArtifactKind.SOURCE_JOURNAL])
            assertEquals(Presence.ABSENT, inventory.artifacts[ArtifactKind.SNAPSHOT])
            assertEquals(Presence.ABSENT, inventory.artifacts[ArtifactKind.UNKNOWN])
            assertFalse(inventory.unknownArtifacts)

            val fingerprint = inventory.fileFingerprints.getValue(ArtifactKind.SOURCE_MAIN)
            assertEquals(MigrationFileType.REGULAR_FILE, fingerprint.fileType)
            assertEquals(mainBytes.size.toLong(), fingerprint.length)
            val expectedHash = MessageDigest.getInstance("SHA-256")
                .digest(mainBytes)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            assertEquals(expectedHash, fingerprint.sha256)
        } finally {
            fixture.root.deleteRecursively()
        }
    }

    @Test
    fun fingerprintUsesSha256AndDoesNotModifyTheFile() {
        val fixture = fixture()
        try {
            val file = fixture.write(ArtifactKind.SOURCE_MAIN, "abc".toByteArray())
            val before = file.readBytes()

            val fingerprint = fixture.ops.fingerprint(file)

            assertEquals(MigrationFileType.REGULAR_FILE, fingerprint.fileType)
            assertEquals(3L, fingerprint.length)
            assertEquals(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                fingerprint.sha256
            )
            assertTrue(before.contentEquals(file.readBytes()))
        } finally {
            fixture.root.deleteRecursively()
        }
    }

    @Test
    fun unknownRootEntryIsPreservedAndBlocksACompleteInventory() {
        val fixture = fixture()
        try {
            val unknown = File(fixture.root, "unexpected.sidecar")
            unknown.writeText("leave-me")

            val inventory = fixture.ops.inventory(fixture.layout)

            assertTrue(inventory.unknownArtifacts)
            assertEquals(Presence.PRESENT, inventory.artifacts[ArtifactKind.UNKNOWN])
            assertEquals("leave-me", unknown.readText())
        } finally {
            fixture.root.deleteRecursively()
        }
    }

    @Test
    fun expectedSymlinkIsReportedUnknownWithoutFollowingItsTarget() {
        val fixture = fixture()
        val outside = Files.createTempFile("atlas-outside", ".db").toFile()
        try {
            outside.writeText("outside")
            val link = fixture.layout.artifactPaths.getValue(ArtifactKind.SOURCE_WAL)
            Files.createSymbolicLink(link.toPath(), outside.toPath())

            val inventory = fixture.ops.inventory(fixture.layout)

            assertTrue(inventory.unknownArtifacts)
            assertEquals(Presence.UNKNOWN, inventory.artifacts[ArtifactKind.SOURCE_WAL])
            assertEquals("outside", outside.readText())
        } finally {
            fixture.root.deleteRecursively()
            outside.delete()
        }
    }

    @Test
    fun pathTraversalOutsideTheSuppliedRootIsRejected() {
        val fixture = fixture()
        val outside = File(fixture.root.parentFile, "atlas-outside-artifact")
        try {
            val escaped = fixture.layout.artifactPaths.toMutableMap()
            escaped[ArtifactKind.SOURCE_MAIN] = File(fixture.root, "../\${outside.name}")
            val invalidLayout = fixture.layout.copy(artifactPaths = escaped)

            val error = try {
                fixture.ops.inventory(invalidLayout)
                null
            } catch (failure: MigrationFileOpsException) {
                failure
            }

            assertEquals(MigrationFileOpsFailureCode.PATH_OUTSIDE_ROOT, error?.code)
        } finally {
            fixture.root.deleteRecursively()
            outside.delete()
        }
    }

    @Test
    fun sourceWithNonSqliteHeaderIsClassifiedAsEncryptedOrUnrecognized() {
        val fixture = fixture()
        try {
            fixture.write(ArtifactKind.SOURCE_MAIN, "not-a-sqlite-database".toByteArray())

            val inventory = fixture.ops.inventory(fixture.layout)

            assertEquals(SourceKind.ENCRYPTED_OR_UNRECOGNIZED, inventory.sourceKind)
        } finally {
            fixture.root.deleteRecursively()
        }
    }

    @Test
    fun fingerprintRejectsSymlinksAndNonRegularFiles() {
        val fixture = fixture()
        val outside = Files.createTempFile("atlas-fingerprint-target", ".db").toFile()
        try {
            outside.writeText("target")
            val link = fixture.layout.artifactPaths.getValue(ArtifactKind.SOURCE_MAIN)
            Files.createSymbolicLink(link.toPath(), outside.toPath())

            val symlinkError = try {
                fixture.ops.fingerprint(link)
                null
            } catch (failure: MigrationFileOpsException) {
                failure
            }
            assertEquals(MigrationFileOpsFailureCode.SYMLINK_NOT_ALLOWED, symlinkError?.code)

            val directory = File(fixture.root, "directory")
            assertTrue(directory.mkdir())
            val directoryError = try {
                fixture.ops.fingerprint(directory)
                null
            } catch (failure: MigrationFileOpsException) {
                failure
            }
            assertEquals(MigrationFileOpsFailureCode.NOT_REGULAR_FILE, directoryError?.code)
        } finally {
            fixture.root.deleteRecursively()
            outside.delete()
        }
    }

    @Test
    fun inventoryRejectsIncompleteArtifactPathMaps() {
        val fixture = fixture()
        try {
            val incomplete = fixture.layout.copy(
                artifactPaths = fixture.layout.artifactPaths - ArtifactKind.SOURCE_JOURNAL
            )
            val error = try {
                fixture.ops.inventory(incomplete)
                null
            } catch (failure: MigrationFileOpsException) {
                failure
            }
            assertEquals(MigrationFileOpsFailureCode.INVALID_LAYOUT, error?.code)
        } finally {
            fixture.root.deleteRecursively()
        }
    }
}
