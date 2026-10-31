package org.atlas.prototype

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AtlasLoggerPrivacyTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test fun arbitraryMessageIsNeverPersisted() {
        AtlasLogger.initialize(context)
        val secret = "token=PRIVATE-TEST-SECRET /storage/emulated/0/Documents/private.txt"
        AtlasLogger.log("callback", secret)

        val stored = AtlasLogger.readAll()
        assertFalse(stored.contains("PRIVATE-TEST-SECRET"))
        assertFalse(stored.contains("/storage/emulated/0"))
        assertTrue(stored.contains("[callback]"))
    }

    @Test fun unknownStageIsNormalizedAndMessageDropped() {
        AtlasLogger.initialize(context)
        AtlasLogger.log("user-input-stage", "sensitive payload")

        val stored = AtlasLogger.readAll()
        assertTrue(stored.contains("[other]"))
        assertFalse(stored.contains("user-input-stage"))
        assertFalse(stored.contains("sensitive payload"))
    }

    @Test fun initializationDeletesLegacyFreeFormLog() {
        File(context.filesDir, "atlas-debug.log").writeText("old private output")
        AtlasLogger.initialize(context)

        assertFalse(File(context.filesDir, "atlas-debug.log").exists())
    }

    @Test fun clearRemovesDiagnosticEntriesWithoutWritingAnotherEntry() {
        AtlasLogger.initialize(context)
        AtlasLogger.log("callback", "anything")
        AtlasLogger.clear()

        assertEquals("", AtlasLogger.readAll())
    }
}
