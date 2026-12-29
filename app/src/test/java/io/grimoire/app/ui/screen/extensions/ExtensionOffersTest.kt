package io.grimoire.app.ui.screen.extensions

import io.grimoire.app.BuildConfig
import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.data.preferences.ExtensionChoices
import io.grimoire.app.extension.repo.ExtensionRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class ExtensionOffersTest {
    private val originalKey = OfferKey.fromBytes(ByteArray(32) { 1 })
    private val changedKey = OfferKey.fromBytes(ByteArray(32) { 2 })
    private val item = OfferedExtension("one", "Book", "en")
    private val second = OfferedExtension("two", "Other", "en")
    private val endpoint = OfferEndpoint.Custom("https://example.org/index.json", "example.org", originalKey)
    private val custom = RepoOffer("repo", "Library", listOf(item, second), endpoint)
    private val state = ExtensionSyncState("a", ExtensionChoices(true, true), listOf(custom))
    private val open = OfferPrivacy("a", false)
    private val privacy = MutableStateFlow<OfferPrivacy?>(open)
    private var listed = listOf(item, item.copy(pkg = "unrequested"))
    private var requests = 0
    private var installs = 0
    private var duringInstall: suspend () -> Unit = {}
    private var duringReview: () -> Unit = {}
    private val sync = object : ExtensionSync {
        override fun restore(offer: DismissedOffer) = Unit
        override val state = MutableStateFlow<ExtensionSyncState?>(this@ExtensionOffersTest.state)
        override suspend fun review(request: OfferRequest): List<OfferedExtension> {
            requests++
            duringReview()
            return listed
        }
        override fun answer(enabled: Boolean) = error("unexpected")
        override fun dismiss(offer: RepoOffer) = error("unexpected")
        override suspend fun install(request: OfferRequest, selection: List<OfferedExtension>, review: ReviewedOffer?) {
            installs++
            duringInstall()
        }
    }
    private fun request(repo: RepoOffer = custom) = OfferRequest(sync, privacy, open, state.account, repo)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun closingASubmittingReviewCancelsAndForgetsOnlyThatSubmission() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            val actions = OfferActions()
            val request = request()
            val review = actions.load(request)
            duringInstall = { awaitCancellation() }
            actions.submit(request, review.available, review)
            val first = requireNotNull(actions.pending(request.token))
            actions.forget("different")
            assertTrue(first.isActive)
            actions.forget(request.token)
            assertTrue(first.isCancelled)
            assertNull(actions.pending(request.token))
            duringInstall = {}
            val reopened = actions.load(request)
            actions.submit(request, reopened.available, reopened)
            val second = requireNotNull(actions.pending(request.token))
            actions.consumed(request.token, first)
            assertSame(second, actions.pending(request.token))
            second.await()
            actions.forget(request.token)
            assertNull(actions.pending(request.token))
            assertEquals(2, installs)
            assertEquals(2, requests)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun offersRequireKnownPrivacyAndUnlockWhenHiddenCategoriesOrPinExist() {
        assertTrue(state.visibleOffers(null).isEmpty())
        assertTrue(state.copy(choices = ExtensionChoices()).visibleOffers(open).isEmpty())
        for (hidden in listOf(false, true)) {
            for (pin in listOf(false, true)) {
                assertEquals(hidden || pin, state.visibleOffers(OfferPrivacy("a", offersLocked(false, pin, hidden))).isEmpty())
                assertEquals(listOf(custom), state.visibleOffers(OfferPrivacy("a", offersLocked(true, pin, hidden))))
            }
        }
    }

    @Test fun accountChoiceBlocksTheAdapterEvenWithNoLibrary() {
        val signedIn = AccountSyncState(AccountState.SignedIn(AccountInfo("a", null, null)))
        assertEquals("a", signedIn.extensionSubject())
        for (blocked in listOf(
            AccountSyncState(), signedIn.copy(libraryChoice = true), signedIn.copy(restoreFailed = true),
            signedIn.copy(signOutPending = true), signedIn.copy(account = AccountState.SignedOut),
        )) {
            assertNull(blocked.extensionSubject())
            assertTrue(state.visibleOffers(OfferPrivacy(blocked.extensionSubject(), false)).isEmpty())
        }
        assertTrue(state.visibleOffers(OfferPrivacy("other", false)).isEmpty())
    }

    @Test fun keysAreFrozenFromExactly32Bytes() {
        val bytes = ByteArray(32) { 1 }
        val key = OfferKey.fromBytes(bytes)
        bytes.fill(2)
        assertEquals(originalKey, key)
        assertNotEquals(changedKey, key)
        assertTrue(runCatching { OfferKey.fromBytes(ByteArray(31)) }.isFailure)
        assertTrue(runCatching { OfferKey.fromBytes(ByteArray(33)) }.isFailure)
    }

    @Test fun shortcutRequiresOnePackageAndTheExactEnabledAddress() {
        val one = custom.copy(extensions = listOf(item))
        val local = one.copy(localUrl = endpoint.url)
        assertFalse(one.direct)
        assertFalse(local.direct)
        assertFalse(local.copy(localEnabled = true, localUrl = endpoint.url.uppercase()).direct)
        assertTrue(local.copy(localEnabled = true).direct)
        assertFalse(custom.copy(localUrl = endpoint.url, localEnabled = true).direct)
        val official = one.copy(endpoint = OfferEndpoint.Official)
        assertFalse(official.direct)
        assertFalse(official.newRepo)
        assertEquals(ExtensionRepository.DEFAULT_REPO_INDEX_URL, official.endpoint.url)
        assertEquals(BuildConfig.OFFICIAL_EXTENSION_SIGNER_SHA256, official.endpoint.key?.hex)
        assertTrue(official.copy(localUrl = official.endpoint.url, localEnabled = true).direct)
    }

    @Test fun observationNeverFetchesAndReviewOnlyIncludesRequestedPackages() = runBlocking {
        val offer = state.visibleOffers(open).single()
        assertEquals(0, requests)
        assertEquals(ReviewedOffer(request().token, listOf(item), listOf(second), listed), reviewSelection(request(offer)))
        assertEquals(1, requests)
    }

    @Test fun onlyTheReviewedPackageAndKeyCanBeSentToTheInstaller() = runBlocking {
        val req = request()
        val review = reviewSelection(req)
        assertTrue(runCatching { req.install(listOf(second), review) }.isFailure)
        assertTrue(runCatching { req.install(listOf(item.copy(signerSha256 = changedKey)), review) }.isFailure)
        assertEquals(0, installs)
        req.install(listOf(item), review)
        assertEquals(1, installs)
        val guard = req.installGuard { true }
        assertTrue(guard())
        assertFalse(req.installGuard { false }())
        privacy.value = OfferPrivacy("a", true)
        assertFalse(guard())
    }

    @Test fun changedInputsBlockEvenTheFirstRequestAndInstall() = runBlocking {
        val original = request()
        val reviewed = reviewSelection(original)
        requests = 0
        for (changed in listOf(
            state.copy(account = "other"),
            state.copy(offers = emptyList()),
            state.copy(choices = ExtensionChoices()),
            state.copy(offers = listOf(custom.copy(endpoint = endpoint.copy(url = endpoint.url.uppercase())))),
            state.copy(offers = listOf(custom.copy(endpoint = endpoint.copy(key = changedKey)))),
            state.copy(offers = listOf(custom.copy(extensions = listOf(item.copy(pkg = "changed"), second)))),
            state.copy(offers = listOf(custom.copy(extensions = listOf(item.copy(signerSha256 = changedKey), second)))),
        )) {
            sync.state.value = changed
            assertTrue(runCatching { original.review() }.isFailure)
            assertTrue(runCatching { original.install(listOf(item), reviewed) }.isFailure)
        }
        sync.state.value = state
        for (access in listOf(null, OfferPrivacy("a", true), OfferPrivacy("a", false, 2))) {
            privacy.value = access
            assertTrue(runCatching { original.review() }.isFailure)
            assertTrue(runCatching { original.install(listOf(item), reviewed) }.isFailure)
        }
        assertEquals(0, requests)
        assertEquals(0, installs)
    }

    @Test fun lockDuringReviewDiscardsResponseAndChangedSelectionCannotInstall() = runBlocking {
        duringReview = { privacy.value = OfferPrivacy("a", true) }
        assertTrue(runCatching { request().review() }.isFailure)
        privacy.value = open
        assertTrue(runCatching { request().install(listOf(item.copy(pkg = "other"))) }.isFailure)
        val pinned = custom.copy(extensions = listOf(item.copy(signerSha256 = originalKey)))
        sync.state.value = state.copy(offers = listOf(pinned))
        assertTrue(runCatching { request(pinned).install(listOf(item.copy(signerSha256 = changedKey))) }.isFailure)
        assertEquals(0, installs)
    }

    @Test fun unrepresentableAddressCannotFetchOrInstall() = runBlocking {
        val bad = custom.copy(endpoint = endpoint.copy(usable = false))
        sync.state.value = state.copy(offers = listOf(bad))
        assertTrue(runCatching { request(bad).review() }.isFailure)
        assertTrue(runCatching { request(bad).install(emptyList()) }.isFailure)
        assertEquals(0, requests)
        assertEquals(0, installs)
    }

    @Test fun repeatedPackageStopsReviewBeforeNetwork() = runBlocking {
        val repeated = custom.copy(extensions = listOf(item, item))
        sync.state.value = state.copy(offers = listOf(repeated))
        assertTrue(runCatching { request(repeated).review() }.isFailure)
        assertEquals(0, requests)
    }

    @Test fun obsoleteOfferCannotBeDismissed() {
        val req = request()
        sync.state.value = state.copy(account = "another")
        req.dismiss() // The fake throws on any dismissal.
    }

    @Test fun alreadyAddedDoesNotAllowEmptySelection() = runBlocking {
        val enrolled = custom.copy(localUrl = endpoint.url, localEnabled = true)
        sync.state.value = state.copy(offers = listOf(enrolled))
        val req = request(enrolled)
        val reviewed = reviewSelection(req)
        assertTrue(runCatching { req.install(emptyList(), reviewed) }.isFailure)
        assertEquals(0, installs)
    }

    @Test fun cannotSubmitTheSameReviewedPackageTwice() = runBlocking {
        val req = request()
        val reviewed = reviewSelection(req)
        assertTrue(runCatching { req.install(listOf(item, item), reviewed) }.isFailure)
        assertEquals(0, installs)
    }

    private fun pinnedRequest(official: Boolean): OfferRequest {
        val offer = if (official) {
            custom.copy(endpoint = OfferEndpoint.Official, localUrl = OfferEndpoint.Official.url, localEnabled = true)
        } else {
            custom.copy(extensions = listOf(item.copy(signerSha256 = originalKey)))
        }
        sync.state.value = state.copy(offers = listOf(offer))
        return request(offer)
    }

    @Test fun reviewedCustomPinMustStillMatchAtSubmission() = runBlocking {
        val req = pinnedRequest(false)
        val selected = listOf(item.copy(signerSha256 = changedKey))
        assertTrue(runCatching { req.install(selected, ReviewedOffer(req.token, selected, emptyList())) }.isFailure)
        assertEquals(0, installs)
    }

    @Test fun reviewedOfficialPinMustStillMatchAtSubmission() = runBlocking {
        val req = pinnedRequest(true)
        val selected = listOf(item.copy(signerSha256 = changedKey))
        assertTrue(runCatching { req.install(selected, ReviewedOffer(req.token, selected, emptyList())) }.isFailure)
        assertEquals(0, installs)
    }

    @Test fun missingPinClosesReview() = runBlocking {
        assertTrue(runCatching { reviewSelection(pinnedRequest(false)) }.exceptionOrNull() is ChangedOffer)
    }

    @Test fun foreignPinOnOfficialListingClosesReview() = runBlocking {
        listed = listOf(item.copy(signerSha256 = changedKey))
        assertTrue(runCatching { reviewSelection(pinnedRequest(true)) }.exceptionOrNull() is ChangedOffer)
    }

    @Test fun privacyKeepsWatchingAfterTheScreenCollectorIsGone() = runBlocking {
        val source = MutableStateFlow(open)
        val service = ExtensionOfferPrivacy(this, source)
        try {
            val screen = launch { service.state.collect() }
            val access = withTimeout(2000) { service.state.first { it != null }!! }
            val req = OfferRequest(sync, service.state, access, "a", custom)
            val guard = req.installGuard { true }
            screen.cancelAndJoin()
            assertTrue(guard())
            source.value = open.copy(locked = true)
            withTimeout(2000) { service.state.first { it?.locked == true } }
            assertFalse(guard())
        } finally {
            coroutineContext[kotlinx.coroutines.Job]!!.children.forEach { it.cancel() }
        }
    }

    @Test fun theLockIsNamedOnlyWhenThereIsSomethingToUnlockAndNeverDependsOnAnOffer() {
        for (offers in listOf(emptyList(), listOf(custom))) for (hidden in listOf(false, true)) for (pin in listOf(false, true)) {
            val page = state.copy(offers = offers)
            assertEquals(hidden || pin, page.offersLocked(OfferPrivacy("a", offersLocked(false, pin, hidden))))
            assertFalse(page.offersLocked(OfferPrivacy("a", offersLocked(true, pin, hidden))))
        }
        assertFalse(state.offersLocked(null))
        assertFalse(state.offersLocked(OfferPrivacy(null, true)))
        assertFalse(state.copy(choices = ExtensionChoices(false, true)).offersLocked(OfferPrivacy("a", true)))
    }

    @Test fun onlyAnOfferOfTheEnabledOfficialRepositoryHasAPicture() {
        val listed = item.copy(remote = io.grimoire.app.extension.repo.RemoteExtension(
            "Book", "one", "en", "", 1, "1", "one.apk", "https://example.org/one.apk", iconUrl = "https://example.org/one.png",
        ))
        val official = RepoOffer("official", "Library", listOf(listed), OfferEndpoint.Official,
            localUrl = OfferEndpoint.Official.url, localEnabled = true)
        assertEquals("https://example.org/one.png", official.iconUrl(listed))
        assertNull(official.iconUrl(item))
        assertNull(official.copy(localEnabled = false).iconUrl(listed))
        assertNull(official.copy(localUrl = null).iconUrl(listed))
        assertNull(custom.copy(extensions = listOf(listed)).iconUrl(listed))
        assertNull(custom.copy(extensions = listOf(listed), localUrl = endpoint.url, localEnabled = true).iconUrl(listed))
    }
}
