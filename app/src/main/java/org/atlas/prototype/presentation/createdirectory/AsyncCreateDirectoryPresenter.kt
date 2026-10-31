package org.atlas.prototype.presentation.createdirectory

import org.atlas.prototype.domain.files.AsyncCreateDirectoryCoordinator
import org.atlas.prototype.domain.files.AsyncCreateDirectoryCoordinator.Submission
import org.atlas.prototype.domain.files.CreateDirectoryInput
import org.atlas.prototype.domain.files.DirectoryExecution
import org.atlas.prototype.domain.files.DirectoryExecutionRepository
import org.atlas.prototype.domain.files.ExecutionId

/** Presentation boundary for the durable asynchronous CreateDirectory action. */
class AsyncCreateDirectoryPresenter(
    private val coordinator: AsyncCreateDirectoryCoordinator,
    private val repository: DirectoryExecutionRepository
) {
    fun submit(input: CreateDirectoryInput): Submission = coordinator.submit(input)

    fun execution(id: ExecutionId): DirectoryExecution? = repository.get(id)
}
