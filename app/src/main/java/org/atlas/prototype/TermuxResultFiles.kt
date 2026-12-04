package org.atlas.prototype

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.BufferedReader
import java.io.InputStreamReader

/** SAF access plus a narrowly-scoped path mapping for Termux's filesystem writer. */
object TermuxResultFiles {
    private const val PREFS = "termux_result_files"
    private const val TREE_URI = "tree_uri"
    private const val AUTHORITY = "com.android.externalstorage.documents"
    private const val MAX_FILE_BYTES = 256 * 1024
    private const val NAME = DocumentsContract.Document.COLUMN_DISPLAY_NAME
    private const val ID = DocumentsContract.Document.COLUMN_DOCUMENT_ID
    private const val MIME = DocumentsContract.Document.COLUMN_MIME_TYPE
    private const val DIR_MIME = DocumentsContract.Document.MIME_TYPE_DIR

    data class Directory(val uri: Uri, val filesystemPath: String)

    fun persistSelection(context: Context, uri: Uri, returnedFlags: Int): Directory {
        require(uri.authority == AUTHORITY) { "Choose a folder from the device's internal shared storage." }
        val documentId = DocumentsContract.getTreeDocumentId(uri)
        require(documentId.startsWith("primary:")) { "Only primary shared storage is supported in this experiment." }
        val relative = documentId.removePrefix("primary:").trim('/')
        require(relative == "Documents/AtlasResults" || relative.startsWith("Documents/AtlasResults/")) {
            "Select Documents/AtlasResults (or a folder inside it)."
        }
        val path = "/storage/emulated/0/$relative"
        val readWrite = returnedFlags and (android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        context.contentResolver.takePersistableUriPermission(uri, readWrite)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(TREE_URI, uri.toString()).apply()
        return Directory(uri, path)
    }

    fun selectedDirectory(context: Context): Directory? {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(TREE_URI, null) ?: return null
        val uri = Uri.parse(raw)
        return runCatching {
            require(uri.authority == AUTHORITY)
            val id = DocumentsContract.getTreeDocumentId(uri)
            require(id.startsWith("primary:"))
            val relative = id.removePrefix("primary:").trim('/')
            require(relative == "Documents/AtlasResults" || relative.startsWith("Documents/AtlasResults/"))
            Directory(uri, "/storage/emulated/0/$relative")
        }.getOrNull()
    }


    /** Creates the per-execution directory through the persisted SAF grant before Termux writes into it. */
    fun createExecutionDirectory(context: Context, executionId: String): String {
        require(executionId.matches(Regex("[0-9a-fA-F-]{36}"))) { "Invalid execution ID." }
        val directory = selectedDirectory(context) ?: error("Choose the result folder first.")
        val parentId = DocumentsContract.getTreeDocumentId(directory.uri)
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(directory.uri, parentId)
        val created = DocumentsContract.createDocument(context.contentResolver, parentUri, DIR_MIME, executionId)
            ?: error("Android could not create the execution result folder.")
        val createdId = DocumentsContract.getDocumentId(created)
        require(createdId == "$parentId/$executionId" || createdId.endsWith(":$executionId") || createdId.endsWith("/$executionId")) {
            "The document provider returned an unexpected execution folder ID."
        }
        return "${directory.filesystemPath}/$executionId"
    }

    data class CompletedResult(
        val displayText: String,
        val inspection: TermuxResultFileInspection
    )

    /** Compatibility display API; typed evidence is available from inspectCompleted. */
    fun readCompleted(context: Context, executionId: String): String? =
        inspectCompleted(context, executionId)?.displayText

    /** Reads through SAF (not File APIs), after Termux's err completion marker is visible. */
    fun inspectCompleted(context: Context, executionId: String): CompletedResult? {
        require(executionId.matches(Regex("[0-9a-fA-F-]{36}"))) { "Invalid execution ID." }
        val directory = selectedDirectory(context) ?: return null
        val resolver = context.contentResolver
        val treeId = DocumentsContract.getTreeDocumentId(directory.uri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(directory.uri, treeId)
        val executionDocumentId = resolver.query(childrenUri, arrayOf(ID, NAME, MIME), null, null, null)?.use { cursor ->
            var found: String? = null
            while (cursor.moveToNext()) {
                if (cursor.getString(cursor.getColumnIndexOrThrow(NAME)) == executionId &&
                    cursor.getString(cursor.getColumnIndexOrThrow(MIME)) == DIR_MIME) {
                    found = cursor.getString(cursor.getColumnIndexOrThrow(ID))
                    break
                }
            }
            found
        } ?: return null

        val executionUri = DocumentsContract.buildDocumentUriUsingTree(directory.uri, executionDocumentId)
        val resultChildren = DocumentsContract.buildChildDocumentsUriUsingTree(directory.uri, executionDocumentId)
        val files = mutableMapOf<String, Uri>()
        resolver.query(resultChildren, arrayOf(ID, NAME), null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(cursor.getColumnIndexOrThrow(NAME))
                val id = cursor.getString(cursor.getColumnIndexOrThrow(ID))
                files[name] = DocumentsContract.buildDocumentUriUsingTree(directory.uri, id)
            }
        }
        val markerUri = files["err"] ?: return null
        fun read(name: String): String? {
            val uri = files[name] ?: return null
            val size = resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_SIZE), null, null, null)?.use {
                if (it.moveToFirst()) it.getLong(0) else -1L
            } ?: -1L
            require(size in 0..MAX_FILE_BYTES.toLong()) { "Result file too large or unreadable: $name" }
            return resolver.openInputStream(uri)?.use { input ->
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).readText()
            }
        }
        val err = read("err")?.trim()
        val exit = read("exit_code")?.trim()
        val stdout = read("stdout")
        val stderr = read("stderr")
        val errmsg = read("errmsg")
        val inspection = TermuxResultFileInspectionParser.inspect(
            completionMarkerPresent = true,
            stdout = stdout,
            stderr = stderr,
            errmsg = errmsg,
            exitCodeText = exit
        )
        val displayText = buildString {
            append("Recovered from Termux result files (callback-independent).\\n")
            append("Execution ID: ").append(executionId).append('\\n')
            append("Termux internal err: ").append(err ?: "missing").append('\\n')
            append("Exit code: ").append(exit ?: "missing").append('\\n')
            append("Outcome: ").append(inspection.authoritativeOutcome)
            if (!stdout.isNullOrBlank()) append("\\n\\nstdout:\\n").append(stdout.trimEnd())
            if (!stderr.isNullOrBlank()) append("\\n\\nstderr:\\n").append(stderr.trimEnd())
            if (!errmsg.isNullOrBlank()) append("\\n\\nTermux message:\\n").append(errmsg.trimEnd())
        }
        return CompletedResult(displayText = displayText, inspection = inspection)
    }
}
