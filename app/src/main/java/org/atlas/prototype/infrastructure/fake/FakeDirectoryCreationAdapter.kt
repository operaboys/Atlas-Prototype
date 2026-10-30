package org.atlas.prototype.infrastructure.fake

import org.atlas.prototype.domain.files.CreatedLocationRef
import org.atlas.prototype.domain.files.DirectoryCreationOutcome
import org.atlas.prototype.domain.files.DirectoryCreationPort
import org.atlas.prototype.domain.files.DirectoryCreationRequest
import org.atlas.prototype.domain.files.LocationKind

/** UI demo only: this adapter never creates a real directory. */
class FakeDirectoryCreationAdapter : DirectoryCreationPort {
    override fun create(request: DirectoryCreationRequest): DirectoryCreationOutcome =
        DirectoryCreationOutcome.Created(
            CreatedLocationRef(
                referenceId = "fake:${request.executionId.value}/${request.directoryName}",
                kind = LocationKind.DOCUMENT_URI
            )
        )
}
