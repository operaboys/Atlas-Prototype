package org.atlas.prototype.infrastructure.persistence.migration

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

class SourceSnapshotterTest {
    @Test fun capturesMainAndWalButExcludesShm() {
        val f = Fixture()
        try {
            f.main.writeText("main"); f.wal.writeText("wal"); f.shm.writeText("shm")
            val result = f.snapshotter().capture(f.sourceSet(), "run-01", lease())
            assertEquals(2, result.manifest.artifacts.size)
            assertTrue(File(result.directory, f.main.name).isFile)
            assertTrue(File(result.directory, f.wal.name).isFile)
            assertFalse(File(result.directory, f.shm.name).exists())
        } finally { f.root.deleteRecursively() }
    }

    @Test fun blocksWalAndRollbackJournalTogether() {
        val f = Fixture()
        try {
            f.main.writeText("main"); f.wal.writeText("wal"); f.journal.writeText("journal")
            val error = failure { f.snapshotter().capture(f.sourceSet(), "run-02", lease()) }
            assertEquals(SourceSnapshotFailureCode.UNSUPPORTED_SIDECARS, error.code)
        } finally { f.root.deleteRecursively() }
    }

    @Test fun blocksUnknownSidecarAndPreservesIt() {
        val f = Fixture()
        try {
            f.main.writeText("main")
            val unknown = File(f.source, f.main.name + "-unexpected")
            unknown.writeText("keep")
            val error = failure { f.snapshotter().capture(f.sourceSet(), "run-03", lease()) }
            assertEquals(SourceSnapshotFailureCode.UNKNOWN_SIDECAR, error.code)
            assertEquals("keep", unknown.readText())
        } finally { f.root.deleteRecursively() }
    }

    @Test fun createsIndependentWorkingCopyAndRejectsTamperedSnapshot() {
        val f = Fixture()
        try {
            f.main.writeText("main"); f.wal.writeText("wal")
            val ops = TestOps()
            val snapshotter = f.snapshotter(ops)
            val snapshot = snapshotter.capture(f.sourceSet(), "run-04", lease())
            val working = snapshotter.createWorkingCopy(snapshot, "run-04")
            assertNotEquals(snapshot.directory.canonicalPath, working.directory.canonicalPath)
            assertEquals("main", working.mainDatabase.readText())
            assertEquals("wal", working.sidecarFiles.single().readText())
            File(snapshot.directory, f.main.name).writeText("changed")
            val error = failure { snapshotter.createWorkingCopy(snapshot, "run-05") }
            assertEquals(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED, error.code)
        } finally { f.root.deleteRecursively() }
    }

    @Test fun persistsAndReloadsManifestAgainstJournalFingerprint() {
        val f = Fixture()
        try {
            f.main.writeText("main")
            f.wal.writeText("wal")
            val snapshotter = f.snapshotter()
            val captured = snapshotter.capture(f.sourceSet(), "run-07", lease())

            val reloaded = snapshotter.loadVerifiedSnapshot(
                captured.directory,
                "run-07",
                captured.manifest.fingerprint
            )
            assertEquals(captured.manifest, reloaded.manifest)
            assertEquals(captured.directory.canonicalPath, reloaded.directory.canonicalPath)

            val mismatch = failure {
                snapshotter.loadVerifiedSnapshot(captured.directory, "run-07", "0".repeat(64))
            }
            assertEquals(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED, mismatch.code)

            File(captured.directory, f.main.name).writeText("tampered")
            val tampered = failure {
                snapshotter.loadVerifiedSnapshot(captured.directory, "run-07", captured.manifest.fingerprint)
            }
            assertEquals(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED, tampered.code)
        } finally { f.root.deleteRecursively() }
    }

    @Test fun rejectsSnapshotOutsideOwnedRootBeforeReadingManifest() {
        val f = Fixture()
        val manifestOps = TestManifestOps()
        try {
            val outside = File(f.root, "snapshot-run-outside").apply { mkdir() }
            val snapshotter = f.snapshotter(manifestOps = manifestOps)
            val error = failure {
                snapshotter.loadVerifiedSnapshot(outside, "run-outside", "0".repeat(64))
            }
            assertEquals(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED, error.code)
            assertEquals(0, manifestOps.readCalls)

            val forgedSnapshot = VerifiedSnapshot(
                outside,
                SnapshotManifest(
                    formatVersion = 1,
                    runId = "run-outside",
                    artifacts = listOf(SnapshotArtifact("atlas.db", 4, "0".repeat(64))),
                    fingerprint = "0".repeat(64)
                )
            )
            val forgedError = failure {
                snapshotter.createWorkingCopy(forgedSnapshot, "working-outside")
            }
            assertEquals(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED, forgedError.code)
            assertEquals(
                "Out-of-root snapshots must be rejected before the manifest store is read",
                0,
                manifestOps.readCalls
            )
        } finally { f.root.deleteRecursively() }
    }

    @Test fun rejectsManifestRunIdThatDiffersFromJournalEvenWhenDirectoryIsOwned() {
        val f = Fixture()
        try {
            f.main.writeText("main")
            val snapshotter = f.snapshotter()
            val captured = snapshotter.capture(f.sourceSet(), "run-identity", lease())
            val copied = File(f.snapshots, "snapshot-journal-identity")
            assertTrue(captured.directory.copyRecursively(copied, overwrite = false))

            // Keep the manifest's original runId (run-identity) while the owned
            // directory and expected journal runId both identify journal-identity.
            // This makes the manifest/journal mismatch real rather than rewriting
            // all three identities to the same value.
            val error = failure {
                snapshotter.loadVerifiedSnapshot(
                    copied,
                    "journal-identity",
                    captured.manifest.fingerprint
                )
            }
            assertEquals(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED, error.code)
        } finally { f.root.deleteRecursively() }
    }

    @Test fun interruptedManifestDurabilityNeverReturnsOrReloadsVerifiedSnapshot() {
        val f = Fixture()
        try {
            f.main.writeText("main")
            val snapshotter = f.snapshotter(manifestOps = TestManifestOps(failSync = true))
            try {
                snapshotter.capture(f.sourceSet(), "run-08", lease())
                fail("Expected manifest fsync failure")
            } catch (_: IllegalStateException) {
                // The incomplete temp artifact is deliberately retained for fail-closed recovery.
            }
            val partial = File(f.snapshots, "snapshot-run-08")
            assertTrue(partial.isDirectory)
            assertTrue(partial.listFiles().orEmpty().any { it.name.startsWith(".atlas-manifest-") })
            val reloadError = failure {
                f.snapshotter().loadVerifiedSnapshot(partial, "run-08", "0".repeat(64))
            }
            assertEquals(SourceSnapshotFailureCode.SNAPSHOT_VERIFICATION_FAILED, reloadError.code)
        } finally { f.root.deleteRecursively() }
    }

    @Test fun detectsSourceMutationDuringCaptureAndRetainsPartialSnapshot() {
        val f = Fixture()
        try {
            f.main.writeText("before")
            val snapshotter = f.snapshotter(TestOps { f.main.writeText("after") })
            val error = failure { snapshotter.capture(f.sourceSet(), "run-06", lease()) }
            assertEquals(SourceSnapshotFailureCode.SOURCE_CHANGED_DURING_CAPTURE, error.code)
            assertTrue(File(f.snapshots, "snapshot-run-06").isDirectory)
        } finally { f.root.deleteRecursively() }
    }

    private fun lease() = object : SourceQuiescenceLease { override fun close() = Unit }
    private fun failure(block: () -> Unit): SourceSnapshotException {
        try { block() } catch (e: SourceSnapshotException) { return e }
        throw AssertionError("Expected snapshot failure")
    }

    private class Fixture {
        val root = Files.createTempDirectory("atlas-snapshot").toFile()
        val source = File(root, "source").apply { mkdir() }
        val snapshots = File(root, "snapshots").apply { mkdir() }
        val working = File(root, "working").apply { mkdir() }
        val main = File(source, "atlas.db")
        val wal = File(source, "atlas.db-wal")
        val journal = File(source, "atlas.db-journal")
        val shm = File(source, "atlas.db-shm")
        fun sourceSet() = SourceDatabaseSet(source, main, wal, journal, shm)
        fun snapshotter(
            ops: TestOps = TestOps(),
            manifestOps: TestManifestOps = TestManifestOps()
        ) = FileSystemSourceSnapshotter(
            snapshots,
            working,
            ops,
            DurableSnapshotManifestStore(manifestOps, ops)
        )
    }

    private class TestManifestOps(private val failSync: Boolean = false) : SnapshotManifestFileOps {
        var readCalls = 0
        override fun existsNoFollow(file: File) =
            Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        override fun isSymbolicLink(file: File) = Files.isSymbolicLink(file.toPath())
        override fun isRegularFileNoFollow(file: File) =
            Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        override fun listFiles(directory: File) =
            directory.listFiles()?.toList() ?: error("list failed")
        override fun createTempFile(directory: File, prefix: String) =
            File.createTempFile(prefix, ".tmp", directory)
        override fun write(file: File, bytes: ByteArray) {
            FileOutputStream(file, false).use { output ->
                output.write(bytes)
                output.flush()
            }
        }
        override fun syncFile(file: File) {
            if (failSync) throw IllegalStateException("injected manifest fsync failure")
            FileOutputStream(file, true).use { it.fd.sync() }
        }
        override fun rename(source: File, target: File) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        }
        override fun syncDirectory(directory: File) = Unit
        override fun read(file: File): ByteArray {
            readCalls++
            return file.readBytes()
        }
    }

    private class TestOps(private val afterCopy: (() -> Unit)? = null) : SnapshotFileOps {
        override fun existsNoFollow(file: File) = Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        override fun isRegularFileNoFollow(file: File) = Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        override fun isSymbolicLink(file: File) = Files.isSymbolicLink(file.toPath())
        override fun listFiles(directory: File) = directory.listFiles()?.toList() ?: error("list failed")
        override fun createDirectory(directory: File) { check(directory.mkdir()) }
        override fun copyAndSync(source: File, target: File) {
            FileInputStream(source).use { input -> FileOutputStream(target).use { output ->
                input.copyTo(output); output.flush(); output.fd.sync()
            } }
            afterCopy?.invoke()
        }
        override fun fingerprint(file: File): FileFingerprint {
            val bytes = file.readBytes()
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            return FileFingerprint(MigrationFileType.REGULAR_FILE, bytes.size.toLong(), hash)
        }
        override fun syncDirectory(directory: File) = Unit
    }
}