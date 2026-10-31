package org.atlas.prototype.domain.files

import java.util.UUID

@JvmInline value class ExecutionId(val value: String)
@JvmInline value class ActionType(val value: String)
@JvmInline value class ActionVersion(val value: Int)

enum class LocationKind { TERMUX_PATH, ANDROID_PATH, DOCUMENT_URI }
enum class ContextProvenance { EXPLICIT_SELECTION, ACTIVE_CONTEXT_RESOLUTION }
data class ParentLocationRef(val referenceId: String, val kind: LocationKind, val provenance: ContextProvenance)
enum class ConflictPolicy { CREATE_ONLY }
data class CreateDirectoryInput(val parent: ParentLocationRef, val directoryName: String, val conflictPolicy: ConflictPolicy = ConflictPolicy.CREATE_ONLY)

enum class ActionStatus { SUCCESS, FAILURE, UNKNOWN }
enum class ActionErrorCategory { INVALID_INPUT, CONFLICT, PERMISSION_DENIED, CAPABILITY_UNAVAILABLE, FILESYSTEM_FAILURE, ADAPTER_REJECTED }
enum class ActionErrorSource { VALIDATION, ADAPTER, RUNTIME }
data class ActionError(val category: ActionErrorCategory, val source: ActionErrorSource, val userMessage: String, val technicalDetails: String? = null)
data class CreatedLocationRef(val referenceId: String, val kind: LocationKind)
data class ActionResult(val executionId: ExecutionId, val actionType: ActionType, val actionVersion: ActionVersion, val status: ActionStatus, val summary: String, val createdLocation: CreatedLocationRef? = null, val error: ActionError? = null)

fun interface ExecutionIdGenerator { fun newId(): ExecutionId }
object UuidExecutionIdGenerator : ExecutionIdGenerator {
    override fun newId() = ExecutionId(UUID.randomUUID().toString())
}
const val CREATE_DIRECTORY_ACTION_TYPE = "atlas.files.create-directory"
const val CREATE_DIRECTORY_ACTION_VERSION = 1
