package io.grimoire.app.ui.screen.extensions

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.extension.TofuConfirmationRequest
import io.grimoire.app.extension.repo.RemoteExtension
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import io.grimoire.app.R
import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountProblem
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.ui.screen.settings.account.AccountSettingsContent
import io.grimoire.app.data.preferences.ExtensionChoices
import io.grimoire.app.ui.cloud.ExtensionQuestion
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ExtensionSyncUiTest {
    @get:Rule val compose = createComposeRule()

    private val books = OfferedExtension("com.example.books", "Books", "en")
    private val tales = OfferedExtension("com.example.tales", "Tales", "en")
    private val endpoint = OfferEndpoint.Custom("https://example.org/index.json", "example.org")
    private val accountAccess = MutableStateFlow<OfferAccess?>(OfferAccess("a"))
    private val repo = RepoOffer("repo", "Example", listOf(books, tales), endpoint)
    private val fake = FakeExtensionSync(ExtensionSyncState("a", ExtensionChoices(true, true), listOf(repo)))
    private fun label(res: Int, vararg args: Any) =
        InstrumentationRegistry.getInstrumentation().targetContext.getString(res, *args)

    @Test fun reviewIsExplicitRetriesAndOnlyOffersAvailablePackages() {
        val response = CompletableDeferred<List<OfferedExtension>>()
        fake.reviewResult = { if (fake.reviews == 1) error("offline") else response.await() }
        compose.setContent { ExtensionCatalog(fake, accountAccess) {} }
        compose.waitForIdle()
        assertEquals(0, fake.reviews)
        compose.onNodeWithText(repo.name).performClick()
        compose.onNodeWithText(label(R.string.action_retry)).performClick()
        compose.onNode(hasProgressBarRangeInfo(androidx.compose.ui.semantics.ProgressBarRangeInfo.Indeterminate))
            .assertExists()
        response.complete(listOf(books))
        compose.waitForIdle()
        compose.onNodeWithText(tales.name).assertExists().assert(hasNoClickAction())
        compose.onNodeWithText(books.name).assertIsOn()
        compose.onNodeWithText(label(R.string.extsync_no)).performClick()
        compose.runOnIdle { assertEquals(setOf(repo.id), fake.state.value.choices.dismissed) }
    }

    @Test fun restoredSelectionDoesNotReinstall() {
        val selected = mutableListOf<List<String>>()
        fake.onInstall = { _, packages -> selected.add(packages) }
        val restoration = StateRestorationTester(compose)
        restoration.setContent { ExtensionCatalog(fake, accountAccess) {} }
        compose.onNodeWithText(repo.name).performClick()
        compose.onNodeWithText(tales.name).performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(tales.name).assertIsOff()
        compose.runOnIdle { assertEquals(1, fake.reviews) }
        compose.onNodeWithText(label(R.string.extsync_add_install, 1)).performClick()
        compose.runOnIdle { assertEquals(listOf(listOf(books.pkg)), selected) }
    }

    @Test fun changedKeyOnRestorationRequiresAnotherReviewTap() {
        var key = OfferKey.fromBytes(ByteArray(32) { 1 })
        fake.reviewResult = { listOf(books.copy(signerSha256 = key)) }
        val restoration = StateRestorationTester(compose)
        val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        restoration.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                ExtensionCatalog(fake, accountAccess) {}
            }
        }
        compose.onNodeWithText(repo.name).performClick()
        compose.onNodeWithText(books.name).assertIsOn()
        compose.runOnIdle {
            key = OfferKey.fromBytes(ByteArray(32) { 2 })
            owner.viewModelStore.clear() // A process restart, unlike a rotation, loses the retained listing.
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(books.name).assertDoesNotExist()
        compose.onNodeWithText(repo.name).performClick()
        compose.onNodeWithText(books.name).assertIsOn()
    }

    @Test fun oneOfficialExtensionInstallsDirectly() {
        val one = official.copy(extensions = listOf(books))
        var installed = emptyList<String>()
        fake.onInstall = { _, packages -> installed = packages }
        fake.state.value = fake.state.value.copy(offers = listOf(one))
        compose.setContent { ExtensionCatalog(fake, accountAccess) {} }
        compose.onNodeWithText(label(R.string.action_install)).performClick()
        compose.runOnIdle {
            assertEquals(listOf(books.pkg), installed)
            assertEquals(0, fake.reviews)
        }
    }

    @Test fun signingOutDisablesTheButtonUntilSuccessOrRetry() {
        val signedIn = AccountSyncState(AccountState.SignedIn(AccountInfo("a", null, null)))
        val state = mutableStateOf(signedIn)
        var attempts = 0
        compose.setContent {
            AccountSettingsContent(
                state.value, null, {}, {}, { attempts++ }, {}, {}, {}, {}, {},
            )
        }
        for (choice in listOf(false, true)) {
            compose.runOnIdle { state.value = signedIn.copy(libraryChoice = choice, signingOut = true, signOutPending = true) }
            compose.onNodeWithText(label(R.string.account_signing_out)).performScrollTo().assertIsNotEnabled()
            compose.onNodeWithText(label(R.string.account_sign_out)).assertDoesNotExist()
            compose.runOnIdle { state.value = signedIn.copy(libraryChoice = choice, problem = AccountProblem.CLEAR_FAILED) }
            compose.onNodeWithText(label(R.string.account_problem_clear)).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(label(R.string.action_retry)).performClick()
            compose.onNodeWithText(label(R.string.account_sign_out)).assertIsEnabled()
        }
        compose.runOnIdle { assertEquals(2, attempts) }
    }

    @Test fun accountSwitchRequiresAnAdapterAndTogglesFromTheWholeRow() {
        val provider = mutableStateOf<ExtensionSync?>(null)
        compose.setContent {
            CompositionLocalProvider(LocalExtensionSync provides provider.value) {
                AccountSettingsContent(
                    state = AccountSyncState(AccountState.SignedIn(AccountInfo("a", null, null))),
                    bookLockerUsage = null, onNavigateBack = {}, onSignIn = {}, onSignOut = {},
                    onSyncNow = {}, onTakeLibrary = {}, onRetryRestore = {}, onForgetSavedSignIn = {},
                    onDismissProblem = {},
                )
            }
        }
        val switch = compose.onNodeWithText(label(R.string.extsync_title))
        switch.assertDoesNotExist()
        val notice = compose.onNodeWithText(label(R.string.extsync_address_notice))
        notice.assertDoesNotExist()
        compose.runOnIdle { provider.value = fake }
        notice.assertIsDisplayed()
        switch.assertIsOn().performClick()
        switch.assertIsOff()
        compose.onNodeWithText(label(R.string.account_what_syncs)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.extsync_detail)).assertExists()
    }

    @Test fun officialChecklistHasNoCustomWarning() {
        val official = repo.copy(
            endpoint = OfferEndpoint.Official, localUrl = OfferEndpoint.Official.url, localEnabled = true,
        )
        fake.state.value = fake.state.value.copy(offers = listOf(official))
        compose.setContent { ExtensionCatalog(fake, accountAccess) {} }
        compose.onNodeWithText(repo.name).performClick()
        compose.onNodeWithText(endpoint.url).assertDoesNotExist()
        val resources = InstrumentationRegistry.getInstrumentation().targetContext.resources
        compose.onNodeWithText(resources.getQuantityString(R.plurals.extsync_install, 2, 2)).assertIsEnabled()
        compose.onNodeWithText(tales.name).performClick()
        compose.onNodeWithText(resources.getQuantityString(R.plurals.extsync_install, 1, 1)).assertIsEnabled()
    }

    @Test fun offersAppearAtTheTopForTheCurrentAccountAndSignOutClosesReview() {
        accountAccess.value = null
        compose.setContent {
            ExtensionCatalog(fake, accountAccess) {
                item(key = "installed") { androidx.compose.material3.Text("Installed") }
            }
        }
        compose.onNodeWithText(repo.name).assertDoesNotExist()
        compose.runOnIdle { accountAccess.value = OfferAccess("a") }
        compose.onNodeWithText(repo.name).assertIsDisplayed().performClick()
        compose.onNodeWithText(books.name).assertIsOn()
        compose.runOnIdle { accountAccess.value = OfferAccess(null, 1) }
        compose.onNodeWithText(books.name).assertDoesNotExist()
        compose.runOnIdle { accountAccess.value = OfferAccess("a", 2) }
        compose.onNodeWithText(books.name).assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, fake.reviews) }
    }

    @Test fun unusableAddressExplainsWithoutLoadingOrChangingAnything() {
        val bad = repo.copy(endpoint = endpoint.copy(usable = false))
        val before = fake.state.value.copy(offers = listOf(bad))
        fake.state.value = before
        compose.setContent { ExtensionCatalog(fake, accountAccess) {} }
        compose.onNodeWithText(repo.name).performClick()
        compose.onNodeWithText(label(R.string.extsync_bad_address)).assertExists()
        compose.onNodeWithText(label(R.string.action_close)).performClick()
        compose.runOnIdle {
            assertEquals(0, fake.reviews)
            assertEquals(before, fake.state.value)
        }
    }

    @Test fun backKeepsSyncOff() {
        compose.setContent {
            CompositionLocalProvider(LocalExtensionSync provides fake) { ExtensionQuestion(fake::answer) }
        }
        compose.onNodeWithText(label(R.string.extsync_address_notice)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.extsync_ask_yes)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.extsync_ask_no)).assertIsDisplayed()
        // The bottom sheet owns a separate window. Send Back to the focused window.
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        compose.waitUntil(5000) { !fake.state.value.choices.enabled }
        assertTrue(fake.state.value.choices.answered)
    }

    @Test fun rotatingDuringReviewSubmissionDoesNotCancelRefetchOrResubmit() = rotateDuringSubmit(false)
    @Test fun rotatingDuringDirectSubmissionDoesNotCancelOrResubmit() = rotateDuringSubmit(true)

    private fun rotateDuringSubmit(direct: Boolean) {
        val submitted = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var calls = 0
        var completed = false
        fake.onInstall = { _, _ ->
            calls++
            submitted.complete(Unit)
            finish.await()
            completed = true
        }
        if (direct) fake.state.value = fake.state.value.copy(
            offers = listOf(official.copy(extensions = listOf(books))),
        )
        val restoration = StateRestorationTester(compose)
        restoration.setContent { ExtensionCatalog(fake, accountAccess) {} }
        if (!direct) compose.onNodeWithText(repo.name).performClick()
        val action = if (direct) label(R.string.action_install) else label(R.string.extsync_add_install, 2)
        compose.onNodeWithText(action).performClick()
        compose.waitUntil(5000) { submitted.isCompleted }
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(action).assertIsNotEnabled()
        finish.complete(Unit)
        compose.waitForIdle()
        compose.runOnIdle {
            assertTrue(completed)
            assertEquals(1, calls)
            assertEquals(if (direct) 0 else 1, fake.reviews)
        }
    }

    @Test fun pendingLibraryChoiceDisclosesSyncButDoesNotOfferTheSwitch() {
        compose.setContent {
            CompositionLocalProvider(LocalExtensionSync provides fake) {
                AccountSettingsContent(
                    state = AccountSyncState(AccountState.SignedIn(AccountInfo("a", null, null)), libraryChoice = true),
                    bookLockerUsage = null, onNavigateBack = {}, onSignIn = {}, onSignOut = {},
                    onSyncNow = {}, onTakeLibrary = {}, onRetryRestore = {}, onForgetSavedSignIn = {},
                    onDismissProblem = {},
                )
            }
        }
        compose.onNodeWithText(label(R.string.extsync_title)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.account_what_syncs)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.extsync_detail)).assertExists()
    }

    @Test fun enrolledCustomRepositoryDoesNotAskToAddOrDisplayInstallZero() {
        fake.state.value = fake.state.value.copy(offers = listOf(repo.copy(localUrl = endpoint.url, localEnabled = true)))
        compose.setContent { ExtensionCatalog(fake, accountAccess) {} }
        compose.onNodeWithText(repo.name).performClick()
        compose.onNodeWithText(label(R.string.extsync_warning, endpoint.host)).assertDoesNotExist()
        compose.onNodeWithText(books.name).performClick()
        compose.onNodeWithText(tales.name).performClick()
        compose.onNodeWithText(label(R.string.action_install)).assertIsNotEnabled()
    }

    @Test fun rejectedDuplicateLeavesFormOpenWithErrorAndTrimsBeforeValidation() {
        var writes = 0
        compose.setContent {
            RepoForm(
                repos = emptyList(), title = "Edit", confirmLabel = "Save", initialName = "Books",
                initialUrl = "  https://example.org/index.json  ", onBack = { error("unexpected close") },
                onConfirm = { _, _ -> writes++; false },
            )
        }
        compose.onNodeWithText("Save").assertIsEnabled().performClick()
        compose.onNodeWithText(label(R.string.repository_exists)).assertExists()
        compose.onNodeWithText("Save").assertIsNotEnabled()
        assertEquals(1, writes)
    }

    @Test fun oneAndSeveralExtensionsAlwaysNameTheHostAndShowTheFullUrlInDetails() {
        val entry = RemoteExtension("Book", "com.example.book", "en", "", 1, "1", "book.apk", "")
        val source = RepoEntity(1, "Grimoire Extensions", endpoint.url)
        val prompt = mutableStateOf(TofuConfirmationRequest(listOf(entry), source, "AA"))
        compose.setContent { TofuTrustDialog(prompt.value, {}, {}) }
        for (batch in listOf(false, true)) {
            if (batch) compose.runOnIdle {
                prompt.value = TofuConfirmationRequest(listOf(entry, entry.copy(pkg = "com.example.tales")), source, "BB")
            }
            compose.onNodeWithText(label(R.string.extension_trust_host, endpoint.host)).assertExists()
            compose.onNodeWithText(label(R.string.extensions_tofu_details)).performClick()
            compose.onNodeWithText(endpoint.url).assertExists()
        }
    }

    @androidx.compose.runtime.Composable
    private fun AccountPage() {
        CompositionLocalProvider(LocalExtensionSync provides fake) {
            AccountSettingsContent(
                state = AccountSyncState(AccountState.SignedIn(AccountInfo("a", null, null))),
                bookLockerUsage = null, onNavigateBack = {}, onSignIn = {}, onSignOut = {},
                onSyncNow = {}, onTakeLibrary = {}, onRetryRestore = {}, onForgetSavedSignIn = {},
                onDismissProblem = {}, offerAccess = accountAccess.collectAsState().value,
            )
        }
    }

    @Test fun dismissedOffersCanBeBroughtBackOneByOneAndTheRowGoesWithTheLast() {
        val row = label(R.string.extsync_dismissed)
        compose.setContent { AccountPage() }
        compose.onNodeWithText(row).assertDoesNotExist()
        val tales = DismissedOffer("two", "Tales", "example.org", "en")
        compose.runOnIdle {
            fake.dismiss(repo)
            fake.state.value = fake.state.value.copy(dismissed = fake.state.value.dismissed + tales)
        }
        compose.onNodeWithText(row).performScrollTo().performClick()
        val again = label(R.string.extsync_show_again)
        val extension = "${label(R.string.extsync_extension)}, Tales, example.org, ${io.grimoire.app.util.languageLabel("en")}"
        val repository = "${label(R.string.extsync_repository)}, ${repo.name}"
        for (spoken in listOf(extension, repository)) {
            val node = compose.onNodeWithContentDescription(spoken).assertHasClickAction()
            assertEquals(again, node.fetchSemanticsNode().config[SemanticsActions.OnClick].label)
        }
        compose.onNodeWithText(tales.name).assertDoesNotExist()
        compose.onNodeWithText(again).assertDoesNotExist()
        compose.onNodeWithContentDescription(extension).performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.onNodeWithContentDescription(extension).assertDoesNotExist()
        compose.onNodeWithContentDescription(repository).performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.onNodeWithText(row).assertDoesNotExist()
        compose.runOnIdle { assertTrue(fake.state.value.choices.dismissed.isEmpty()) }
    }

    @Test fun leavingTheAccountClosesDismissedOffersAndReturningDoesNotReopenThem() {
        val repository = "${label(R.string.extsync_repository)}, ${repo.name}"
        fake.dismiss(repo)
        val row = label(R.string.extsync_dismissed)
        compose.setContent { AccountPage() }
        compose.onNodeWithText(row).performScrollTo().performClick()
        compose.onNodeWithContentDescription(repository).assertExists()
        compose.runOnIdle { accountAccess.value = OfferAccess(null, 1) }
        compose.onNodeWithText(row).assertDoesNotExist()
        compose.onNodeWithContentDescription(repository).assertDoesNotExist()
        compose.runOnIdle { accountAccess.value = OfferAccess("a", 2) }
        compose.onNodeWithText(row).assertExists()
        compose.onNodeWithContentDescription(repository).assertDoesNotExist()
    }

    private val iconUrl = "https://example.org/books.png"
    private val withIcon = books.copy(remote = RemoteExtension(
        books.name, books.pkg, "en", "", 1, "1", "books.apk", "https://example.org/books.apk", iconUrl = iconUrl,
    ))
    private val official = repo.copy(
        endpoint = OfferEndpoint.Official, localUrl = OfferEndpoint.Official.url, localEnabled = true, extensions = listOf(withIcon),
    )

    /** Every picture asked for while [check] runs, answered by [answer]. No network. */
    private fun withPictures(answer: suspend () -> coil.request.ImageResult?, check: (List<Any>) -> Unit) {
        val asked = java.util.concurrent.CopyOnWriteArrayList<Any>()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val loader = coil.ImageLoader.Builder(context).components {
            add(coil.intercept.Interceptor { chain ->
                asked += chain.request.data
                answer() ?: coil.request.ErrorResult(null, chain.request, IllegalStateException("offline"))
            })
        }.build()
        val before = coil.Coil.imageLoader(context)
        coil.Coil.setImageLoader(loader)
        try { check(asked) } finally { coil.Coil.setImageLoader(before) }
    }

    @Test fun anOfficialOfferKeepsItsPlaceholderAndHeightUntilThePictureIsThere() {
        val answer = CompletableDeferred<coil.request.ImageResult?>()
        fake.state.value = fake.state.value.copy(offers = listOf(official))
        withPictures({ answer.await() }) { asked ->
            compose.setContent { ExtensionCatalog(fake, accountAccess) {} }
            compose.waitUntil(5000) { asked.isNotEmpty() }
            compose.onNodeWithText("EN", useUnmergedTree = true).assertIsDisplayed()
            val button = compose.onNodeWithText(label(R.string.action_install)).getUnclippedBoundsInRoot()
            answer.complete(null) // It fails.
            compose.waitForIdle()
            compose.onNodeWithText("EN", useUnmergedTree = true).assertIsDisplayed()
            assertEquals(button, compose.onNodeWithText(label(R.string.action_install)).getUnclippedBoundsInRoot())
            assertEquals(listOf<Any>(iconUrl), asked)
        }
    }

    @Test fun anotherAccountsOfferOrACustomRepositoryLoadsNoPicture() {
        accountAccess.value = OfferAccess(null)
        fake.state.value = fake.state.value.copy(offers = listOf(official))
        withPictures({ null }) { asked ->
            compose.setContent { ExtensionCatalog(fake, accountAccess) {} }
            compose.waitForIdle()
            assertTrue(asked.isEmpty())
            compose.runOnIdle {
                accountAccess.value = OfferAccess("a", 1)
                fake.state.value = fake.state.value.copy(
                    offers = listOf(official.copy(endpoint = endpoint, localUrl = endpoint.url)),
                )
            }
            compose.onNodeWithText(repo.name).performClick()
            compose.onNodeWithText(books.name).assertIsOn()
            assertTrue(asked.isEmpty())
        }
    }
}
