package org.atlas.prototype.observability

import org.atlas.prototype.observability.diagnostics.SanitizerLimits
import org.atlas.prototype.observability.diagnostics.ThrowableSanitizer
import org.atlas.prototype.observability.model.ExceptionKind
import org.atlas.prototype.observability.taxonomy.DiagnosticCode
import org.junit.Assert.*
import org.junit.Test

class ThrowableSanitizerTest {
    @Test fun retainsUsefulAllowListedMetadataButNeverExceptionMessage() {
        val secret = "PRIVATE_PATH_/data/user/0/secret-token"
        val error = IllegalStateException(secret, IllegalArgumentException("COMMAND=private"))
        val safe = ThrowableSanitizer.sanitize(error, DiagnosticCode.EXECUTION_FAILED, retryable = false)

        assertEquals(ExceptionKind.ILLEGAL_STATE, safe.exceptionKind)
        assertEquals(listOf(ExceptionKind.ILLEGAL_ARGUMENT), safe.causeKinds)
        assertEquals(DiagnosticCode.EXECUTION_FAILED, safe.diagnosticCode)
        assertFalse(safe.metadataOmitted)
        assertFalse(safe.toString().contains(secret))
        assertFalse(safe.toString().contains("COMMAND"))
    }

    @Test fun boundsCauseAndFrameMetadata() {
        val error = IllegalStateException("never serialize")
        val safe = ThrowableSanitizer.sanitize(
            error,
            DiagnosticCode.UNKNOWN_EXCEPTION,
            retryable = true,
            limits = SanitizerLimits(maxCauseDepth = 0, maxFrames = 1)
        )
        assertTrue(safe.causeKinds.isEmpty())
        assertTrue(safe.framesTruncated || safe.sanitizedFrames.size <= 1)
    }

    @Test fun unknownExceptionTypeMapsToFixedCode() {
        class PrivateException : RuntimeException("must-not-escape")
        val safe = ThrowableSanitizer.sanitize(PrivateException(), DiagnosticCode.UNKNOWN_EXCEPTION, false)
        assertEquals(ExceptionKind.UNKNOWN_EXCEPTION, safe.exceptionKind)
        assertFalse(safe.toString().contains("must-not-escape"))
    }
}
