package org.atlas.prototype.domain.files

data class ValidationResult(val errors: List<ActionError>) {
    val isValid: Boolean get() = errors.isEmpty()
}
class CreateDirectoryValidator {
    fun validate(input: CreateDirectoryInput): ValidationResult {
        val errors = mutableListOf<ActionError>()
        fun invalid(message: String) {
            errors += ActionError(ActionErrorCategory.INVALID_INPUT, ActionErrorSource.VALIDATION, message)
        }
        if (input.parent.referenceId.isBlank()) invalid("Choose a parent folder.")
        if (input.parent.provenance != ContextProvenance.EXPLICIT_SELECTION) invalid("The parent folder must be selected explicitly.")
        val name = input.directoryName
        if (name.isBlank()) invalid("Enter a folder name.")
        else {
            if (name == "." || name == "..") invalid("The folder name is not valid.")
            if (name.any { it == '/' || it == '\\' || it.isISOControl() }) invalid("Use one folder name without separators or control characters.")
        }
        if (input.conflictPolicy != ConflictPolicy.CREATE_ONLY) invalid("The requested conflict policy is not supported.")
        return ValidationResult(errors)
    }
}
