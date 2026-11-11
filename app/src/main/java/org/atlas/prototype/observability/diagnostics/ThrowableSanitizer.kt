package org.atlas.prototype.observability.diagnostics

import org.atlas.prototype.observability.model.ComponentCode
import org.atlas.prototype.observability.model.DiagnosticErrorAttributes
import org.atlas.prototype.observability.model.ExceptionKind
import org.atlas.prototype.observability.model.SanitizedStackFrame
import org.atlas.prototype.observability.privacy.SafeMethodTokenPolicy
import org.atlas.prototype.observability.taxonomy.DiagnosticCode
import java.io.IOException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.TimeoutException

data class SanitizerLimits(
    val maxCauseDepth: Int = 4,
    val maxFrames: Int = 8
) {
    init {
        require(maxCauseDepth in 0..16)
        require(maxFrames in 0..32)
    }
}

object ThrowableSanitizer {
    fun sanitize(
        throwable: Throwable,
        diagnosticCode: DiagnosticCode,
        retryable: Boolean,
        limits: SanitizerLimits = SanitizerLimits()
    ): DiagnosticErrorAttributes {
        return try {
            val rootKind = classify(throwable)
            val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
            seen.add(throwable)
            val causes = ArrayList<ExceptionKind>()
            var current = throwable.cause
            var truncatedCauses = false
            var depth = 0
            while (current != null) {
                if (!seen.add(current)) {
                    truncatedCauses = true
                    break
                }
                if (depth >= limits.maxCauseDepth) {
                    truncatedCauses = true
                    break
                }
                causes.add(classify(current))
                depth++
                current = current.cause
            }

            val allFrames = throwable.stackTrace
            val eligibleFrames = allFrames.mapNotNull { frame ->
                val component = componentFor(frame.className) ?: return@mapNotNull null
                if (frame.lineNumber < 0 || !SafeMethodTokenPolicy.allows(frame.methodName)) {
                    return@mapNotNull null
                }
                SanitizedStackFrame(component, frame.methodName, frame.lineNumber)
            }
            val frames = eligibleFrames.take(limits.maxFrames)
            val framesTruncated = eligibleFrames.size > limits.maxFrames
            DiagnosticErrorAttributes(
                exceptionKind = rootKind,
                causeKinds = causes.toList(),
                sanitizedFrames = frames.toList(),
                diagnosticCode = diagnosticCode,
                retryable = retryable,
                causeChainTruncated = truncatedCauses,
                framesTruncated = framesTruncated
            )
        } catch (_: Throwable) {
            DiagnosticErrorAttributes(
                exceptionKind = ExceptionKind.UNKNOWN_EXCEPTION,
                causeKinds = emptyList(),
                sanitizedFrames = emptyList(),
                diagnosticCode = diagnosticCode,
                retryable = retryable,
                metadataOmitted = true
            )
        }
    }

    private fun classify(throwable: Throwable): ExceptionKind = when (throwable) {
        is IllegalArgumentException -> ExceptionKind.ILLEGAL_ARGUMENT
        is IllegalStateException -> ExceptionKind.ILLEGAL_STATE
        is NullPointerException -> ExceptionKind.NULL_POINTER
        is IOException -> ExceptionKind.IO
        is SecurityException -> ExceptionKind.SECURITY
        is TimeoutException -> ExceptionKind.TIMEOUT
        is UnsupportedOperationException -> ExceptionKind.UNSUPPORTED_OPERATION
        is InterruptedException -> ExceptionKind.INTERRUPTED
        else -> ExceptionKind.UNKNOWN_EXCEPTION
    }

    private fun isClassOrNested(className: String, qualifiedName: String): Boolean =
        className == qualifiedName || className.startsWith("${qualifiedName}\$")

    private fun componentFor(className: String): ComponentCode? = when {
        isClassOrNested(className, "org.atlas.prototype.MainActivity") -> ComponentCode.UI
        isClassOrNested(className, "org.atlas.prototype.TermuxResultReceiver") -> ComponentCode.RESULT_RECEIVER
        isClassOrNested(className, "org.atlas.prototype.infrastructure.persistence.ExecutionStartupRecovery") -> ComponentCode.RECOVERY
        className.startsWith("org.atlas.prototype.domain.") -> ComponentCode.ACTION_ENGINE
        className.startsWith("org.atlas.prototype.infrastructure.persistence.") -> ComponentCode.ROOM
        className.startsWith("org.atlas.prototype.infrastructure.") -> ComponentCode.INFRASTRUCTURE
        className.startsWith("org.atlas.prototype.observability.codec.") -> ComponentCode.CODEC
        className.startsWith("org.atlas.prototype.observability.journal.") -> ComponentCode.JOURNAL
        className.startsWith("org.atlas.prototype.observability.sink.") -> ComponentCode.FILE_SINK
        className.startsWith("org.atlas.prototype.observability.validation.") ||
            className.startsWith("org.atlas.prototype.observability.privacy.") -> ComponentCode.VALIDATOR
        className.startsWith("org.atlas.prototype.observability.") -> ComponentCode.LOGGER
        className.startsWith("org.atlas.prototype.") -> ComponentCode.APPLICATION
        else -> null
    }
}
