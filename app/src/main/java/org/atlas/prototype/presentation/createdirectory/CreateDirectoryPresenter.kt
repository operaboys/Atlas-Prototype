package org.atlas.prototype.presentation.createdirectory

import org.atlas.prototype.domain.files.*

/** Thin presentation boundary. The parent is a fake demo reference, not a real folder. */
class CreateDirectoryPresenter(private val action: CreateDirectory) {
    fun createDemoDirectory(name: String): ActionResult =
        action.execute(
            CreateDirectoryInput(
                parent = ParentLocationRef(
                    referenceId = "demo-parent-not-a-real-folder",
                    kind = LocationKind.DOCUMENT_URI,
                    provenance = ContextProvenance.EXPLICIT_SELECTION
                ),
                directoryName = name,
                conflictPolicy = ConflictPolicy.CREATE_ONLY
            )
        )
}
