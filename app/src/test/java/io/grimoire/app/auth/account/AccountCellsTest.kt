package io.grimoire.app.auth.account

import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.sync.BookLockerSync
import io.grimoire.app.data.sync.LibraryInstall
import io.grimoire.app.data.sync.StandInRemote
import io.grimoire.app.data.sync.SyncRunner
import io.grimoire.app.data.sync.SyncStatus
import io.grimoire.reading.sync.HttpSyncRemote
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncBootstrap
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncHttpRequest
import io.grimoire.reading.sync.SyncHttpResponse
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.SyncTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.Random

/** `GET /v1/bootstrap`: the cell is asked for, kept with the session, and every request goes to it. */
@OptIn(ExperimentalCoroutinesApi::class)
class AccountCellsTest {
    @get:Rule val directory = TemporaryFolder()
    private val marker get() = directory.root.resolve("account-sign-out")

    private val reader = AccountInfo("sub-a", "a@example.com", "A")
    private val remote = StandInRemote()
    private val install = LibraryInstall(remote, Random(1), Random(2))
    private val cell = SyncBootstrap("eu-central-1", "https://eu.api.example", "wss://eu.ws.example")
    private val store = CellStore.Memory()

    /** The session each bootstrap was asked with, in order. */
    private val asked = ArrayList<SyncSession>()

    /** Each bootstrap fails with the next of these, or answers [cell] when it is null. */
    private val failures = ArrayDeque<Exception?>()

    /** The session of each remote the runner made, in order. */
    private val remotes = ArrayList<SyncSession>()

    private val cells = AccountCells(store, DEFAULT) { session ->
        asked += session
        failures.removeFirstOrNull()?.let { throw it }
        cell
    }

    private fun TestScope.accountSync(
        identity: FakeIdentity,
        cells: AccountCells = this@AccountCellsTest.cells,
        scope: CoroutineScope = backgroundScope,
        logoutMarker: java.io.File = marker,
    ): Pair<AccountSync, SyncRunner> {
        val runner = SyncRunner(
            install.database, scope, SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
            remoteFor = { session -> remotes += session; remote },
            changes = emptyFlow(),
            clock = SyncClock.wallOnly { testScheduler.currentTime },
            random = Random(3),
        )
        return AccountSync(identity, runner, DEFAULT, scope, logoutMarker, 600_000L, cells = cells) to runner
    }

    @Test fun anUpgradedSessionAsksForItsCellOnceAndSyncsThere() = runTest {
        install.save(NovelEntity(sourceId = 17, url = "/n/1", title = "Novel 1", favorite = true))
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        // Asked at the default API, before the first sync.
        assertEquals(listOf(DEFAULT), asked.map { it.endpoint })
        assertEquals(StoredCell("sub-a", cell), store.stored)
        assertEquals("https://eu.api.example", runner.connection?.endpoint)
        assertEquals("wss://eu.ws.example", runner.connection?.session?.wsUrl)
        assertEquals(listOf("https://eu.api.example"), remotes.map { it.endpoint })
        assertTrue(runner.status.value is SyncStatus.Synced)
        assertEquals("https://eu.api.example", runner.live.value?.session?.endpoint)

        // Coming back, or another sync, asks no more.
        sync.onForeground()
        runner.syncNow()
        runCurrent()
        assertEquals(1, asked.size)
    }

    @Test fun anUpgradedSessionOfflineSyncsAtTheDefaultAndMovesOnTheNextCycleOnline() = runTest {
        failures += IOException("offline")
        failures += IOException("still offline")
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        // The sync went through at the default API: the cell is asked for again then, and is still out of reach.
        assertEquals(2, asked.size)
        assertNull(store.stored)
        assertEquals(DEFAULT, runner.connection?.endpoint)
        assertNull(runner.connection?.session?.wsUrl)
        assertTrue(runner.status.value is SyncStatus.Synced)

        // Back in the app, online: the cell is kept, and sync moves to it.
        sync.onForeground()
        runCurrent()
        assertEquals(3, asked.size)
        assertEquals(StoredCell("sub-a", cell), store.stored)
        assertEquals("https://eu.api.example", runner.connection?.endpoint)
        assertEquals("wss://eu.ws.example", runner.connection?.session?.wsUrl)
        assertEquals("https://eu.api.example", remotes.last().endpoint)
        assertTrue(runner.status.value is SyncStatus.Synced)
        sync.onForeground()
        runCurrent()
        assertEquals(3, asked.size)
    }

    @Test fun eachSyncThatGoesThroughAsksAgainForAMissingCell() = runTest {
        repeat(3) { failures += IOException("offline") }
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        // At start, then after the first sync.
        assertEquals(2, asked.size)
        // The same session syncs again: another try, still offline.
        runner.syncNow()
        runCurrent()
        assertEquals(3, asked.size)
        assertEquals(DEFAULT, runner.connection?.endpoint)
        // And again, online now: the cell is kept and sync moves to it.
        runner.syncNow()
        runCurrent()
        assertEquals(4, asked.size)
        assertEquals(StoredCell("sub-a", cell), store.stored)
        assertEquals("https://eu.api.example", runner.connection?.endpoint)
        assertTrue(runner.status.value is SyncStatus.Synced)
        // Once kept, a sync asks no more.
        runner.syncNow()
        runCurrent()
        assertEquals(4, asked.size)
    }

    @Test fun foregroundReturnDoesNotRestartAHaltedRunnerWithoutAStoredCell() = runTest {
        install.save(NovelEntity(sourceId = 17, url = "/n/1", title = "Novel 1", favorite = true))
        failures += IOException("offline")
        remote.failures += RemoteFailure.SIGNED_OUT
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        assertEquals(1, asked.size)
        assertNull(store.stored)
        val failed = runner.status.value as SyncStatus.Failed
        assertEquals(RemoteFailure.SIGNED_OUT, failed.failure)
        assertNull(failed.next)
        assertEquals(1L, install.long("SELECT COUNT(*) FROM sync_outbox WHERE rejection IS NULL"))

        // Returning to the foreground while halted must not re-ask bootstrap or restart sync.
        sync.onForeground()
        runCurrent()
        assertEquals(1, asked.size)
        assertEquals(1, remotes.size)
        assertEquals(RemoteFailure.SIGNED_OUT, (runner.status.value as SyncStatus.Failed).failure)
        assertEquals(1L, install.long("SELECT COUNT(*) FROM sync_outbox WHERE rejection IS NULL"))

        // An explicit Sync now reconnects and sends the queued edit.
        sync.syncNow()
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)
        assertEquals(0L, install.long("SELECT COUNT(*) FROM sync_outbox WHERE rejection IS NULL"))
    }

    @Test fun aSignInAsksForTheCellEvenWithOneKeptAndSignOutForgetsIt() = runTest {
        store.stored = StoredCell("sub-a", SyncBootstrap("us-east-1", "https://old.example", "wss://old.example"))
        val identity = FakeIdentity()
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        identity.signIn(reader)
        runCurrent()
        assertEquals(1, asked.size)
        assertEquals("https://eu.api.example", runner.connection?.endpoint)
        sync.signOut()
        runCurrent()
        assertNull(store.stored)
        assertNull(runner.connection)
    }

    @Test fun aKeptCellOfAnotherAccountIsNotUsed() = runTest {
        store.stored = StoredCell("sub-other", SyncBootstrap("us-east-1", "https://other.example", "wss://other.example"))
        failures += IOException("offline")
        failures += IOException("offline")
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        assertEquals(DEFAULT, runner.connection?.endpoint)
        assertNull(runner.connection?.session?.wsUrl)
    }

    @Test fun requestsGoToTheCellsApi() = runBlocking {
        store.stored = StoredCell("sub-a", cell)
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        identity.restore()
        val session = AccountSessions(identity, cells).current()!!
        assertEquals("https://eu.api.example", session.endpoint)
        assertEquals("wss://eu.ws.example", session.wsUrl)
        val urls = ArrayList<String>()
        val transport = SyncTransport { request: SyncHttpRequest ->
            urls += request.url
            SyncHttpResponse(200, "{}")
        }
        HttpSyncRemote(session, transport).register("dev_1", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"))
        assertEquals(listOf("https://eu.api.example/v1/devices/dev_1"), urls)
    }

    @Test fun theFileKeepsACellAndForgetsOneThatDoesNotRead() {
        val file = directory.root.resolve("account-cell.json")
        val files = FileCellStore(file)
        assertNull(files.load())
        files.save(StoredCell("sub-a", cell))
        assertEquals(StoredCell("sub-a", cell), FileCellStore(file).load())
        file.writeText("""{"subject":"sub-a","homeRegion":"x","apiUrl":"http://api.example","wsUrl":"wss://ws.example"}""")
        assertNull(files.load())
        file.writeText("{")
        assertNull(files.load())
        files.save(StoredCell("sub-a", cell))
        files.clear()
        assertNull(files.load())
    }

    private companion object {
        const val DEFAULT = "https://api.grimoireapp.org"
    }

    @Test fun restoringASignedInReaderWithSlowCellDiscoveryKeepsTheAutomaticChoice() = runTest {
        val discovery = CompletableDeferred<SyncBootstrap>()
        val readerCells = AccountCells(store, DEFAULT) { discovery.await() }
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (account, runner) = accountSync(identity, readerCells)
        val locker = BookLockerSync(
            install.database, { error("no network before discovery") }, { null }, { null },
            { _, _ -> error("no import") }, { runner.connection?.session },
            signedInAccount = account::downloadAccount,
        )
        account.start()
        runCurrent()
        assertEquals(AccountState.SignedIn(reader), account.state.value.account)
        // NovelDetailViewModel samples this once, before fetching bytes from the source.
        assertNull(runner.connection)
        val downloadOwner = locker.uploadOwner()
        discovery.complete(cell)
        runCurrent()
        assertEquals(reader.subject, runner.connection?.account)
        assertEquals(reader.subject, downloadOwner)
        // The UI and connection can still name the previous account after sign-out.
        identity.lagging = true
        identity.signOut()
        assertEquals(reader.subject, runner.connection?.account)
        assertNull(locker.uploadOwner())
        identity.signIn(reader.copy(subject = "other"))
        assertEquals("other", locker.uploadOwner())
    }

    @Test fun noNewDownloadOwnerWhileASignOutIsClearingTheIdentity() = runTest {
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (account, runner) = accountSync(identity)
        account.start()
        runCurrent()
        assertEquals(reader.subject, account.downloadAccount())
        val clearing = CompletableDeferred<Unit>()
        identity.beforeSignOut = { clearing.await() }
        account.signOutAsync()
        assertNull(account.downloadAccount())
        runCurrent()
        assertNull(runner.connection)
        assertEquals(AccountState.SignedIn(reader), identity.current())
        assertNull(account.downloadAccount())
        clearing.complete(Unit)
        runCurrent()
        assertNull(account.downloadAccount())
    }

    @Test fun failedSignOutResumesTheConnectionSkippedDuringDiscovery() = runTest {
        val discovery = CompletableDeferred<SyncBootstrap>()
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val missing = directory.root.resolve("missing/marker")
        val (account, runner) = accountSync(identity, AccountCells(store, DEFAULT) { discovery.await() },
            logoutMarker = missing)
        account.start()
        runCurrent()
        // Resume discovery first. It sees the sign-out before the write fails.
        discovery.complete(cell)
        account.signOutAsync()
        assertNull(account.downloadAccount())
        runCurrent()
        assertEquals(reader.subject, runner.connection?.account)
        assertEquals(listOf("https://eu.api.example"), remotes.map { it.endpoint })
        assertEquals(AccountProblem.CLEAR_FAILED, account.state.value.problem)
        assertEquals(reader.subject, account.downloadAccount())
        assertTrue(missing.parentFile!!.mkdir())
        account.signOutAsync()
        assertNull(account.downloadAccount())
        runCurrent()
        assertEquals(AccountState.SignedOut, identity.current())
        assertNull(account.downloadAccount())
        assertNull(runner.connection)
        assertNull(account.state.value.problem)
    }

    @Test fun interruptedSignOutDuringDiscoveryIsReplayedBeforeNewDownloadsCanBeAssigned() = runTest {
        val process = Job()
        val scope = CoroutineScope(backgroundScope.coroutineContext + process)
        val discovery = CompletableDeferred<SyncBootstrap>()
        val (account, _) = accountSync(FakeIdentity(AccountState.SignedIn(reader)),
            AccountCells(store, DEFAULT) { discovery.await() }, scope)
        account.start()
        runCurrent()
        assertEquals(reader.subject, account.downloadAccount())
        val leaving = account.signOutAsync()
        assertNull(account.downloadAccount())
        runCurrent()
        assertTrue(marker.isFile)
        process.cancel()
        runCurrent()
        assertTrue(leaving.isCancelled)
        assertNull(account.downloadAccount())

        val restored = FakeIdentity(AccountState.SignedIn(reader))
        val (restart, runner) = accountSync(restored)
        restored.beforeSignOut = { assertNull(restart.downloadAccount()) }
        restart.start()
        runCurrent()
        assertEquals(AccountState.SignedOut, restored.current())
        assertNull(runner.connection)
        assertTrue(remotes.isEmpty())
    }
}
