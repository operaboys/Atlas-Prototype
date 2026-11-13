package org.atlas.prototype

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AtlasLoggerSanitizationTest {
    @Test fun redactsRawCallbackPayloadsAndErrorMessages() {
        val raw = "Parsed result; stdout=PRIVATE_OUTPUT; stderr=PRIVATE_ERROR; errmsg=PRIVATE_MESSAGE; exitCode=0"
        val safe = AtlasLogger.sanitizeMessage(raw)

        assertTrue(safe.contains("stdout=<redacted>"))
        assertTrue(safe.contains("stderr=<redacted>"))
        assertTrue(safe.contains("errmsg=<redacted>"))
        assertTrue(safe.contains("exitCode=0"))
        assertFalse(safe.contains("PRIVATE_"))
    }

    @Test fun redactsPathsAndContentUris() {
        val raw = "Selected; uri=content://com.android.externalstorage.documents/tree/primary%3ADocuments; path=/storage/emulated/0/Documents/AtlasResults"
        val safe = AtlasLogger.sanitizeMessage(raw)

        assertFalse(safe.contains("content://"))
        assertFalse(safe.contains("/storage/emulated/"))
        assertTrue(safe.contains("uri=<redacted>"))
        assertTrue(safe.contains("path=<redacted>"))
    }

    @Test fun preservesUsefulNonSensitiveDiagnosticMetadata() {
        val safe = AtlasLogger.sanitizeMessage(
            "Callback parsed; executionId=123e4567-e89b-12d3-a456-426614174000; exitCode=23; stdoutLength=48; background=true"
        )

        assertTrue(safe.contains("executionId=123e4567-e89b-12d3-a456-426614174000"))
        assertTrue(safe.contains("exitCode=23"))
        assertTrue(safe.contains("stdoutLength=48"))
        assertTrue(safe.contains("background=true"))
    }
}
