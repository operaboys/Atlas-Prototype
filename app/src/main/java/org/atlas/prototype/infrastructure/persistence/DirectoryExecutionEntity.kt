package org.atlas.prototype.infrastructure.persistence

import androidx.room.Entity
import androidx.room.PrimaryKey
import org.atlas.prototype.domain.files.*

@Entity(tableName = "directory_executions")
data class DirectoryExecutionEntity(
    @PrimaryKey val executionId: String,
    val status: String,
    val createdLocationReference: String?,
    val createdLocationKind: String?,
    val errorCategory: String?,
    val errorSource: String?,
    val errorUserMessage: String?,
    val errorTechnicalDetails: String?,
    val parentReferenceId: String?,
    val parentKind: String?,
    val parentProvenance: String?,
    val directoryName: String?,
    val conflictPolicy: String?,
    val revision: Long
) {
    fun toDomain(): DirectoryExecution = DirectoryExecution(
        executionId = ExecutionId(executionId),
        status = DirectoryExecutionStatus.valueOf(status),
        createdLocation = if (createdLocationReference != null && createdLocationKind != null)
            CreatedLocationRef(createdLocationReference, LocationKind.valueOf(createdLocationKind)) else null,
        error = if (errorCategory != null && errorSource != null && errorUserMessage != null)
            ActionError(
                ActionErrorCategory.valueOf(errorCategory),
                ActionErrorSource.valueOf(errorSource),
                errorUserMessage,
                errorTechnicalDetails
            ) else null,
        request = if (
            parentReferenceId != null && parentKind != null && parentProvenance != null &&
            directoryName != null && conflictPolicy != null
        ) DirectoryExecutionRequestSnapshot(
            parentReferenceId,
            LocationKind.valueOf(parentKind),
            ContextProvenance.valueOf(parentProvenance),
            directoryName,
            ConflictPolicy.valueOf(conflictPolicy)
        ) else null,
        revision = revision
    )

    companion object {
        fun fromDomain(value: DirectoryExecution) = DirectoryExecutionEntity(
            executionId = value.executionId.value,
            status = value.status.name,
            createdLocationReference = value.createdLocation?.referenceId,
            createdLocationKind = value.createdLocation?.kind?.name,
            errorCategory = value.error?.category?.name,
            errorSource = value.error?.source?.name,
            errorUserMessage = value.error?.userMessage,
            errorTechnicalDetails = value.error?.technicalDetails,
            parentReferenceId = value.request?.parentReferenceId,
            parentKind = value.request?.parentKind?.name,
            parentProvenance = value.request?.parentProvenance?.name,
            directoryName = value.request?.directoryName,
            conflictPolicy = value.request?.conflictPolicy?.name,
            revision = value.revision
        )
    }
}
