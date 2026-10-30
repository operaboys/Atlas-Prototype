package org.atlas.prototype.presentation.createdirectory

import org.atlas.prototype.domain.files.CreateDirectory
import org.atlas.prototype.domain.files.CreateDirectoryValidator
import org.atlas.prototype.infrastructure.fake.FakeDirectoryCreationAdapter

object CreateDirectoryDemoFactory {
    fun createPresenter() = CreateDirectoryPresenter(
        CreateDirectory(CreateDirectoryValidator(), FakeDirectoryCreationAdapter())
    )
}
