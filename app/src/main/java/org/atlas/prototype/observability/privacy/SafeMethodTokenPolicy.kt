package org.atlas.prototype.observability.privacy

/**
 * Shared allow-list for method identifiers captured in diagnostic stack frames.
 *
 * JVM method names are metadata, not arbitrary caller text, but synthetic or
 * malformed frames can still carry credential-shaped values. Keep the shape
 * bounded and reject known credential formats before any event boundary.
 */
object SafeMethodTokenPolicy {
    private val methodTokenPattern = Regex("[A-Za-z][A-Za-z0-9_]{0,63}")
    private val credentialShapedPatterns = listOf(
        Regex("(?i)(?:sk|pk)_(?:live|test)_[A-Za-z0-9_]+"),
        Regex("(?i)AIza[0-9A-Za-z_-]{20,}"),
        Regex("(?i)AKIA[0-9A-Z]{16}"),
        Regex("(?i)gh[pousr]_[A-Za-z0-9]{20,}")
    )

    fun allows(methodToken: String): Boolean =
        methodTokenPattern.matches(methodToken) &&
            credentialShapedPatterns.none { it.containsMatchIn(methodToken) }
}
