package org.atlas.prototype.domain.files

class FakeDirectoryCreationAdapter(var nextOutcome: DirectoryCreationOutcome = DirectoryCreationOutcome.Created(CreatedLocationRef("fake:created-directory", LocationKind.DOCUMENT_URI))) : DirectoryCreationPort {
    var invocationCount: Int = 0
        private set
    var lastRequest: DirectoryCreationRequest? = null
        private set
    override fun create(request: DirectoryCreationRequest): DirectoryCreationOutcome {
        invocationCount++
        lastRequest = request
        return nextOutcome
    }
}
