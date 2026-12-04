package org.atlas.prototype

enum class TermuxResultOutcome {
    SUCCESS, FAILURE, UNKNOWN;

    companion object {
        fun fromExitCode(exitCode: Int?): TermuxResultOutcome = when (exitCode) {
            null -> UNKNOWN
            0 -> SUCCESS
            else -> FAILURE
        }
    }
}

/**
 * Typed, callback-independent evidence from a completed Termux Result File set.
 * The completion marker and readable output are not themselves proof of success.
 */
data class TermuxResultFileInspection(
    val completionMarkerPresent: Boolean,
    val payloadReadable: Boolean,
    val exitCodeText: String?,
    val exitCode: Int?,
    val authoritativeOutcome: TermuxResultOutcome
)

object TermuxResultFileInspectionParser {
    fun inspect(
        completionMarkerPresent: Boolean,
        stdout: String?,
        stderr: String?,
        errmsg: String?,
        exitCodeText: String?
    ): TermuxResultFileInspection {
        val normalized = exitCodeText?.trim()
        val parsed = if (completionMarkerPresent &&
            normalized != null &&
            normalized.matches(Regex("-?[0-9]+"))
        ) normalized.toIntOrNull() else null
        val outcome = TermuxResultOutcome.fromExitCode(parsed)
        return TermuxResultFileInspection(
            completionMarkerPresent = completionMarkerPresent,
            payloadReadable = stdout != null || stderr != null || errmsg != null,
            exitCodeText = normalized,
            exitCode = parsed,
            authoritativeOutcome = outcome
        )
    }
}
