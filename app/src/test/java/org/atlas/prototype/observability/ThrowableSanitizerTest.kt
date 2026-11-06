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
        assertTrue(safe.sanitizedFrames.size <= 1)
    }

    @Test fun excludesFrameworkAndThirdPartyFrames() {
        val error = IllegalStateException("private")
        error.stackTrace = arrayOf(
            StackTraceElement("com.vendor.private.Secret", "leakToken", "Secret.kt", 99),
            StackTraceElement("org.atlas.prototype.domain.ActionRunner", "dispatch", "ActionRunner.kt", 12)
        )
        val safe = ThrowableSanitizer.sanitize(error, DiagnosticCode.EXECUTION_FAILED, false)
        assertEquals(1, safe.sanitizedFrames.size)
        assertEquals("dispatch", safe.sanitizedFrames.single().methodToken)
        assertFalse(safe.toString().contains("com.vendor"))
        assertFalse(safe.toString().contains("Secret.kt"))
    }

    @Test fun unknownExceptionTypeMapsToFixedCode() {
        class PrivateException : RuntimeException("must-not-escape")
        val safe = ThrowableSanitizer.sanitize(PrivateException(), DiagnosticCode.UNKNOWN_EXCEPTION, false)
        assertEquals(ExceptionKind.UNKNOWN_EXCEPTION, safe.exceptionKind)
        assertFalse(safe.toString().contains("must-not-escape"))
    }
}
