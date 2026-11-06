package org.atlas.prototype.infrastructure.persistence

import android.system.Os
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import android.content.Context
import org.atlas.prototype.infrastructure.persistence.migration.AndroidSnapshotFileOps
import org.atlas.prototype.infrastructure.persistence.migration.FileSystemSourceSnapshotter
import org.atlas.prototype.infrastructure.persistence.migration.SourceDatabaseSet
import org.atlas.prototype.infrastructure.persistence.migration.SourceQuiescenceLease
import org.atlas.prototype.infrastructure.persistence.migration.SourceSnapshotException
import org.atlas.prototype.infrastructure.persistence.migration.SourceSnapshotFailureCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

/**
 * Exercises SourceSnapshotter's real Android filesystem boundary on disposable
 * app-cache fixtures. No application database or persistent user data is opened.
 */
@RunWith(AndroidJUnit4::class)
class SourceSnapshotterInstrumentedTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun capturesWalAndBuildsIndependentWorkingCopyWithAndroidFileOps() = withFixture { f ->
        f.main.writeText("main-fixture")
        f.wal.writeText("wal-fixture")
        f.shm.writeText("shm-coordination-only")

        val snapshot = f.snapshotter().capture(f.sourceSet(), "device-run-01", lease())

        assertEquals(2, snapshot.manifest.artifacts.size)
        assertEquals("main-fixture", File(snapshot.directory, f.main.name).readText())
        assertEquals("wal-fixture", File(snapshot.directory, f.wal.name).readText())
        assertFalse(File(snapshot.directory, f.shm.name).exists())

        // A fresh snapshotter instance models process restart and must reload from disk.
        val reloaded = f.snapshotter().loadVerifiedSnapshot(
            snapshot.directory,
            snapshot.manifest.fingerprint
        )
        assertEquals(snapshot.manifest, reloaded.manifest)

        val working = f.snapshotter().createWorkingCopy(reloaded, "device-run-01")
        assertNotEquals(snapshot.directory.canonicalPath, working.directory.canonicalPath)
        assertEquals("main-fixture", working.mainDatabase.readText())
        assertEquals("wal-fixture", working.sidecarFiles.single().readText())

        working.mainDatabase.writeText("working-copy-mutated")
        assertEquals("main-fixture", File(snapshot.directory, f.main.name).readText())
        assertEquals("main-fixture", f.main.readText())
    }

    @Test
    fun rejectsSymlinkSidecarWithoutFollowingIt() = withFixture { f ->
        f.main.writeText("main-fixture")
        val externalFixture = File(f.root, "sidecar-target").apply { writeText("do-not-copy") }
        Os.symlink(externalFixture.absolutePath, f.wal.absolutePath)

        val failure = expectSnapshotFailure {
            f.snapshotter().capture(f.sourceSet(), "device-run-02", lease())
        }

        assertEquals(SourceSnapshotFailureCode.SOURCE_NOT_REGULAR, failure.code)
        assertEquals("do-not-copy", externalFixture.readText())
        assertFalse(File(f.snapshots, "snapshot-device-run-02").exists())
    }

    @Test
    fun refusesWalAndRollbackJournalTogetherOnDevice() = withFixture { f ->
        f.main.writeText("main-fixture")
        f.wal.writeText("wal-fixture")
        f.journal.writeText("journal-fixture")

        val failure = expectSnapshotFailure {
            f.snapshotter().capture(f.sourceSet(), "device-run-03", lease())
        }

        assertEquals(SourceSnapshotFailureCode.UNSUPPORTED_SIDECARS, failure.code)
        assertEquals("main-fixture", f.main.readText())
        assertEquals("wal-fixture", f.wal.readText())
        assertEquals("journal-fixture", f.journal.readText())
    }

    @Test
    fun refusesAnExistingSnapshotDestinationWithoutOverwritingIt() = withFixture { f ->
        f.main.writeText("main-fixture")
        val existing = File(f.snapshots, "snapshot-device-run-04").apply {
            mkdir()
            File(this, "sentinel").writeText("preserve")
        }

        val failure = expectSnapshotFailure {
            f.snapshotter().capture(f.sourceSet(), "device-run-04", lease())
        }

        assertEquals(SourceSnapshotFailureCode.DESTINATION_ALREADY_EXISTS, failure.code)
        assertEquals("preserve", File(existing, "sentinel").readText())
        assertEquals("main-fixture", f.main.readText())
    }

    private fun lease() = object : SourceQuiescenceLease {
        override fun close() = Unit
    }

    private fun expectSnapshotFailure(block: () -> Unit): SourceSnapshotException {
        try {
            block()
        } catch (failure: SourceSnapshotException) {
            return failure
        }
        throw AssertionError("Expected SourceSnapshotException")
    }

    private fun withFixture(block: (Fixture) -> Unit) {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "atlas-snapshot-device-").toFile()
        val fixture = Fixture(root)
        try {
            block(fixture)
        } finally {
            root.deleteRecursively()
        }
    }

    private class Fixture(val root: File) {
        val source = File(root, "source").apply { mkdir() }
        val snapshots = File(root, "snapshots").apply { mkdir() }
        val working = File(root, "working").apply { mkdir() }
        val main = File(source, "atlas.db")
        val wal = File(source, "atlas.db-wal")
        val journal = File(source, "atlas.db-journal")
        val shm = File(source, "atlas.db-shm")

        fun sourceSet() = SourceDatabaseSet(source, main, wal, journal, shm)

        fun snapshotter() = FileSystemSourceSnapshotter(
            snapshotParentDirectory = snapshots,
            workingCopyParentDirectory = working,
            fileOps = AndroidSnapshotFileOps()
        )
    }
}
