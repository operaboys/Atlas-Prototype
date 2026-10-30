package org.atlas.prototype.domain.files

class CreateDirectory(private val validator: CreateDirectoryValidator, private val port: DirectoryCreationPort, private val idGenerator: ExecutionIdGenerator = UuidExecutionIdGenerator) {
    fun execute(input: CreateDirectoryInput): ActionResult {
        val id = idGenerator.newId()
        val validation = validator.validate(input)
        if (!validation.isValid) return ActionResult(id, ActionType(CREATE_DIRECTORY_ACTION_TYPE), ActionVersion(CREATE_DIRECTORY_ACTION_VERSION), ActionStatus.FAILURE, "The directory request was not valid.", error = validation.errors.first())
        val request = DirectoryCreationRequest(id, input.parent, input.directoryName, input.conflictPolicy)
        return try {
            when (val outcome = port.create(request)) {
                is DirectoryCreationOutcome.Created -> ActionResult(id, ActionType(CREATE_DIRECTORY_ACTION_TYPE), ActionVersion(CREATE_DIRECTORY_ACTION_VERSION), ActionStatus.SUCCESS, "Directory created.", createdLocation = outcome.location)
                DirectoryCreationOutcome.Conflict -> failure(id, ActionErrorCategory.CONFLICT, "A folder with that name already exists.")
                DirectoryCreationOutcome.PermissionDenied -> failure(id, ActionErrorCategory.PERMISSION_DENIED, "Atlas cannot access the selected folder.")
                DirectoryCreationOutcome.CapabilityUnavailable -> failure(id, ActionErrorCategory.CAPABILITY_UNAVAILABLE, "Directory creation is currently unavailable.")
                is DirectoryCreationOutcome.Failed -> ActionResult(id, ActionType(CREATE_DIRECTORY_ACTION_TYPE), ActionVersion(CREATE_DIRECTORY_ACTION_VERSION), ActionStatus.FAILURE, "Directory creation failed.", error = ActionError(ActionErrorCategory.FILESYSTEM_FAILURE, ActionErrorSource.RUNTIME, "The folder could not be created.", outcome.safeReason))
                DirectoryCreationOutcome.Unknown -> ActionResult(id, ActionType(CREATE_DIRECTORY_ACTION_TYPE), ActionVersion(CREATE_DIRECTORY_ACTION_VERSION), ActionStatus.UNKNOWN, "The outcome could not be confirmed.")
                DirectoryCreationOutcome.RejectedBeforeDispatch -> failure(id, ActionErrorCategory.ADAPTER_REJECTED, "The operation was rejected before it started.")
            }
        } catch (e: Exception) {
            ActionResult(id, ActionType(CREATE_DIRECTORY_ACTION_TYPE), ActionVersion(CREATE_DIRECTORY_ACTION_VERSION), ActionStatus.UNKNOWN, "The outcome could not be confirmed.", error = ActionError(ActionErrorCategory.FILESYSTEM_FAILURE, ActionErrorSource.RUNTIME, "The outcome could not be confirmed.", e.javaClass.simpleName))
        }
    }
    private fun failure(id: ExecutionId, category: ActionErrorCategory, message: String) =
        ActionResult(id, ActionType(CREATE_DIRECTORY_ACTION_TYPE), ActionVersion(CREATE_DIRECTORY_ACTION_VERSION), ActionStatus.FAILURE, message, error = ActionError(category, ActionErrorSource.ADAPTER, message))
}
