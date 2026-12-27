package io.grimoire.app.ui.screen.extensions

import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.extension.TofuConfirmationRequest
import org.junit.Assert.*
import org.junit.Test

class InstallDialogsTest {
    @Test fun bothInstallDecisionsBlockCloudIntroUpdateAndMissingSourcePrompts() {
        val trust = TofuConfirmationRequest(emptyList(), RepoEntity(1, "Example", "https://example.org"), "aa")
        for (dialogs in listOf(InstallDialogs(trust, null), InstallDialogs(null, "Book"))) {
            assertTrue(dialogs.visible)
            assertFalse(dialogs.allowUpdate(cloudIntroOpen = false))
            assertTrue(dialogs.blockCloudIntro(cloudIntroOpen = false, updateReady = false))
            assertTrue(dialogs.blockCloudIntro(cloudIntroOpen = true, updateReady = true))
        }
        val clear = InstallDialogs(null, null)
        assertFalse(clear.visible)
        assertTrue(clear.allowUpdate(false))
        assertFalse(clear.allowUpdate(true))
        assertFalse(clear.blockCloudIntro(false, false))
        assertTrue(clear.blockCloudIntro(false, true))
        assertFalse(clear.blockCloudIntro(true, true))
    }
}
