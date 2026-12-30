package io.grimoire.app.auth.account

import com.operationleyline.cardea.android.BrowserResult
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.sync.LibraryInstall
import io.grimoire.app.data.sync.StandInRemote
import io.grimoire.app.data.sync.SyncConnection
import io.grimoire.app.data.sync.SyncRunner
import io.grimoire.app.data.sync.SyncStatus
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** How the account's sign-in, sign-out and expiry turn the app's sync runner on and off. */
@OptIn(ExperimentalCoroutinesApi::class)
class AccountSyncTest {
    @get:org.junit.Rule val directory = org.junit.rules.TemporaryFolder()
    private val marker get() = directory.root.resolve("account-sign-out")

    private val reader = AccountInfo("sub-a", "a@example.com", "A")
    private val other = AccountInfo("sub-b", "b@example.com", null)
    private val remote = StandInRemote()
    private val install = LibraryInstall(remote, Random(1), Random(2))

    /** The account of each remote the runner made, in order. */
    private val remotesFor = ArrayList<String>()

    private fun count(table: String): Long = install.long("SELECT COUNT(*) FROM $table")!!
    private fun triggers(): Long = count("sqlite_master WHERE type = 'trigger' AND name LIKE 'sync_capture_%'")
    private fun addNovel(n: Int) = install.save(NovelEntity(sourceId = 17, url = "/n/$n", title = "Novel $n", favorite = true))

    /** Countdown to a simulated disk failure, or zero for normal operation. */
    private var failTransaction = 0

    private val database = object : SyncSqlDatabase {
        override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T {
            if (failTransaction > 0 && --failTransaction == 0) {
                throw IllegalStateException("disk I/O error")
            }
            return install.database.transaction(block)
        }
    }

    /** When set, making the remote fails with it once. */
    private var remoteFailure: Exception? = null

    private fun TestScope.accountSync(
        identity: FakeIdentity,
        held: () -> Boolean = { false },
    ): Pair<AccountSync, SyncRunner> {
        val runner = SyncRunner(
            database, backgroundScope, SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
            remoteFor = { session ->
                remoteFailure?.let { remoteFailure = null; throw it }
                remotesFor += session.accountId
                remote
            },
            changes = emptyFlow(),
            clock = SyncClock.wallOnly { testScheduler.currentTime },
            random = Random(3),
        )
        return AccountSync(identity, runner, ENDPOINT, backgroundScope, marker, INTERVAL, held) to runner
    }

    @Test fun theSavedAccountSyncsWhenTheAppStarts() = runTest {
        addNovel(1)
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        sync.start()
        sync.start()
        runCurrent()
        assertEquals(1, identity.calls.count { it == "restore" })
        assertEquals("sub-a", runner.connection?.account)
        assertEquals(ENDPOINT, runner.connection?.endpoint)
        assertTrue(runner.status.value is SyncStatus.Synced)
        assertEquals(listOf("sub-a"), remotesFor)
        assertEquals(AccountState.SignedIn(reader), sync.state.value.account)
    }

    @Test fun nobodySignedInSyncsNothing() = runTest {
        addNovel(1)
        val (sync, runner) = accountSync(FakeIdentity(AccountState.SignedOut))
        sync.start()
        runCurrent()
        assertNull(runner.connection)
        assertEquals(SyncStatus.Off, runner.status.value)
        assertEquals(0L, triggers())
        assertEquals(emptyList<String>(), remote.calls)
        assertEquals(AccountState.SignedOut, sync.state.value.account)
    }

    @Test fun anUnclaimedBrowserLaunchExpiresAndAllowsAnotherAttempt() = runTest {
        val (sync, _) = accountSync(FakeIdentity())
        sync.start()
        sync.signInAsync()
        runCurrent()
        assertTrue(sync.hostedSignIn.value != null)
        kotlinx.coroutines.delay(SIGN_IN_TIMEOUT_MS + 1)
        assertNull(sync.hostedSignIn.value)
        assertFalse(sync.state.value.signingIn)
        assertEquals(AccountProblem.INVALID_GRANT, sync.state.value.problem)
        assertTrue(sync.beginSignIn() != null)
    }

    @Test fun aSignInTurnsSyncOn() = runTest {
        addNovel(1)
        val identity = FakeIdentity()
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        assertEquals("https://cloud.grimoireapp.org/connect", sync.beginSignIn())
        runCurrent()
        assertTrue(sync.state.value.signingIn)
        identity.next = reader
        sync.finishSignIn(BrowserResult.Redirect("org.grimoireapp.app://auth/callback?code=c&state=s"))
        runCurrent()
        assertFalse(sync.state.value.signingIn)
        assertNull(sync.state.value.problem)
        assertEquals("sub-a", runner.connection?.account)
        assertTrue(runner.status.value is SyncStatus.Synced)
    }

    @Test fun signOutLeavesSyncAndKeepsTheLibrary() = runTest {
        addNovel(1)
        addNovel(2)
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        // The service never answers, so everything stays queued.
        repeat(4) { remote.failures.add(RemoteFailure.UNAVAILABLE) }
        sync.start()
        runCurrent()
        assertTrue(count("sync_outbox") > 0)
        val library = install.library()
        var queuedAtSignOut = -1L
        identity.beforeSignOut = { queuedAtSignOut = count("sync_outbox") }

        sync.signOut()
        runCurrent()
        // Sync left before the session went: nothing queued was there to send.
        assertEquals(0L, queuedAtSignOut)
        assertEquals(0L, count("sync_outbox"))
        assertEquals(0L, count("sync_state"))
        assertEquals(0L, triggers())
        assertEquals(SyncStatus.Off, runner.status.value)
        assertNull(runner.connection)
        assertEquals(library, install.library())
        assertEquals(AccountState.SignedOut, sync.state.value.account)
    }

    @Test fun anExpiredSessionStopsSyncAndKeepsTheQueueForTheSameAccount() = runTest {
        addNovel(1)
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        // The service does not answer the first sync, so its edits stay queued.
        remote.failures.add(RemoteFailure.UNAVAILABLE)
        sync.start()
        runCurrent()
        val queued = count("sync_outbox")
        assertTrue(queued > 0)

        identity.expire()
        assertNull(sync.downloadAccount())
        runCurrent()
        assertEquals(SyncStatus.Off, runner.status.value)
        assertEquals(queued, count("sync_outbox"))
        // Changes made meanwhile are still noted.
        assertTrue(triggers() > 0)
        assertEquals(AccountState.Expired, sync.state.value.account)

        identity.signIn(reader)
        runCurrent()
        assertEquals("sub-a", runner.connection?.account)
        assertTrue(runner.status.value is SyncStatus.Synced)
        assertFalse(sync.state.value.libraryChoice)
    }

    @Test fun anotherAccountAfterAnExpiryNeverGetsTheFirstOnesQueue() = runTest {
        addNovel(1)
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        // The service does not answer the first sync, so its edits stay queued.
        remote.failures.add(RemoteFailure.UNAVAILABLE)
        sync.start()
        runCurrent()
        identity.expire()
        runCurrent()
        remote.sent.clear()
        remote.calls.clear()

        identity.signIn(other)
        runCurrent()
        // The first account's queue is gone; the library waits for the person's answer.
        assertEquals(0L, count("sync_outbox"))
        assertTrue(sync.state.value.libraryChoice)
        assertNull(sync.downloadAccount())
        assertNull(runner.connection)
        assertEquals(emptyList<String>(), remote.calls)

        sync.takeLibrary(other.subject)
        runCurrent()
        assertFalse(sync.state.value.libraryChoice)
        assertEquals("sub-b", runner.connection?.account)
        assertEquals(other.subject, sync.downloadAccount())
        assertTrue(runner.status.value is SyncStatus.Synced)
        assertEquals(listOf("sub-a", "sub-b"), remotesFor.distinct())
    }

    @Test fun repositoriesAloneStillWaitForConsentBeforeOpeningTheNextAccount() = runTest {
        install.exec("INSERT INTO repos(name,indexUrl,enabled,addedAt) VALUES('Books','https://books.example.org/index.json',1,1)")
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        identity.expire()
        runCurrent()
        remote.calls.clear()
        identity.signIn(other)
        runCurrent()
        assertTrue(sync.state.value.libraryChoice)
        assertNull(runner.connection)
        assertTrue(remote.calls.isEmpty())
        assertEquals(listOf(reader.subject), remotesFor)
        assertEquals(1L, count("repos"))
        sync.takeLibrary(other.subject)
        runCurrent()
        assertEquals(other.subject, runner.connection?.account)
        assertEquals(listOf(reader.subject, other.subject), remotesFor)
    }

    @Test fun anAccountChangeLeavesThenAsksAboutTheLibrary() = runTest {
        addNovel(1)
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        assertEquals("sub-a", runner.connection?.account)

        identity.signIn(other)
        runCurrent()
        assertNull(runner.connection)
        assertEquals(0L, count("sync_state"))
        assertTrue(sync.state.value.libraryChoice)

        // Signing out answers the question too.
        sync.signOut()
        runCurrent()
        assertFalse(sync.state.value.libraryChoice)
    }

    @Test fun signInProblemsAreShownButAClosedBrowserIsNot() = runTest {
        val identity = FakeIdentity()
        val (sync, _) = accountSync(identity)
        sync.start()
        runCurrent()

        identity.signInFailure = AccountProblem.STORAGE
        assertNull(sync.beginSignIn())
        runCurrent()
        assertEquals(AccountProblem.STORAGE, sync.state.value.problem)
        assertFalse(sync.state.value.signingIn)
        identity.signInFailure = null

        sync.beginSignIn()
        sync.finishSignIn(BrowserResult.Cancelled)
        runCurrent()
        assertNull(sync.state.value.problem)
        assertTrue(sync.state.value.signInCancelled)
        assertFalse(sync.state.value.signingIn)
        sync.dismissProblem()
        runCurrent()
        assertFalse(sync.state.value.signInCancelled)

        sync.beginSignIn()
        sync.finishSignIn(BrowserResult.NoBrowser)
        runCurrent()
        assertEquals(AccountProblem.NO_BROWSER, sync.state.value.problem)
        sync.dismissProblem()
        runCurrent()
        assertNull(sync.state.value.problem)
    }

    @Test fun syncNowTurnsSyncBackOnForTheSignedInAccount() = runTest {
        addNovel(1)
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        runner.stop()
        assertNull(runner.connection)

        sync.syncNow()
        runCurrent()
        assertEquals("sub-a", runner.connection?.account)
        assertTrue(runner.status.value is SyncStatus.Synced)
    }

    @Test fun aRefusedSignInHaltsUntilSyncNow() = runTest {
        addNovel(1)
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        remote.failures.add(RemoteFailure.SIGNED_OUT)
        sync.start()
        runCurrent()
        val failed = runner.status.value as SyncStatus.Failed
        assertEquals(RemoteFailure.SIGNED_OUT, failed.failure)
        assertNull(sync.downloadAccount())
        assertNull(failed.next)

        sync.syncNow()
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)
        assertEquals(reader.subject, sync.downloadAccount())
    }

    @Test fun anAccountBeingDeletedCannotOwnNewDownloads() = runTest {
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        remote.failures.add(RemoteFailure.ACCOUNT_DELETING)
        sync.start()
        runCurrent()
        assertEquals(RemoteFailure.ACCOUNT_DELETING, (runner.status.value as SyncStatus.Failed).failure)
        assertNull(sync.downloadAccount())
    }

    @Test fun decisionsFollowTheSignInNotItsLaggingCopy() = runTest {
        addNovel(1)
        val identity = FakeIdentity(AccountState.SignedIn(reader), lagging = true)
        val (sync, runner) = accountSync(identity)
        // The saved session is read while the screen's copy still says Loading.
        sync.start()
        runCurrent()
        assertEquals(AccountState.Loading, identity.state.value)
        assertEquals("sub-a", runner.connection?.account)

        // Another account: the session the runner gets is the new one, not the copy's.
        identity.signIn(other)
        runCurrent()
        assertEquals(AccountState.Loading, identity.state.value)
        // Wait for the library decision before even resolving the endpoint or making a remote.
        assertEquals(listOf("sub-a"), remotesFor)
        assertNull(runner.connection)
        assertEquals(0L, count("sync_state"))
        sync.takeLibrary(other.subject)
        runCurrent()
        assertEquals("sub-b", runner.connection?.account)
        assertEquals(listOf("sub-a", "sub-b"), remotesFor)
        assertEquals("sub-b", install.text("SELECT account FROM sync_owner"))
    }

    @Test fun aFailedRunnerChangeIsShownAndTheChangesAfterItStillRun() = runTest {
        addNovel(1)
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        remoteFailure = IllegalStateException("broken")
        sync.start()
        runCurrent()
        assertEquals(AccountProblem.SYNC_NOT_STARTED, sync.state.value.problem)
        assertNull(runner.connection)

        // The command loop is still alive: sync now connects, and sign-out leaves.
        sync.syncNow()
        runCurrent()
        assertEquals("sub-a", runner.connection?.account)
        sync.signOut()
        runCurrent()
        assertNull(runner.connection)
        assertEquals(0L, count("sync_state"))
        assertEquals(0L, count("sync_outbox"))
    }

    @Test fun aSignOutThatFailsLocallyStillLeftSync() = runTest {
        addNovel(1)
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        identity.signOutFailure = AccountProblem.STORAGE

        sync.signOut()
        runCurrent()
        assertEquals(AccountProblem.CLEAR_FAILED, sync.state.value.problem)
        assertNull(runner.connection)
        assertEquals(0L, count("sync_outbox"))
        assertEquals(AccountState.SignedOut, sync.state.value.account)
    }

    @Test fun anUnreadableSavedSessionIsShownAndSyncsNothing() = runTest {
        addNovel(1)
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        identity.restoreFailure = AccountProblem.STORAGE
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        assertEquals(AccountProblem.RESTORE_FAILED, sync.state.value.problem)
        assertTrue(sync.state.value.restoreFailed)
        assertNull(runner.connection)
        assertEquals(emptyList<String>(), remotesFor)

        // Reading it again once the store answers picks up where start left off.
        identity.restoreFailure = null
        sync.retryRestore()
        runCurrent()
        assertFalse(sync.state.value.restoreFailed)
        assertNull(sync.state.value.problem)
        assertEquals(AccountState.SignedIn(reader), sync.state.value.account)
        assertEquals(reader.subject, runner.connection?.account)
    }

    @Test fun anUnreadableSavedSessionCanBeForgottenToSignInAgain() = runTest {
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        identity.restoreFailure = AccountProblem.STORAGE
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        sync.retryRestore()
        runCurrent()
        assertTrue(sync.state.value.restoreFailed)
        assertEquals(AccountState.Loading, sync.state.value.account)
        sync.signOut()
        runCurrent()
        assertFalse(sync.state.value.restoreFailed)
        assertEquals(AccountState.SignedOut, sync.state.value.account)
        assertFalse(marker.exists())
        assertNull(runner.connection)
        assertTrue(sync.beginSignIn() != null)
    }

    @Test fun aRedirectOfAnotherTripLeavesTheCurrentSignInOpen() = runTest {
        val identity = FakeIdentity()
        val (sync, _) = accountSync(identity)
        sync.start()
        sync.signInAsync()
        runCurrent()
        val url = sync.hostedSignIn.value
        assertTrue(url != null)
        identity.ignoreRedirects = true
        sync.finishSignIn(BrowserResult.Redirect("org.grimoireapp.app://auth/callback?code=old&state=old"))
        runCurrent()
        assertTrue(sync.state.value.signingIn)
        assertEquals(url, sync.hostedSignIn.value)
        // Its timeout still runs.
        kotlinx.coroutines.delay(SIGN_IN_TIMEOUT_MS + 1)
        assertFalse(sync.state.value.signingIn)
        assertNull(sync.hostedSignIn.value)
    }

    @Test fun anUnclearedSessionKeepsSyncOffUntilSignOutIsRetried() = runTest {
        addNovel(1)
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        identity.clearFailure = AccountProblem.STORAGE
        sync.signOut()
        runCurrent()
        assertEquals(AccountProblem.CLEAR_FAILED, sync.state.value.problem)
        assertEquals(AccountState.SignedIn(reader), sync.state.value.account)
        assertTrue(sync.state.value.signOutPending)
        assertFalse(sync.state.value.signingOut)
        assertNull(sync.downloadAccount())
        remotesFor.clear()
        sync.syncNow()
        runCurrent()
        assertEquals(AccountProblem.CLEAR_FAILED, sync.state.value.problem)
        assertNull(runner.connection)
        assertTrue(remotesFor.isEmpty())
        identity.clearFailure = null
        sync.signOut()
        runCurrent()
        assertFalse(sync.state.value.signOutPending)
        assertEquals(AccountState.SignedOut, sync.state.value.account)
    }

    @Test fun aRunnerHeldElsewhereIsLeftAlone() = runTest {
        addNovel(1)
        var held = true
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity) { held }
        sync.start()
        runCurrent()
        assertNull(runner.connection)
        assertEquals(emptyList<String>(), remotesFor)

        // Released (SYNC_STOP / SYNC_LEAVE): "Sync now" hands it to the account.
        held = false
        sync.syncNow()
        runCurrent()
        assertEquals("sub-a", runner.connection?.account)
    }

    @Test fun aFailedLeaveKeepsSignOutRetryable() = runTest {
        addNovel(1)
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, _) = accountSync(identity)
        sync.start()
        runCurrent()
        failTransaction = 1
        sync.signOut()
        runCurrent()
        assertEquals(AccountProblem.SYNC_NOT_STOPPED, sync.state.value.problem)
        assertEquals(AccountState.SignedIn(reader), sync.state.value.account)
        assertFalse("signOut" in identity.calls)
        assertNull(sync.downloadAccount())
        sync.syncNow()
        sync.dismissProblem()
        runCurrent()
        assertEquals(AccountProblem.SYNC_NOT_STOPPED, sync.state.value.problem)
        sync.signOut()
        runCurrent()
        assertEquals(0L, count("sync_outbox"))
        assertEquals(AccountState.SignedOut, sync.state.value.account)
    }

    @Test fun anAccountNeverTurnsOffARunnerHeldElsewhere() = runTest {
        addNovel(1)
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity) { true }
        sync.start()
        runCurrent()
        // Keep a developer's unsent edits in the queue throughout the account events.
        remote.failures.add(RemoteFailure.UNAVAILABLE)
        runner.start(SyncConnection(SyncSession("local", ENDPOINT) { "token" }, INTERVAL), takeLibrary = true)
        runCurrent()

        val queued = count("sync_outbox")
        assertTrue(queued > 0)
        val before = remote.calls.toList()
        sync.syncNow()
        runCurrent()
        assertEquals(before, remote.calls.toList())
        identity.signIn(other)
        runCurrent()
        assertEquals("local", runner.connection?.account)
        identity.expire()
        runCurrent()
        assertEquals("local", runner.connection?.account)
        identity.signIn(reader)
        runCurrent()
        sync.signOut()
        runCurrent()
        assertEquals("local", runner.connection?.account)
        assertEquals(queued, count("sync_outbox"))
        assertEquals("local", install.text("SELECT account FROM sync_state"))
        assertNull(sync.state.value.problem)
    }

    @Test fun interruptedSignOutFinishesBeforeAnyRestoredAccountCanSync() = runTest {
        val old = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, _) = accountSync(old)
        sync.start()
        runCurrent()
        old.beforeSignOut = {
            assertTrue(marker.exists())
            assertEquals(0L, count("sync_state"))
            throw IllegalStateException("process interrupted")
        }
        // Only the injected interruption, never another failure after the marker was written.
        val caught = runCatching { sync.signOut() }.exceptionOrNull()
        assertTrue(caught is IllegalStateException)
        assertEquals("process interrupted", caught?.message)
        remotesFor.clear()
        val restored = FakeIdentity(AccountState.SignedIn(reader))
        val (restart, _) = accountSync(restored)
        restart.start()
        runCurrent()
        assertTrue(remotesFor.isEmpty())
        assertEquals(AccountState.SignedOut, restored.current())
        assertFalse(marker.exists())
    }

    @Test fun markerWriteFailureDoesNotLeaveOrSignOut() = runTest {
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        assertTrue(marker.mkdir())
        sync.signOut()
        runCurrent()
        assertEquals(reader.subject, runner.connection?.account)
        assertFalse("signOut" in identity.calls)
        assertEquals(AccountProblem.CLEAR_FAILED, sync.state.value.problem)
        assertFalse(sync.state.value.signingOut)
        assertFalse(sync.state.value.signOutPending)
        assertEquals(reader.subject, sync.downloadAccount())
    }

    @Test fun interruptedSignOutBlocksRedirectAndUndeletableMarkerBlocksNewAttempt() = runTest {
        val identity = FakeIdentity()
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        assertTrue(sync.beginSignIn() != null)
        identity.next = reader
        assertTrue(marker.mkdir())
        marker.resolve("child").createNewFile()
        sync.finishSignIn(BrowserResult.Redirect("ignored"))
        runCurrent()
        assertFalse("completeSignIn" in identity.calls)
        assertNull(runner.connection)
        assertFalse(sync.state.value.signingIn)
        assertEquals(AccountState.SignedOut, identity.current())
        identity.calls.clear()
        assertNull(sync.beginSignIn())
        runCurrent()
        assertFalse("startSignIn" in identity.calls)
        assertFalse(sync.state.value.signingIn)
        assertEquals(AccountProblem.STORAGE, sync.state.value.problem)
    }

    @Test fun replayCannotCancelANewerSignIn() = runTest {
        val identity = FakeIdentity()
        val (sync, _) = accountSync(identity)
        sync.start()
        runCurrent()
        marker.createNewFile()
        sync.signOutAsync(replay = true)
        assertTrue(sync.beginSignIn() != null)
        runCurrent()
        assertFalse("signOut" in identity.calls)
        assertFalse(marker.exists())
    }

    @Test fun aQueuedReplayKeepsARestoredSessionFromStartingASignIn() = runTest {
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        marker.createNewFile()
        sync.signOutAsync(replay = true)
        assertNull(sync.beginSignIn())
        assertFalse("startSignIn" in identity.calls)
        assertTrue(marker.exists())
        // The replay then finishes the sign-out it stands for.
        runCurrent()
        assertTrue("signOut" in identity.calls)
        assertFalse(marker.exists())
        assertEquals(AccountState.SignedOut, identity.current())
        assertNull(runner.connection)
    }

    @Test fun confirmingTwiceCannotSignOutTheNextSession() = runTest {
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        val clearing = CompletableDeferred<Unit>()
        identity.beforeSignOut = { clearing.await() }
        sync.signOutAsync()
        runCurrent()
        assertTrue(sync.state.value.signingOut)
        val second = sync.signOutAsync()
        assertNull(sync.downloadAccount())
        identity.next = reader
        // Both browser events wait behind the first sign-out, ahead of a duplicate command.
        launch { checkNotNull(sync.beginSignIn()) }
        launch { sync.finishSignIn(BrowserResult.Redirect("ignored")) }
        runCurrent()
        assertFalse(second.isCompleted)
        clearing.complete(Unit)
        runCurrent()
        assertTrue(second.isCompleted)
        assertFalse(sync.state.value.signingOut)
        assertEquals(AccountState.SignedIn(reader), identity.current())
        assertEquals(1, identity.calls.count { it == "signOut" })
        assertEquals(reader.subject, runner.connection?.account)
        assertEquals(reader.subject, sync.downloadAccount())
        assertNull(sync.state.value.problem)
    }

    @Test fun signingOutSerializesStarts() = runTest {
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        identity.beforeSignOut = {
            sync.syncNow()
            kotlinx.coroutines.yield()
            assertNull(runner.connection)
        }
        sync.signOutAsync()
        runCurrent()
        assertEquals(listOf(reader.subject), remotesFor)
        assertFalse(marker.exists())
        assertEquals(AccountState.SignedOut, identity.current())
    }

    @Test fun aConfirmationCannotTransferTheLibraryToAnotherAccount() = runTest {
        addNovel(1)
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        identity.signIn(other)
        runCurrent()
        assertTrue(sync.state.value.libraryChoice)
        remote.calls.clear()
        sync.takeLibrary(other.subject)
        identity.signIn(other.copy(subject = "sub-c"))
        runCurrent()
        assertTrue(sync.state.value.libraryChoice)
        assertNull(runner.connection)
        assertTrue(remote.calls.isEmpty())
        assertEquals(reader.subject, install.text("SELECT account FROM sync_owner"))
    }

    @Test fun aFailedCleanupAfterExpiryKeepsThePreviousQueue() = runTest {
        addNovel(1)
        remote.failures.add(RemoteFailure.UNAVAILABLE)
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        identity.expire()
        runCurrent()
        val queued = count("sync_outbox")
        assertTrue(queued > 0)
        remote.calls.clear()
        failTransaction = 2 // First detect the old account, then fail leave.
        identity.signIn(other)
        runCurrent()
        assertEquals(AccountProblem.SYNC_NOT_STARTED, sync.state.value.problem)
        assertNull(runner.connection)
        assertEquals(queued, count("sync_outbox"))
        assertTrue(remote.calls.isEmpty())
    }

    @Test fun returningToTheSameAccountReusesCategoryIds() = runTest {
        val row = install.save(CategoryEntity(name = "Mine", order = 1))
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        val original = checkNotNull(install.categoryId(row))
        sync.signOut()
        runCurrent()
        identity.signIn(reader)
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)
        assertEquals(original, install.categoryId(row))
        assertEquals(1L, count("categories WHERE name = 'Mine'"))
        identity.signIn(other)
        runCurrent()
        sync.takeLibrary(other.subject)
        runCurrent()
        assertTrue(original != checkNotNull(install.categoryId(row)))
        val starts = remotesFor.size
        sync.takeLibrary(other.subject)
        runCurrent()
        assertEquals(starts, remotesFor.size)
    }

    @Test fun anAccountEventWaitsForDebugTakeover() = runTest {
        var held = false
        val identity = FakeIdentity(AccountState.SignedOut)
        val (sync, runner) = accountSync(identity) { held }
        sync.start()
        runCurrent()
        runner.ownership.lock()
        try {
            runner.start(SyncConnection(SyncSession("local", ENDPOINT) { "token" }, INTERVAL))
            sync.signOutAsync()
            runCurrent()
            held = true
        } finally {
            runner.ownership.unlock()
        }
        runCurrent()
        assertEquals("local", runner.connection?.account)
    }

    @Test fun unexpectedSignOutFailureCompletesTheCallerAndTheLoopContinues() = runTest {
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val (sync, runner) = accountSync(identity)
        sync.start()
        runCurrent()
        val failure = IllegalStateException("session unavailable")
        identity.beforeSignOut = { throw failure }
        val caught = runCatching { sync.signOut() }.exceptionOrNull()
        assertTrue(caught is IllegalStateException)
        assertEquals(failure.message, caught?.message)
        runCurrent()
        assertEquals(AccountProblem.SYNC_NOT_STOPPED, sync.state.value.problem)
        sync.syncNow()
        runCurrent()
        assertNull(runner.connection)
        identity.beforeSignOut = null
        sync.signOut()
    }

    companion object {
        const val ENDPOINT = "https://api.grimoireapp.org"
        const val INTERVAL = 600_000L
    }
}
