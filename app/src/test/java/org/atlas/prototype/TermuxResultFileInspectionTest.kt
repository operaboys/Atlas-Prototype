package org.atlas.prototype

import org.junit.Assert.*
import org.junit.Test

class TermuxResultFileInspectionTest {
    @Test
    fun zeroExitCodeIsAuthoritativeSuccessOnlyWithCompletionMarker() {
        val result = TermuxResultFileInspectionParser.inspect(true, "output", null, null, "0")
        assertEquals(0, result.exitCode)
        assertEquals(TermuxResultOutcome.SUCCESS, result.authoritativeOutcome)
        assertTrue(result.completionMarkerPresent)
        assertTrue(result.payloadReadable)
    }

    @Test
    fun nonZeroIntegerExitCodeIsAuthoritativeFailure() {
        val result = TermuxResultFileInspectionParser.inspect(true, null, "error", null, "23")
        assertEquals(23, result.exitCode)
        assertEquals(TermuxResultOutcome.FAILURE, result.authoritativeOutcome)
    }

    @Test
    fun missingOrMalformedExitCodeRemainsUnknown() {
        listOf(null, "", "unknown", "0x", "1.0", "2147483648").forEach { raw ->
            val result = TermuxResultFileInspectionParser.inspect(true, "output", null, null, raw)
            assertNull(result.exitCode)
            assertEquals(TermuxResultOutcome.UNKNOWN, result.authoritativeOutcome)
        }
    }

    @Test
    fun exitCodeMapsToExplicitDisplayOutcome() {
        assertEquals(TermuxResultOutcome.SUCCESS, TermuxResultOutcome.fromExitCode(0))
        assertEquals(TermuxResultOutcome.FAILURE, TermuxResultOutcome.fromExitCode(23))
        assertEquals(TermuxResultOutcome.UNKNOWN, TermuxResultOutcome.fromExitCode(null))
    }

    @Test
    fun exitCodeWithoutCompletionMarkerIsNotAuthoritative() {
        val result = TermuxResultFileInspectionParser.inspect(false, "output", null, null, "0")
        assertNull(result.exitCode)
        assertEquals(TermuxResultOutcome.UNKNOWN, result.authoritativeOutcome)
    }
}
