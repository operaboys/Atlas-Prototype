package org.atlas.prototype.infrastructure.termux

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import org.atlas.prototype.TermuxResultFiles
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

fun interface G2SafResultRootProvider {
    fun selectedDirectory(context: Context): TermuxResultFiles.Directory?
}

/** Narrow seam around SAF document operations; methods address only one exact child ID. */
interface G2SafResultDocumentGateway {
    fun createDirectory(context: Context, treeUri: Uri, directoryId: String): Boolean
    fun readMarker(context: Context, treeUri: Uri, directoryId: String): String?
}

class AndroidG2SafResultDocumentGateway : G2SafResultDocumentGateway {
    override fun createDirectory(context: Context, treeUri: Uri, directoryId: String): Boolean =
        runCatching {
            val resolver = context.contentResolver
            val parentId = DocumentsContract.getTreeDocumentId(treeUri)
            val expectedId = "$parentId/$directoryId"
            val expectedUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, expectedId)

            // Do not enumerate the selected tree. Check only the exact proposed document ID.
            if (queryMetadata(resolver, expectedUri) != null) return false

            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentId)
            val created = DocumentsContract.createDocument(
                resolver,
                parentUri,
                Document.MIME_TYPE_DIR,
                directoryId
            ) ?: return false

            DocumentsContract.getDocumentId(created) == expectedId
        }.getOrDefault(false)

    override fun readMarker(context: Context, treeUri: Uri, directoryId: String): String? =
        runCatching {
            val resolver = context.contentResolver
            val parentId = DocumentsContract.getTreeDocumentId(treeUri)
            val directoryDocumentId = "$parentId/$directoryId"
            val directoryUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, directoryDocumentId)
            val directoryMetadata = queryMetadata(resolver, directoryUri) ?: return null
            if (directoryMetadata.mimeType != Document.MIME_TYPE_DIR) return null

            val markerDocumentId = "$directoryDocumentId/${G2TermuxProtocol.MARKER_FILE}"
            val markerUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, markerDocumentId)
            val markerMetadata = queryMetadata(resolver, markerUri) ?: return null
            if (markerMetadata.mimeType == Document.MIME_TYPE_DIR) return null
            val size = markerMetadata.size ?: return null
            if (size !in 0..MAX_MARKER_BYTES.toLong()) return null

            val input = resolver.openInputStream(markerUri) ?: return null
            input.use { stream ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                var total = 0
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    total += count
                    if (total > MAX_MARKER_BYTES) return null
                    output.write(buffer, 0, count)
                }
                String(output.toByteArray(), StandardCharsets.UTF_8)
            }
        }.getOrNull()

    private data class Metadata(val mimeType: String, val size: Long?)

    private fun queryMetadata(
        resolver: android.content.ContentResolver,
        uri: Uri
    ): Metadata? {
        // A missing exact document is the expected pre-create state; providers may return null
        // or throw FileNotFoundException for that URI. Other failures remain conservative.
        val cursor = try {
            resolver.query(
                uri,
                arrayOf(Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE),
                null,
                null,
                null
            )
        } catch (_: java.io.FileNotFoundException) {
            null
        } ?: return null

        return cursor.use {
            if (!it.moveToFirst()) return null
            val mime = it.getString(it.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE))
                ?: return null
            val sizeIndex = it.getColumnIndex(Document.COLUMN_SIZE)
            val size = if (sizeIndex >= 0 && !it.isNull(sizeIndex)) it.getLong(sizeIndex) else null
            Metadata(mime, size)
        }
    }

    private companion object {
        const val MAX_MARKER_BYTES = 64 * 1024
    }
}

/**
 * Allocates one SAF directory per phase and reads only that phase's registered marker.
 * The selected SAF tree must be exactly Documents/AtlasResults, matching Termux's filesystem path.
 */
class G2SafResultDirectoryAccess(
    private val context: Context,
    private val rootProvider: G2SafResultRootProvider =
        G2SafResultRootProvider(TermuxResultFiles::selectedDirectory),
    private val documents: G2SafResultDocumentGateway = AndroidG2SafResultDocumentGateway(),
    private val idGenerator: () -> String = { UUID.randomUUID().toString() }
) : G2ResultDirectoryAllocator, G2ResultDirectoryAccess {

    override fun allocate(executionId: String, phase: String): G2ResultDirectory? {
        if (!executionId.matches(IDENTITY_PATTERN) || phase !in ALLOWED_PHASES) return null
        val root = approvedRoot() ?: return null
        val id = runCatching(idGenerator).getOrNull()?.takeIf(::isValidDirectoryId) ?: return null
        val created = runCatching {
            documents.createDirectory(context, root.uri, id)
        }.getOrDefault(false)
        if (!created) return null
        return G2ResultDirectory(id, root.filesystemPath.trimEnd('/') + "/" + id)
    }

    override fun readExact(resultDirectoryId: String): Map<String, String>? {
        if (!isValidDirectoryId(resultDirectoryId)) return null
        val root = approvedRoot() ?: return null
        val marker = runCatching {
            documents.readMarker(context, root.uri, resultDirectoryId)
        }.getOrNull() ?: return null
        return mapOf(G2TermuxProtocol.MARKER_FILE to marker)
    }

    private fun approvedRoot(): TermuxResultFiles.Directory? =
        runCatching { rootProvider.selectedDirectory(context) }.getOrNull()?.takeIf {
            it.uri.authority == AUTHORITY &&
                it.filesystemPath.trimEnd('/') == G2TermuxProtocol.RESULTS_ROOT_PATH
        }

    private fun isValidDirectoryId(value: String): Boolean =
        value.matches(IDENTITY_PATTERN) && value != "." && value != ".."

    private companion object {
        const val AUTHORITY = "com.android.externalstorage.documents"
        val IDENTITY_PATTERN = Regex("[A-Za-z0-9._-]{8,160}")
        val ALLOWED_PHASES = setOf(
            G2TermuxProtocol.PARENT_PREFLIGHT,
            G2TermuxProtocol.CREATE,
            G2TermuxProtocol.VERIFY
        )
    }
}
