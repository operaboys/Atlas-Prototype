package org.atlas.prototype.infrastructure.termux

import android.content.ContentResolver
import android.content.Context
import android.database.MatrixCursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.test.core.app.ApplicationProvider
import org.atlas.prototype.TermuxResultFiles
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.FileNotFoundException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
private val G2SafTestRootUri: Uri = Uri.parse(
    "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FAtlasResults"
)

class G2SafResultDirectoryAccessTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val root = TermuxResultFiles.Directory(
        G2SafTestRootUri,
        G2TermuxProtocol.RESULTS_ROOT_PATH
    )

    private class FakeGateway : G2SafResultDocumentGateway {
        val created = mutableListOf<String>()
        val reads = mutableListOf<String>()
        var marker: String? = "ATLAS_G2_RESULT_V1\nexecutionId=g2-execution-0001"

        override fun createDirectory(context: Context, treeUri: Uri, directoryId: String): Boolean {
            created += directoryId
            return true
        }

        override fun readMarker(context: Context, treeUri: Uri, directoryId: String): String? {
            reads += directoryId
            return marker
        }
    }

    private class FakeOperations(
        vararg results: G2SafDocumentLookup
    ) : G2SafDocumentOperations {
        private val queuedResults = results.toMutableList()
        val queriedUris = mutableListOf<Uri>()
        var createCalls = 0
        var returnUnexpectedCreatedId = false

        override fun queryMetadata(
            resolver: ContentResolver,
            uri: Uri
        ): G2SafDocumentLookup {
            queriedUris += uri
            return queuedResults.removeAt(0)
        }

        override fun createDocument(
            resolver: ContentResolver,
            parentUri: Uri,
            mimeType: String,
            displayName: String
        ): Uri? {
            createCalls++
            val parentId = DocumentsContract.getTreeDocumentId(G2SafTestRootUri)
            val createdId = if (returnUnexpectedCreatedId) "$parentId/unexpected" else "$parentId/$displayName"
            return DocumentsContract.buildDocumentUriUsingTree(G2SafTestRootUri, createdId)
        }
    }

    @Test
    fun allocatorCreatesOneUniquePhaseDirectoryUnderTheExactApprovedRoot() {
        val gateway = FakeGateway()
        val access = G2SafResultDirectoryAccess(
            context,
            G2SafResultRootProvider { root },
            gateway,
            { "result-phase-0001" }
        )

        val directory = access.allocate("g2-execution-0001", G2TermuxProtocol.CREATE)

        assertEquals("result-phase-0001", directory?.id)
        assertEquals(
            G2TermuxProtocol.RESULTS_ROOT_PATH + "/result-phase-0001",
            directory?.absolutePath
        )
        assertEquals(listOf("result-phase-0001"), gateway.created)
    }

    @Test
    fun resultReadUsesOnlyTheExactRegisteredDirectoryId() {
        val gateway = FakeGateway()
        val access = G2SafResultDirectoryAccess(
            context,
            G2SafResultRootProvider { root },
            gateway,
            { "result-phase-0002" }
        )

        val files = access.readExact("result-phase-0002")

        assertEquals("ATLAS_G2_RESULT_V1\nexecutionId=g2-execution-0001", files?.get(G2TermuxProtocol.MARKER_FILE))
        assertEquals(listOf("result-phase-0002"), gateway.reads)
    }

    @Test
    fun nestedOrUnapprovedRootIsRejectedBeforeAnySafOperation() {
        val gateway = FakeGateway()
        val nested = root.copy(filesystemPath = G2TermuxProtocol.RESULTS_ROOT_PATH + "/nested")
        val access = G2SafResultDirectoryAccess(
            context,
            G2SafResultRootProvider { nested },
            gateway,
            { "result-phase-0003" }
        )

        assertNull(access.allocate("g2-execution-0001", G2TermuxProtocol.VERIFY))
        assertNull(access.readExact("result-phase-0003"))
        assertTrue(gateway.created.isEmpty())
        assertTrue(gateway.reads.isEmpty())
    }

    @Test
    fun invalidDirectoryIdentityIsNeverPassedToSafGateway() {
        val gateway = FakeGateway()
        val access = G2SafResultDirectoryAccess(
            context,
            G2SafResultRootProvider { root },
            gateway
        )

        assertNull(access.readExact("../outside"))
        assertTrue(gateway.reads.isEmpty())
    }

    @Test
    fun nullCursorIsUnknownRatherThanDefinitelyMissing() {
        assertSame(G2SafDocumentLookup.Unknown, querySafDocumentMetadata { null })
    }

    @Test
    fun emptyCursorIsUnknownRatherThanDefinitelyMissing() {
        val cursor = MatrixCursor(arrayOf(Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE))

        assertSame(G2SafDocumentLookup.Unknown, querySafDocumentMetadata { cursor })
        assertTrue(cursor.isClosed)
    }

    @Test
    fun fileNotFoundFromExactDocumentQueryIsTheOnlyDefinitiveMissingSignal() {
        assertSame(
            G2SafDocumentLookup.DefinitelyMissing,
            querySafDocumentMetadata { throw FileNotFoundException("exact document does not exist") }
        )
    }

    @Test
    fun providerFailureIsUnknown() {
        assertSame(
            G2SafDocumentLookup.Unknown,
            querySafDocumentMetadata { throw SecurityException("provider access unavailable") }
        )
    }

    @Test
    fun malformedMetadataCursorIsUnknown() {
        val cursor = MatrixCursor(arrayOf(Document.COLUMN_SIZE)).apply {
            addRow(arrayOf(12L))
        }

        assertSame(G2SafDocumentLookup.Unknown, querySafDocumentMetadata { cursor })
        assertTrue(cursor.isClosed)
    }

    @Test
    fun validSingleDocumentCursorReturnsFoundMetadata() {
        val cursor = MatrixCursor(arrayOf(Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)).apply {
            addRow(arrayOf(Document.MIME_TYPE_DIR, 0L))
        }

        assertEquals(
            G2SafDocumentLookup.Found(Document.MIME_TYPE_DIR, 0L),
            querySafDocumentMetadata { cursor }
        )
        assertTrue(cursor.isClosed)
    }

    @Test
    fun multipleRowsFromAnExactDocumentQueryAreUnknown() {
        val cursor = MatrixCursor(arrayOf(Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)).apply {
            addRow(arrayOf(Document.MIME_TYPE_DIR, 0L))
            addRow(arrayOf(Document.MIME_TYPE_DIR, 0L))
        }

        assertSame(G2SafDocumentLookup.Unknown, querySafDocumentMetadata { cursor })
        assertTrue(cursor.isClosed)
    }

    @Test
    fun parentMustBeConfirmedAsADirectoryBeforeTargetLookupOrCreation() {
        val missingParent = FakeOperations(G2SafDocumentLookup.DefinitelyMissing)
        val missingParentGateway = AndroidG2SafResultDocumentGateway(missingParent)

        assertFalse(missingParentGateway.createDirectory(context, root.uri, "result-phase-0004"))
        assertEquals(1, missingParent.queriedUris.size)
        assertEquals(0, missingParent.createCalls)

        val fileParent = FakeOperations(G2SafDocumentLookup.Found("text/plain", 0L))
        val fileParentGateway = AndroidG2SafResultDocumentGateway(fileParent)

        assertFalse(fileParentGateway.createDirectory(context, root.uri, "result-phase-0005"))
        assertEquals(1, fileParent.queriedUris.size)
        assertEquals(0, fileParent.createCalls)
    }

    @Test
    fun unknownParentDoesNotQueryTargetOrCallCreateDocument() {
        val operations = FakeOperations(G2SafDocumentLookup.Unknown)
        val gateway = AndroidG2SafResultDocumentGateway(operations)

        assertFalse(gateway.createDirectory(context, root.uri, "result-phase-0010"))
        assertEquals(1, operations.queriedUris.size)
        assertEquals(0, operations.createCalls)
    }

    @Test
    fun unknownTargetNeverCallsCreateDocument() {
        val operations = FakeOperations(
            G2SafDocumentLookup.Found(Document.MIME_TYPE_DIR, null),
            G2SafDocumentLookup.Unknown
        )
        val gateway = AndroidG2SafResultDocumentGateway(operations)

        assertFalse(gateway.createDirectory(context, root.uri, "result-phase-0006"))
        assertEquals(2, operations.queriedUris.size)
        assertEquals(0, operations.createCalls)
    }

    @Test
    fun existingTargetNeverCallsCreateDocument() {
        val operations = FakeOperations(
            G2SafDocumentLookup.Found(Document.MIME_TYPE_DIR, null),
            G2SafDocumentLookup.Found(Document.MIME_TYPE_DIR, null)
        )
        val gateway = AndroidG2SafResultDocumentGateway(operations)

        assertFalse(gateway.createDirectory(context, root.uri, "result-phase-0007"))
        assertEquals(0, operations.createCalls)
    }

    @Test
    fun createDocumentIsCalledOnlyAfterConfirmedParentAndDefinitivelyMissingExactTarget() {
        val operations = FakeOperations(
            G2SafDocumentLookup.Found(Document.MIME_TYPE_DIR, null),
            G2SafDocumentLookup.DefinitelyMissing
        )
        val gateway = AndroidG2SafResultDocumentGateway(operations)

        assertTrue(gateway.createDirectory(context, root.uri, "result-phase-0008"))
        assertEquals(2, operations.queriedUris.size)
        assertEquals(
            "primary:Documents/AtlasResults/result-phase-0008",
            DocumentsContract.getDocumentId(operations.queriedUris[1])
        )
        assertEquals(1, operations.createCalls)
    }

    @Test
    fun unexpectedCreatedDocumentIdIsRejected() {
        val operations = FakeOperations(
            G2SafDocumentLookup.Found(Document.MIME_TYPE_DIR, null),
            G2SafDocumentLookup.DefinitelyMissing
        ).apply {
            returnUnexpectedCreatedId = true
        }
        val gateway = AndroidG2SafResultDocumentGateway(operations)

        assertFalse(gateway.createDirectory(context, root.uri, "result-phase-0009"))
        assertEquals(1, operations.createCalls)
    }
}
