package org.atlas.prototype

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import java.io.File

/**
 * Narrow bridge for the Termux result-directory experiment.
 *
 * SAF does not expose a filesystem path in general. We accept only Android's
 * primary external-storage DocumentsProvider tree, whose document ID maps
 * unambiguously to /storage/emulated/0/... on this device family.
 */
object TermuxResultFiles {
    private const val PREFS = "termux_result_files"
    private const val TREE_URI = "tree_uri"
    private const val AUTHORITY = "com.android.externalstorage.documents"
    private const val MAX_FILE_BYTES = 256 * 1024

    data class Directory(val uri: Uri, val filesystemPath: String)

    fun persistSelection(context: Context, uri: Uri, returnedFlags: Int): Directory {
        require(uri.authority == AUTHORITY) { "Choose a folder from the device's internal shared storage." }
        val documentId = DocumentsContract.getTreeDocumentId(uri)
        require(documentId.startsWith("primary:")) { "Only the primary shared storage is supported in this experiment." }
        val relative = documentId.removePrefix("primary:").trim('/')
        require(relative == "Documents/AtlasResults" || relative.startsWith("Documents/AtlasResults/")) {
            "Select Documents/AtlasResults (or a folder inside it)."
        }
        val path = if (relative.isEmpty()) "/storage/emulated/0" else "/storage/emulated/0/$relative"
        val dir = File(path)
        require(dir.isDirectory) { "The selected folder does not exist as a filesystem directory yet. Create it in the file picker and select it again." }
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

    /** Reads one execution's Termux multi-file result only after the err completion marker exists. */
    fun readCompleted(context: Context, executionId: String): String? {
        require(executionId.matches(Regex("[0-9a-fA-F-]{36}"))) { "Invalid execution ID." }
        val directory = selectedDirectory(context) ?: return null
        val executionDir = File(directory.filesystemPath, executionId)
        val marker = File(executionDir, "err")
        if (!marker.isFile) return null
        fun read(name: String): String? {
            val file = File(executionDir, name)
            if (!file.isFile) return null
            require(file.length() <= MAX_FILE_BYTES) { "Result file too large: $name" }
            return file.readText(Charsets.UTF_8)
        }
        val err = read("err")?.trim()
        val exit = read("exit_code")?.trim()
        val stdout = read("stdout")
        val stderr = read("stderr")
        val errmsg = read("errmsg")
        return buildString {
            append("Recovered from Termux result files (callback-independent).\n")
            append("Execution ID: ").append(executionId).append('\n')
            append("Termux internal err: ").append(err ?: "missing").append('\n')
            append("Exit code: ").append(exit ?: "missing")
            if (!stdout.isNullOrBlank()) append("\n\nstdout:\n").append(stdout.trimEnd())
            if (!stderr.isNullOrBlank()) append("\n\nstderr:\n").append(stderr.trimEnd())
            if (!errmsg.isNullOrBlank()) append("\n\nTermux message:\n").append(errmsg.trimEnd())
        }
    }
}
