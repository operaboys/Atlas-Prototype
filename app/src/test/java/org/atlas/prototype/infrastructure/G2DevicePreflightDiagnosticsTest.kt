package org.atlas.prototype.infrastructure

import android.net.Uri
import android.provider.DocumentsContract.Document
import org.atlas.prototype.TermuxResultFiles
import org.atlas.prototype.infrastructure.termux.G2AndroidTermuxContract
import org.atlas.prototype.infrastructure.termux.G2SafDocumentLookup
import org.atlas.prototype.infrastructure.termux.G2TermuxPackageInspector
import org.atlas.prototype.infrastructure.termux.G2TermuxServiceInspection
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class G2DevicePreflightDiagnosticsTest {
    private val rootUri = Uri.parse(
        "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FAtlasResults"
    )
    private val root = TermuxResultFiles.Directory(
        rootUri,
        "/storage/emulated/0/Documents/AtlasResults"
    )

    private class FakeTermuxInspector(
        var inspection: G2TermuxServiceInspection =
            G2TermuxServiceInspection.Available(
                versionName = "0.118.3",
                enabled = true,
                exported = true,
                permission = G2AndroidTermuxContract.PERMISSION_RUN_COMMAND
            ),
        var permissionGranted: Boolean = true
    ) : G2TermuxPackageInspector {
        override fun inspectRunCommandService() = inspection
        override fun hasRunCommandPermission() = permissionGranted
    }

    private class FakeSafSnapshotProvider(
        var snapshot: G2SafRootSnapshot
    ) : G2SafRootSnapshotProvider {
        var inspectCalls = 0
        override fun inspect(): G2SafRootSnapshot {
            inspectCalls++
            return snapshot
        }
    }

    private fun readySnapshot() = G2SafRootSnapshot(
        directory = root,
        readGranted = true,
        writeGranted = true,
        rootMetadata = G2SafDocumentLookup.Found(Document.MIME_TYPE_DIR, null)
    )

    @Test
    fun bothReadOnlyPreflightsReadyProducesReadyOverallReport() {
        val saf = FakeSafSnapshotProvider(readySnapshot())
        val report = G2DevicePreflightDiagnostics(FakeTermuxInspector(), saf).inspect(G2RuntimeStatus(G2RuntimePhase.READY))

        assertEquals(G2DiagnosticState.READY, report.runtime.state)
        assertEquals(G2DiagnosticState.READY, report.termux.state)
        assertEquals(G2DiagnosticState.READY, report.saf.state)
        assertEquals(G2DiagnosticState.READY, report.overall)
        assertEquals(1, saf.inspectCalls)
        assertTrue(report.displayText.contains("No RUN_COMMAND Intent was sent"))
    }

    @Test
    fun incompleteStartupRecoveryKeepsOverallStatusUnknown() {
        val report = G2DevicePreflightDiagnostics(
            FakeTermuxInspector(),
            FakeSafSnapshotProvider(readySnapshot())
        ).inspect(G2RuntimeStatus(G2RuntimePhase.STARTING))

        assertEquals(G2DiagnosticState.UNKNOWN, report.runtime.state)
        assertEquals(G2DiagnosticState.UNKNOWN, report.overall)
    }

    @Test
    fun missingRunCommandPermissionBlocksTermuxWithoutAnyDispatchSurface() {
        val report = G2DevicePreflightDiagnostics(
            FakeTermuxInspector(permissionGranted = false),
            FakeSafSnapshotProvider(readySnapshot())
        ).inspect(G2RuntimeStatus(G2RuntimePhase.READY))

        assertEquals(G2DiagnosticState.BLOCKED, report.termux.state)
        assertEquals(G2DiagnosticState.BLOCKED, report.overall)
        assertTrue(report.termux.summary.contains("permission"))
    }

    @Test
    fun unavailableTermuxServiceIsBlocked() {
        val inspector = FakeTermuxInspector(
            inspection = G2TermuxServiceInspection.RunCommandServiceUnavailable
        )
        val report = G2DevicePreflightDiagnostics(
            inspector,
            FakeSafSnapshotProvider(readySnapshot())
        ).inspect(G2RuntimeStatus(G2RuntimePhase.READY))

        assertEquals(G2DiagnosticState.BLOCKED, report.termux.state)
        assertTrue(report.termux.summary.contains("could not be resolved"))
    }

    @Test
    fun unsupportedTermuxVersionIsBlocked() {
        val inspector = FakeTermuxInspector(
            inspection = G2TermuxServiceInspection.Available(
                versionName = "0.114.9",
                enabled = true,
                exported = true,
                permission = G2AndroidTermuxContract.PERMISSION_RUN_COMMAND
            )
        )
        val report = G2DevicePreflightDiagnostics(
            inspector,
            FakeSafSnapshotProvider(readySnapshot())
        ).inspect(G2RuntimeStatus(G2RuntimePhase.READY))

        assertEquals(G2DiagnosticState.BLOCKED, report.termux.state)
        assertTrue(report.termux.summary.contains("version"))
    }

    @Test
    fun absentSafSelectionIsBlocked() {
        val report = G2DevicePreflightDiagnostics(
            FakeTermuxInspector(),
            FakeSafSnapshotProvider(
                G2SafRootSnapshot(null, false, false, G2SafDocumentLookup.Unknown)
            )
        ).inspect(G2RuntimeStatus(G2RuntimePhase.READY))

        assertEquals(G2DiagnosticState.BLOCKED, report.saf.state)
        assertTrue(report.saf.summary.contains("No persisted result folder"))
    }

    @Test
    fun nestedOrDifferentSafPathIsBlocked() {
        val nested = root.copy(filesystemPath = root.filesystemPath + "/nested")
        val report = G2DevicePreflightDiagnostics(
            FakeTermuxInspector(),
            FakeSafSnapshotProvider(readySnapshot().copy(directory = nested))
        ).inspect(G2RuntimeStatus(G2RuntimePhase.READY))

        assertEquals(G2DiagnosticState.BLOCKED, report.saf.state)
        assertTrue(report.saf.summary.contains("exact G2 root"))
    }

    @Test
    fun missingPersistedReadOrWriteGrantIsBlocked() {
        val report = G2DevicePreflightDiagnostics(
            FakeTermuxInspector(),
            FakeSafSnapshotProvider(readySnapshot().copy(writeGranted = false))
        ).inspect(G2RuntimeStatus(G2RuntimePhase.READY))

        assertEquals(G2DiagnosticState.BLOCKED, report.saf.state)
        assertTrue(report.saf.summary.contains("read and write grants"))
    }

    @Test
    fun unknownProviderMetadataRemainsUnknown() {
        val report = G2DevicePreflightDiagnostics(
            FakeTermuxInspector(),
            FakeSafSnapshotProvider(readySnapshot().copy(rootMetadata = G2SafDocumentLookup.Unknown))
        ).inspect(G2RuntimeStatus(G2RuntimePhase.READY))

        assertEquals(G2DiagnosticState.UNKNOWN, report.saf.state)
        assertEquals(G2DiagnosticState.UNKNOWN, report.overall)
    }

    @Test
    fun definitivelyMissingSafRootIsBlocked() {
        val report = G2DevicePreflightDiagnostics(
            FakeTermuxInspector(),
            FakeSafSnapshotProvider(
                readySnapshot().copy(rootMetadata = G2SafDocumentLookup.DefinitelyMissing)
            )
        ).inspect(G2RuntimeStatus(G2RuntimePhase.READY))

        assertEquals(G2DiagnosticState.BLOCKED, report.saf.state)
    }

    @Test
    fun selectedSafDocumentMustBeDirectory() {
        val report = G2DevicePreflightDiagnostics(
            FakeTermuxInspector(),
            FakeSafSnapshotProvider(
                readySnapshot().copy(
                    rootMetadata = G2SafDocumentLookup.Found("text/plain", 10L)
                )
            )
        ).inspect(G2RuntimeStatus(G2RuntimePhase.READY))

        assertEquals(G2DiagnosticState.BLOCKED, report.saf.state)
        assertTrue(report.saf.summary.contains("not a directory"))
    }
}
