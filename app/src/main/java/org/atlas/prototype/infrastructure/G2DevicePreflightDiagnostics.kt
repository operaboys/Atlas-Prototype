package org.atlas.prototype.infrastructure

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import org.atlas.prototype.TermuxResultFiles
import org.atlas.prototype.infrastructure.termux.AndroidG2SafDocumentOperations
import org.atlas.prototype.infrastructure.termux.AndroidG2TermuxPackageInspector
import org.atlas.prototype.infrastructure.termux.G2SafDocumentLookup
import org.atlas.prototype.infrastructure.termux.G2TermuxPackageInspector
import org.atlas.prototype.infrastructure.termux.G2TermuxProtocol
import org.atlas.prototype.infrastructure.termux.G2TermuxServiceInspection
import org.atlas.prototype.infrastructure.termux.G2TermuxTransportPreflight
import org.atlas.prototype.infrastructure.termux.G2TermuxTransportPreparation

enum class G2DiagnosticState { READY, BLOCKED, UNKNOWN }

data class G2DiagnosticItem(
    val state: G2DiagnosticState,
    val summary: String,
    val details: List<String> = emptyList()
)

data class G2DevicePreflightReport(
    val runtime: G2DiagnosticItem,
    val termux: G2DiagnosticItem,
    val saf: G2DiagnosticItem
) {
    val overall: G2DiagnosticState
        get() = when {
            listOf(runtime, termux, saf).any { it.state == G2DiagnosticState.BLOCKED } ->
                G2DiagnosticState.BLOCKED
            listOf(runtime, termux, saf).any { it.state == G2DiagnosticState.UNKNOWN } ->
                G2DiagnosticState.UNKNOWN
            else -> G2DiagnosticState.READY
        }

    val displayText: String
        get() = buildString {
            append("G2 read-only preflight: ").append(overall).append('\n')
            append("Runtime recovery: ").append(runtime.state).append(" — ").append(runtime.summary)
            runtime.details.forEach { append('\n').append("  ").append(it) }
            append('\n').append("Termux: ").append(termux.state).append(" — ").append(termux.summary)
            termux.details.forEach { append('\n').append("  ").append(it) }
            append('\n').append("SAF: ").append(saf.state).append(" — ").append(saf.summary)
            saf.details.forEach { append('\n').append("  ").append(it) }
            append('\n').append("No RUN_COMMAND Intent was sent; no directory or result document was created.")
            append('\n').append("Termux allow-external-apps and Termux storage permission are not inferable here; verify them manually.")
        }
}

enum class G2SafRootMetadataState { DIRECTORY, NOT_DIRECTORY, DEFINITIVELY_MISSING, UNKNOWN }

data class G2SafRootSnapshot(
    val directory: TermuxResultFiles.Directory?,
    val readGranted: Boolean,
    val writeGranted: Boolean,
    val rootMetadata: G2SafRootMetadataState
)

fun interface G2SafRootSnapshotProvider {
    fun inspect(): G2SafRootSnapshot
}

class AndroidG2SafRootSnapshotProvider(
    private val context: Context
) : G2SafRootSnapshotProvider {
    override fun inspect(): G2SafRootSnapshot {
        val directory = TermuxResultFiles.selectedDirectory(context)
            ?: return G2SafRootSnapshot(null, false, false, G2SafRootMetadataState.UNKNOWN)

        val permission = context.contentResolver.persistedUriPermissions
            .firstOrNull { it.uri == directory.uri }
        val readGranted = permission?.isReadPermission == true
        val writeGranted = permission?.isWritePermission == true

        if (!readGranted) {
            return G2SafRootSnapshot(directory, false, writeGranted, G2SafRootMetadataState.UNKNOWN)
        }

        val metadata = try {
            val treeId = DocumentsContract.getTreeDocumentId(directory.uri)
            val rootUri = DocumentsContract.buildDocumentUriUsingTree(directory.uri, treeId)
            AndroidG2SafDocumentOperations.queryMetadata(context.contentResolver, rootUri)
        } catch (_: Exception) {
            G2SafDocumentLookup.Unknown
        }
        val metadataState = when (metadata) {
            is G2SafDocumentLookup.Found ->
                if (metadata.mimeType == Document.MIME_TYPE_DIR) G2SafRootMetadataState.DIRECTORY
                else G2SafRootMetadataState.NOT_DIRECTORY
            G2SafDocumentLookup.DefinitelyMissing -> G2SafRootMetadataState.DEFINITIVELY_MISSING
            G2SafDocumentLookup.Unknown -> G2SafRootMetadataState.UNKNOWN
        }
        return G2SafRootSnapshot(directory, readGranted, writeGranted, metadataState)
    }
}

class G2DevicePreflightDiagnostics(
    private val termuxInspector: G2TermuxPackageInspector,
    private val safSnapshotProvider: G2SafRootSnapshotProvider
) {
    constructor(context: Context) : this(
        G2AndroidTermuxPackageInspector(context.applicationContext),
        AndroidG2SafRootSnapshotProvider(context.applicationContext)
    )

    fun inspect(runtimeStatus: G2RuntimeStatus): G2DevicePreflightReport = G2DevicePreflightReport(
        runtime = inspectRuntime(runtimeStatus),
        termux = inspectTermux(),
        saf = inspectSaf()
    )

    private fun inspectRuntime(status: G2RuntimeStatus): G2DiagnosticItem = when (status.phase) {
        G2RuntimePhase.READY -> G2DiagnosticItem(
            G2DiagnosticState.READY,
            "G2-only startup recovery completed.",
            listOf(
                "Inspected: ${status.recovery?.inspected ?: 0}",
                "Marked UNKNOWN: ${status.recovery?.markedUnknown ?: 0}"
            )
        )
        G2RuntimePhase.STARTING -> G2DiagnosticItem(
            G2DiagnosticState.UNKNOWN,
            "G2 startup recovery has not completed."
        )
        G2RuntimePhase.FAILED -> G2DiagnosticItem(
            G2DiagnosticState.BLOCKED,
            "G2 startup initialization/recovery failed (${status.errorType ?: "unknown"})."
        )
        G2RuntimePhase.CLOSED -> G2DiagnosticItem(
            G2DiagnosticState.BLOCKED,
            "G2 runtime is closed."
        )
    }

    private fun inspectTermux(): G2DiagnosticItem {
        val inspection = try {
            termuxInspector.inspectRunCommandService()
        } catch (_: Exception) {
            return G2DiagnosticItem(
                G2DiagnosticState.UNKNOWN,
                "Android could not reliably inspect the Termux package/service."
            )
        }
        val permissionGranted = try {
            termuxInspector.hasRunCommandPermission()
        } catch (_: Exception) {
            return G2DiagnosticItem(
                G2DiagnosticState.UNKNOWN,
                "Android could not reliably inspect Atlas RUN_COMMAND permission."
            )
        }

        val serviceDetails = when (inspection) {
            G2TermuxServiceInspection.NotInstalled ->
                return G2DiagnosticItem(G2DiagnosticState.BLOCKED, "Termux is not installed.")
            G2TermuxServiceInspection.RunCommandServiceUnavailable ->
                return G2DiagnosticItem(G2DiagnosticState.BLOCKED, "Termux RUN_COMMAND service could not be resolved.")
            is G2TermuxServiceInspection.Available -> listOf(
                "Version: ${inspection.versionName ?: "unknown"}",
                "Service enabled: ${inspection.enabled}",
                "Service exported: ${inspection.exported}",
                "Service permission contract: ${inspection.permission ?: "none"}",
                "Atlas RUN_COMMAND permission granted: $permissionGranted"
            )
        }

        val preflight = try {
            G2TermuxTransportPreflight(termuxInspector).check()
        } catch (_: Exception) {
            return G2DiagnosticItem(
                G2DiagnosticState.UNKNOWN,
                "Termux preflight inspection raised an unexpected error.",
                serviceDetails
            )
        }

        return when (preflight) {
            G2TermuxTransportPreparation.Ready ->
                G2DiagnosticItem(
                    G2DiagnosticState.READY,
                    "Package, service contract, minimum version and Atlas permission checks passed.",
                    serviceDetails
                )
            is G2TermuxTransportPreparation.RejectedBeforeIpc ->
                G2DiagnosticItem(
                    G2DiagnosticState.BLOCKED,
                    preflight.reason,
                    serviceDetails
                )
        }
    }

    private fun inspectSaf(): G2DiagnosticItem {
        val snapshot = try {
            safSnapshotProvider.inspect()
        } catch (_: Exception) {
            return G2DiagnosticItem(
                G2DiagnosticState.UNKNOWN,
                "SAF selection, persisted grants or exact-root metadata could not be inspected."
            )
        }
        val directory = snapshot.directory
            ?: return G2DiagnosticItem(G2DiagnosticState.BLOCKED, "No persisted result folder is selected.")

        if (directory.uri.authority != AUTHORITY ||
            directory.filesystemPath.trimEnd('/') != G2TermuxProtocol.RESULTS_ROOT_PATH
        ) {
            return G2DiagnosticItem(
                G2DiagnosticState.BLOCKED,
                "Selected folder is not the exact G2 root Documents/AtlasResults.",
                listOf("Selected path: ${directory.filesystemPath}")
            )
        }

        if (!snapshot.readGranted || !snapshot.writeGranted) {
            return G2DiagnosticItem(
                G2DiagnosticState.BLOCKED,
                "Persisted SAF read and write grants are both required.",
                listOf("Read grant: ${snapshot.readGranted}", "Write grant: ${snapshot.writeGranted}")
            )
        }

        val details = listOf(
            "Selected root: ${directory.filesystemPath}",
            "Persisted read grant: ${snapshot.readGranted}",
            "Persisted write grant: ${snapshot.writeGranted}"
        )
        return when (snapshot.rootMetadata) {
            G2SafRootMetadataState.DIRECTORY -> G2DiagnosticItem(
                G2DiagnosticState.READY,
                "Exact SAF root exists and is readable as a directory; no write probe was attempted.",
                details
            )
            G2SafRootMetadataState.NOT_DIRECTORY -> G2DiagnosticItem(
                G2DiagnosticState.BLOCKED,
                "The selected SAF root is not a directory.",
                details
            )
            G2SafRootMetadataState.DEFINITIVELY_MISSING ->
                G2DiagnosticItem(G2DiagnosticState.BLOCKED, "The exact SAF root document is definitively missing.", details)
            G2SafRootMetadataState.UNKNOWN ->
                G2DiagnosticItem(G2DiagnosticState.UNKNOWN, "SAF provider did not return authoritative root metadata.", details)
        }
    }

    private companion object {
        const val AUTHORITY = "com.android.externalstorage.documents"
    }
}
