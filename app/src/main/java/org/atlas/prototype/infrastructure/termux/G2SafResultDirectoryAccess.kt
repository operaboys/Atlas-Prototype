package org.atlas.prototype.infrastructure.termux

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import org.atlas.prototype.TermuxResultFiles
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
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

internal sealed interface G2SafDocumentLookup {
    data class Found(val mimeType: String, val size: Long?) : G2SafDocumentLookup
    data object DefinitelyMissing : G2SafDocumentLookup
    data object Unknown : G2SafDocumentLookup
}

internal interface G2SafDocumentOperations {
    fun queryMetadata(resolver: ContentResolver, uri: Uri): G2SafDocumentLookup
    fun createDocument(
        resolver: ContentResolver,
        parentUri: Uri,
        mimeType: String,
        displayName: String
    ): Uri?
}

internal object AndroidG2SafDocumentOperations : G2SafDocumentOperations {
    override fun queryMetadata(
        resolver: ContentResolver,
        uri: Uri
    ): G2SafDocumentLookup = querySafDocumentMetadata {
        resolver.query(
            uri,
            arrayOf(Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE),
            null,
            null,
            null
        )
    }

    override fun createDocument(
        resolver: ContentResolver,
        parentUri: Uri,
        mimeType: String,
        displayName: String
    ): Uri? = DocumentsContract.createDocument(resolver, parentUri, mimeType, displayName)
}

/**
 * A null/empty/malformed cursor is not proof that a document is absent.
 * Only FileNotFoundException from the exact-document query is treated as the provider's
 * explicit not-found signal. Exceptions while reading a returned cursor remain UNKNOWN.
 */
internal fun querySafDocumentMetadata(query: () -> Cursor?): G2SafDocumentLookup {
    val cursor = try {
        query()
    } catch (_: FileNotFoundException) {
        return G2SafDocumentLookup.DefinitelyMissing
    } catch (_: Exception) {
        return G2SafDocumentLookup.Unknown
    } ?: return G2SafDocumentLookup.Unknown

    return try {
        cursor.use {
            if (!it.moveToFirst()) return G2SafDocumentLookup.Unknown

            val mimeIndex = it.getColumnIndex(Document.COLUMN_MIME_TYPE)
            if (mimeIndex < 0) return G2SafDocumentLookup.Unknown
            val mimeType = it.getString(mimeIndex)?.takeIf(String::isNotBlank)
                ?: return G2SafDocumentLookup.Unknown

            val sizeIndex = it.getColumnIndex(Document.COLUMN_SIZE)
            val size = if (sizeIndex >= 0 && !it.isNull(sizeIndex)) it.getLong(sizeIndex) else null
            if (size != null && size < 0L) return G2SafDocumentLookup.Unknown

            // queryDocument represents one exact document; multiple rows are not authoritative.
            if (it.moveToNext()) return G2SafDocumentLookup.Unknown

            G2SafDocumentLookup.Found(mimeType, size)
        }
    } catch (_: Exception) {
        G2SafDocumentLookup.Unknown
    }
}

internal class AndroidG2SafResultDocumentGateway(
    private val operations: G2SafDocumentOperations = AndroidG2SafDocumentOperations
) : G2SafResultDocumentGateway {
    override fun createDirectory(context: Context, treeUri: Uri, directoryId: String): Boolean =
        runCatching {
            val resolver = context.contentResolver
            val parentId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentId)

            // Establish that the selected parent still exists and is a directory before creation.
            val parent = operations.queryMetadata(resolver, parentUri)
            if (parent !is G2SafDocumentLookup.Found ||
                parent.mimeType != Document.MIME_TYPE_DIR
            ) return false

            val expectedId = "$parentId/$directoryId"
            val expectedUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, expectedId)

            // Query only the exact proposed child; never enumerate the selected tree.
            when (operations.queryMetadata(resolver, expectedUri)) {
                is G2SafDocumentLookup.Found -> return false
                G2SafDocumentLookup.DefinitelyMissing -> Unit
                G2SafDocumentLookup.Unknown -> return false
            }

            val created = operations.createDocument(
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
            val directoryMetadata = (
                operations.queryMetadata(resolver, directoryUri) as? G2SafDocumentLookup.Found
            ) ?: return null
            if (directoryMetadata.mimeType != Document.MIME_TYPE_DIR) return null

            val markerDocumentId = "$directoryDocumentId/\${G2TermuxProtocol.MARKER_FILE}"
            val markerUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, markerDocumentId)
            val markerMetadata = (
                operations.queryMetadata(resolver, markerUri) as? G2SafDocumentLookup.Found
            ) ?: return null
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
