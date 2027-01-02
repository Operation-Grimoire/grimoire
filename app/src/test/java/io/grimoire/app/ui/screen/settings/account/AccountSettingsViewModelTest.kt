package io.grimoire.app.ui.screen.settings.account

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.grimoire.app.data.preferences.DataStorePreferenceStore
import io.grimoire.app.data.preferences.LibraryPreferences
import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSync
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.auth.account.FakeIdentity
import io.grimoire.app.data.sync.BookLockerSync
import io.grimoire.app.data.sync.BookLockerUsage
import io.grimoire.app.data.sync.LibraryInstall
import io.grimoire.app.data.sync.NetworkSnapshot
import io.grimoire.app.data.sync.NetworkState
import io.grimoire.app.data.sync.StandInRemote
import io.grimoire.app.data.sync.SyncNetwork
import io.grimoire.app.data.sync.SyncRunner
import io.grimoire.app.data.sync.SyncStatus
import io.grimoire.reading.sync.BookLockerRemote
import io.grimoire.reading.sync.BookLockerStatus
import io.grimoire.reading.sync.BookUpload
import io.grimoire.reading.sync.DeletedBookFile
import io.grimoire.reading.sync.NovelFile
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncFeatures
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.SyncState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import io.grimoire.app.ui.screen.extensions.ExtensionOfferAccess
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class AccountSettingsViewModelTest {

    @get:Rule val tempDir = TemporaryFolder()

    private val mainDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun openingOfflineSkipsFetchAndReconnectingFetchesBookLockerStorageOnce() = runTest(mainDispatcher) {
        val remote = StandInRemote()
        val install = LibraryInstall(remote, Random(1), Random(2))
        val network = MutableNetwork(NetworkState.OFFLINE)
        val runner = SyncRunner(
            install.database,
            backgroundScope,
            SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
            remoteFor = { remote },
            changes = emptyFlow(),
            network = network,
            clock = SyncClock.wallOnly { testScheduler.currentTime },
            random = Random(3),
        )
        val info = AccountInfo("sub-1", "reader@example.com", "Reader")
        val identity = FakeIdentity(AccountState.SignedIn(info))
        val accountSync = AccountSync(
            identity = identity,
            runner = runner,
            endpoint = "https://api.grimoireapp.org",
            scope = backgroundScope,
            logoutMarker = tempDir.newFile("logout-${System.nanoTime()}").apply { delete() },
        )
        accountSync.start()
        runCurrent()

        val statusCalls = AtomicInteger(0)
        val bookLocker = locker(install, info.subject) { statusCalls.incrementAndGet() }

        // Instantiating AccountSettingsViewModel alone (as SettingsScreen does) fetches nothing, even online.
        network.set(NetworkState.USABLE)
        val preferences = LibraryPreferences(DataStorePreferenceStore(PreferenceDataStoreFactory.create(scope = backgroundScope) {
            File(tempDir.root, "book-settings.preferences_pb")
        }))
        val noOffers = ExtensionOfferAccess(backgroundScope, emptyFlow())
        val settingsOnlyVm = AccountSettingsViewModel(accountSync, bookLocker, network, preferences, noOffers, { error("Not asked") })
        advanceUntilIdle()
        assertEquals(0, statusCalls.get())

        // Open Account & sync while offline: must not make a guaranteed-to-fail status fetch.
        network.set(NetworkState.OFFLINE)
        val vm = AccountSettingsViewModel(accountSync, bookLocker, network, preferences, noOffers, { error("Not asked") })
        vm.onAccountScreenEntered()
        advanceUntilIdle()
        assertEquals(0, statusCalls.get())
        assertNull(vm.bookLockerUsage.value)

        // Reconnect while staying on Account & sync: fetches once and populates Book Locker storage.
        network.set(NetworkState.USABLE)
        // Wait for Dispatchers.IO refreshStatus call inside viewModelScope.
        val deadline = System.currentTimeMillis() + 3_000L
        while (vm.bookLockerUsage.value == null && System.currentTimeMillis() < deadline) {
            runCurrent()
            Thread.sleep(10)
        }
        assertEquals(1, statusCalls.get())
        assertEquals(BookLockerUsage(389_000L, 500_000_000L), vm.bookLockerUsage.value)

        // Rotation re-invoking onAccountScreenEntered() and network bumps do not trigger duplicate fetches.
        vm.onAccountScreenEntered()
        network.set(NetworkState.USABLE)
        advanceUntilIdle()
        assertEquals(1, statusCalls.get())
    }

    @Test
    fun theSourceBooksRowFollowsTheServiceAndStaysWhileItIsOn() = runTest(mainDispatcher) {
        val install = LibraryInstall(StandInRemote(), Random(1), Random(2))
        val locker = locker(install, "sub-1") {}
        val signedIn = AccountSyncState(AccountState.SignedIn(AccountInfo("sub-1", "reader@example.com", null)))
        val state = MutableStateFlow(signedIn)
        val on = MutableStateFlow(false)
        var shown: Boolean? = null
        backgroundScope.launch { showSaveSourceBooks(state, locker, on).collect { shown = it } }
        fun flag(supported: Boolean, account: String = "sub-1") {
            install.sync { saveState(SyncState(account, "device", features = SyncFeatures(sourceBookFiles = supported))) }
            locker.localChanged(1, "/book")
        }
        fun check(expected: Boolean) {
            runCurrent()
            assertEquals(expected, shown)
        }
        check(false) // Nothing synced yet.
        flag(false)
        check(false)
        on.value = true
        check(true)
        on.value = false
        check(false)
        flag(true)
        check(true)
        // Offline or paused, the last word of the service holds.
        state.value = signedIn.copy(sync = SyncStatus.Offline())
        check(true)
        flag(true, account = "sub-2")
        check(false)
        flag(true)
        state.value = AccountSyncState(AccountState.SignedOut)
        on.value = true
        check(false)
    }

    private fun TestScope.locker(install: LibraryInstall, account: String, asked: () -> Unit) = BookLockerSync(
        database = install.database,
        lockerFor = {
            object : BookLockerRemote {
                override suspend fun status(): BookLockerStatus {
                    asked()
                    return BookLockerStatus(enabled = true, bookBytes = 389_000L, bookStorageLimitBytes = 500_000_000L)
                }
                override suspend fun prepareUpload(file: NovelFile): BookUpload = error("unused")
                override suspend fun upload(file: NovelFile, open: () -> InputStream): Boolean = error("unused")
                override suspend fun prepareDownload(novelId: String) = error("unused")
                override suspend fun download(novelId: String, target: File, expected: NovelFile?): NovelFile = error("unused")
                override suspend fun deleteFile(novelId: String): DeletedBookFile = error("unused")
            }
        },
        original = { null },
        place = { null },
        imported = { _, _ -> Result.success(Unit) },
        session = { SyncSession(account, "https://api.grimoireapp.org") { "tok" } },
        downloads = backgroundScope,
    )

    private class MutableNetwork(initial: NetworkState) : SyncNetwork {
        override val snapshot = MutableStateFlow(NetworkSnapshot(initial))
        fun set(state: NetworkState) {
            snapshot.value = NetworkSnapshot(state, snapshot.value.generation + 1L)
        }
    }
}
