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

    @Test fun cyclicCauseChainIsBoundedAndNeverSerializesMessages() {
        val first = IllegalStateException("P2_PATH_/private/user/data")
        val second = IllegalArgumentException("P3_TOKEN_sk_live_private")
        first.initCause(second)
        second.initCause(first)

        val safe = ThrowableSanitizer.sanitize(first, DiagnosticCode.UNKNOWN_EXCEPTION, retryable = false)

        assertEquals(listOf(ExceptionKind.ILLEGAL_ARGUMENT), safe.causeKinds)
        assertTrue(safe.causeChainTruncated)
        assertFalse(safe.toString().contains("P2_PATH_"))
        assertFalse(safe.toString().contains("P3_TOKEN_"))
    }

    @Test fun stripsPathUriAndTokenSentinelsFromUntrustedFrameParts() {
        val error = IllegalStateException("private")
        error.stackTrace = arrayOf(
            StackTraceElement(
                "org.atlas.prototype.domain.ActionRunner_P2_PRIVATE_PATH",
                "dispatch",
                "/data/user/0/private/secret.kt",
                91
            ),
            StackTraceElement(
                "org.atlas.prototype.domain.ActionRunner",
                "sk_live_private-token",
                "ActionRunner.kt",
                92
            ),
            StackTraceElement(
                "com.vendor.private.Secret",
                "readCredential",
                "Secret.kt",
                93
            )
        )

        val safe = ThrowableSanitizer.sanitize(error, DiagnosticCode.EXECUTION_FAILED, retryable = false)

        assertEquals(1, safe.sanitizedFrames.size)
        assertEquals("dispatch", safe.sanitizedFrames.single().methodToken)
        assertFalse(safe.toString().contains("P2_PRIVATE_PATH"))
        assertFalse(safe.toString().contains("secret.kt"))
        assertFalse(safe.toString().contains("sk_live_private-token"))
        assertFalse(safe.toString().contains("com.vendor"))
    }

    @Test fun mapsVerifiedAtlasBoundariesToTheirDiagnosticComponents() {
        val classNames = listOf(
            "org.atlas.prototype.MainActivity",
            "org.atlas.prototype.MainActivity\$1",
            "org.atlas.prototype.TermuxResultReceiver",
            "org.atlas.prototype.TermuxResultReceiver\$Callback",
            "org.atlas.prototype.domain.ActionRunner",
            "org.atlas.prototype.infrastructure.persistence.ExecutionStartupRecovery",
            "org.atlas.prototype.infrastructure.persistence.ExecutionStartupRecovery\$RecoveryTask",
            "org.atlas.prototype.infrastructure.persistence.ExecutionJournalDao",
            "org.atlas.prototype.infrastructure.PermissionAdapter",
            "org.atlas.prototype.observability.codec.AtlasEventCodec",
            "org.atlas.prototype.observability.journal.ExecutionJournalRepository",
            "org.atlas.prototype.observability.sink.FileDiagnosticSink",
            "org.atlas.prototype.observability.validation.AtlasEventValidator",
            "org.atlas.prototype.observability.privacy.EventPrivacyPolicy",
            "org.atlas.prototype.observability.diagnostics.ThrowableSanitizer",
            "org.atlas.prototype.ApplicationHelper"
        )
        val expected = listOf(
            org.atlas.prototype.observability.model.ComponentCode.UI,
            org.atlas.prototype.observability.model.ComponentCode.UI,
            org.atlas.prototype.observability.model.ComponentCode.RESULT_RECEIVER,
            org.atlas.prototype.observability.model.ComponentCode.RESULT_RECEIVER,
            org.atlas.prototype.observability.model.ComponentCode.ACTION_ENGINE,
            org.atlas.prototype.observability.model.ComponentCode.RECOVERY,
            org.atlas.prototype.observability.model.ComponentCode.RECOVERY,
            org.atlas.prototype.observability.model.ComponentCode.ROOM,
            org.atlas.prototype.observability.model.ComponentCode.INFRASTRUCTURE,
            org.atlas.prototype.observability.model.ComponentCode.CODEC,
            org.atlas.prototype.observability.model.ComponentCode.JOURNAL,
            org.atlas.prototype.observability.model.ComponentCode.FILE_SINK,
            org.atlas.prototype.observability.model.ComponentCode.VALIDATOR,
            org.atlas.prototype.observability.model.ComponentCode.VALIDATOR,
            org.atlas.prototype.observability.model.ComponentCode.LOGGER,
            org.atlas.prototype.observability.model.ComponentCode.APPLICATION
        )
        val error = IllegalStateException("must-not-escape").apply {
            stackTrace = classNames.mapIndexed { index, className ->
                StackTraceElement(className, "method$index", "PrivateSource.kt", index + 1)
            }.toTypedArray()
        }

        val safe = ThrowableSanitizer.sanitize(
            error, DiagnosticCode.EXECUTION_FAILED, retryable = false,
            limits = SanitizerLimits(maxFrames = 32)
        )

        assertEquals(expected, safe.sanitizedFrames.map { it.componentCode })
        assertTrue(safe.sanitizedFrames.all { it.methodToken.startsWith("method") })
        assertFalse(safe.toString().contains("PrivateSource.kt"))
    }

    @Test fun dropsNegativeLineNumbersAndCredentialShapedMethodNames() {
        val error = IllegalStateException("private").apply {
            stackTrace = arrayOf(
                StackTraceElement("org.atlas.prototype.domain.ActionRunner", "negativeLine", "A.kt", -1),
                StackTraceElement("org.atlas.prototype.domain.ActionRunner", "sk_live_private", "B.kt", 20),
                StackTraceElement("org.atlas.prototype.domain.ActionRunner", "dispatch", "C.kt", 21)
            )
        }

        val safe = ThrowableSanitizer.sanitize(error, DiagnosticCode.EXECUTION_FAILED, retryable = false)

        assertEquals(1, safe.sanitizedFrames.size)
        assertEquals("dispatch", safe.sanitizedFrames.single().methodToken)
        assertEquals(21, safe.sanitizedFrames.single().lineNumber)
        assertFalse(safe.toString().contains("sk_live_private"))
    }

    @Test fun unknownExceptionTypeMapsToFixedCode() {
        class PrivateException : RuntimeException("must-not-escape")
        val safe = ThrowableSanitizer.sanitize(PrivateException(), DiagnosticCode.UNKNOWN_EXCEPTION, false)
        assertEquals(ExceptionKind.UNKNOWN_EXCEPTION, safe.exceptionKind)
        assertFalse(safe.toString().contains("must-not-escape"))
    }
}
