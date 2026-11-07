package org.atlas.prototype.observability.journal

/**
 * A name-only guard for callers that may later introduce a database builder.
 * It intentionally performs no path resolution, filesystem access, or database opening.
 */
object JournalDatabaseNameGuard {
    private val safeName = Regex("[A-Za-z0-9._-]{1,80}")

    fun isAllowed(name: String): Boolean =
        name != "." &&
            name != ".." &&
            safeName.matches(name) &&
            !name.equals("atlas-executions.db", ignoreCase = true)
}
