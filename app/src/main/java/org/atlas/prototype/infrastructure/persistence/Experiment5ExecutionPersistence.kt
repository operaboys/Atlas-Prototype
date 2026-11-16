package org.atlas.prototype.infrastructure.persistence

/**
 * Narrow persistence port used by the pure Experiment 5 transition engine.
 * Implementations must commit the Projection and its canonical Outbox row atomically.
 */
sealed interface Experiment5ExecutionReadResult {
    data class Found(val execution: Experiment5ExecutionEntity) : Experiment5ExecutionReadResult
    data object Missing : Experiment5ExecutionReadResult
    data object Failed : Experiment5ExecutionReadResult
}

interface Experiment5ExecutionPersistence {
    /** Returns unresolved projections, or null when the durable scan itself failed. */
    suspend fun getNonTerminal(): List<Experiment5ExecutionEntity>? = emptyList()

    suspend fun get(executionId: String): Experiment5ExecutionReadResult

    suspend fun create(
        execution: Experiment5ExecutionEntity,
        event: org.atlas.prototype.observability.model.AtlasEvent
    ): Experiment5ExecutionCommitResult

    suspend fun transition(
        expectedRevision: Long,
        nextExecution: Experiment5ExecutionEntity,
        event: org.atlas.prototype.observability.model.AtlasEvent
    ): Experiment5ExecutionCommitResult
}
