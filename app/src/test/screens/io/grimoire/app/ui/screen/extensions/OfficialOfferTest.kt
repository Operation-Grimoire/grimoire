package io.grimoire.app.ui.screen.extensions

import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.grimoire.app.R
import io.grimoire.app.data.preferences.ExtensionChoices
import io.grimoire.app.testing.ScreenTest
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test

class OfficialOfferTest : ScreenTest() {
    @Test fun oneOfficialExtensionInstallsDirectly() {
        val books = OfferedExtension("com.example.books", "Books", "en")
        val endpoint = OfferEndpoint.Official
        val offer = RepoOffer("repo", "Example", listOf(books), endpoint, endpoint.url, localEnabled = true)
        val access = MutableStateFlow<OfferAccess?>(OfferAccess("a"))
        var installed = emptyList<String>()
        val fake = FakeExtensionSync(ExtensionSyncState("a", ExtensionChoices(true, true), listOf(offer)))
        fake.onInstall = { _, packages -> installed = packages }
        compose.setContent { ExtensionCatalog(fake, access) {} }
        compose.onNodeWithText(context.getString(R.string.action_install)).performClick()
        compose.runOnIdle {
            assertEquals(listOf(books.pkg), installed)
            assertEquals(0, fake.reviews)
        }
    }
}
