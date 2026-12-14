package org.atlas.prototype.infrastructure.termux

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.atlas.prototype.TermuxResultFiles
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class G2SafResultDirectoryAccessTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val root = TermuxResultFiles.Directory(
        Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FAtlasResults"),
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
}
