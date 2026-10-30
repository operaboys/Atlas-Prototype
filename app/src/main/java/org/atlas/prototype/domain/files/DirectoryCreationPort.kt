package org.atlas.prototype.domain.files

data class DirectoryCreationRequest(val executionId: ExecutionId, val parent: ParentLocationRef, val directoryName: String, val conflictPolicy: ConflictPolicy)
sealed interface DirectoryCreationOutcome {
    data class Created(val location: CreatedLocationRef) : DirectoryCreationOutcome
    data object Conflict : DirectoryCreationOutcome
    data object PermissionDenied : DirectoryCreationOutcome
    data object CapabilityUnavailable : DirectoryCreationOutcome
    data class Failed(val safeReason: String? = null) : DirectoryCreationOutcome
    data object Unknown : DirectoryCreationOutcome
    data object RejectedBeforeDispatch : DirectoryCreationOutcome
}
fun interface DirectoryCreationPort { fun create(request: DirectoryCreationRequest): DirectoryCreationOutcome }
