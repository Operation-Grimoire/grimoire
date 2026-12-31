package io.grimoire.app.domain.auth

import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.preferences.HiddenCategoriesPreferences
import io.grimoire.app.data.preferences.Preference
import io.grimoire.app.data.preferences.PreferenceStore
import io.grimoire.app.data.sync.LibraryInstall
import io.grimoire.app.data.sync.SyncConnection
import io.grimoire.app.data.sync.SyncRunner
import io.grimoire.reading.sync.EditResult
import io.grimoire.reading.sync.HiddenLock
import io.grimoire.reading.sync.HiddenLockRecord
import io.grimoire.reading.sync.HiddenLockResult
import io.grimoire.reading.sync.HiddenPin
import io.grimoire.reading.sync.HiddenPinHash
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.PullResponse
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.Rejection
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.StampedHiddenLock
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Random
import kotlin.coroutines.EmptyCoroutineContext

/** The hidden-categories PIN on this device, and the account's lock through a real runner and store. */
@OptIn(ExperimentalCoroutinesApi::class)
class HiddenCategoriesAuthManagerTest {
    /** A service with one account that keeps nothing but the lock, and refuses every edit. */
    private class LockService(val now: () -> Long) : SyncRemote {
        var lock: HiddenLockRecord? = null
        private var seq = 0L
        val lockPushes = ArrayList<StampedHiddenLock>()

        /** The next lock pushed is never applied, and its answer never arrives. */
        var loseNextLock = false

        /** Every lock pushed is refused, as one the service will not take. */
        var refuseLocks = false

        fun set(value: HiddenLock, wall: Long): HiddenLockRecord =
            HiddenLockRecord(value.enabled, value.pin, ++seq, Hlc(wall, 0, "dev_other")).also { lock = it }

        override suspend fun register(deviceId: String, device: SyncDevice) {}

        override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse =
            PushResponse(edits.map { EditResult.Rejected(Rejection.OTHER) }, now())

        override suspend fun push(
            deviceId: String,
            clientToken: String,
            edits: List<StampedEdit>,
            hiddenLock: StampedHiddenLock?,
        ): PushResponse {
            val sent = hiddenLock ?: return push(deviceId, clientToken, edits)
            lockPushes += sent
            if (loseNextLock) {
                loseNextLock = false
                throw SyncRemoteException(RemoteFailure.UNAVAILABLE)
            }
            if (refuseLocks) {
                return PushResponse(edits.map { EditResult.Rejected(Rejection.OTHER) }, now(), HiddenLockResult.Rejected(Rejection.OTHER))
            }
            val current = lock
            val result = if (current == null || sent.hlc > current.hlc) {
                HiddenLockResult.Accepted(EditResult.Outcome.APPLIED, HiddenLockRecord(sent.lock.enabled, sent.lock.pin, ++seq, sent.hlc).also { lock = it })
            } else {
                HiddenLockResult.Accepted(EditResult.Outcome.SUPERSEDED, current)
            }
            return PushResponse(edits.map { EditResult.Rejected(Rejection.OTHER) }, now(), result)
        }

        override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
            val from = cursor?.toLong() ?: 0
            return PullResponse(emptyList(), "$seq", true, now(), lock?.takeIf { it.seq > from })
        }
    }

    private class MemoryPreferences : PreferenceStore {
        private val values = HashMap<String, MutableStateFlow<Any?>>()

        /** The next write to this key fails, as a write that never reached the disk. */
        var failNextSet: String? = null

        private fun <T> pref(key: String, default: T): Preference<T> = object : Preference<T> {
            private val flow = values.getOrPut(key) { MutableStateFlow(default) }
            override fun key() = key
            override fun defaultValue() = default

            @Suppress("UNCHECKED_CAST")
            override fun changes(): Flow<T> = flow as Flow<T>
            override suspend fun set(value: T) {
                if (failNextSet == key) {
                    failNextSet = null
                    throw java.io.IOException("write failed")
                }
                flow.value = value
            }
        }

        override fun getBoolean(key: String, defaultValue: Boolean, readErrorValue: Boolean) = pref(key, defaultValue)
        override fun getInt(key: String, defaultValue: Int) = pref(key, defaultValue)
        override fun getLong(key: String, defaultValue: Long) = pref(key, defaultValue)
        override fun getString(key: String, defaultValue: String) = pref(key, defaultValue)
        override fun <T> getObject(key: String, defaultValue: T, serialize: (T) -> String, deserialize: (String) -> T?) = pref(key, defaultValue)
    }

    private var now = 1_800_000_000_000L
    private val service = LockService { now }
    private val install = LibraryInstall(service, Random(1), Random(2))
    private val store = MemoryPreferences()
    private val preferences = HiddenCategoriesPreferences(store)
    private val failures = ArrayList<Exception>()
    private val remoteHash = HiddenPin.hash("1357", ByteArray(16) { 7 })
    private val other = HiddenPin.hash("9753", ByteArray(16) { 9 })

    private fun TestScope.runner() = SyncRunner(
        install.database, backgroundScope, SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), { service }, emptyFlow(),
        SyncClock.wallOnly { now }, random = Random(3),
    )

    private fun connection(account: String = "owner") = SyncConnection(SyncSession(account, "http://127.0.0.1:1") { "token" })

    /** The runner's sync, with failures and a look before each read when a test asks. */
    private class FlakySync(private val inner: HiddenLockSync) : HiddenLockSync by inner {
        var failQueues = 0
        var views = 0
        var beforeView: suspend (Int) -> Unit = {}

        override suspend fun view(): io.grimoire.reading.sync.HiddenLockView? {
            beforeView(++views)
            return inner.view()
        }

        override suspend fun queue(lock: HiddenLock): Boolean {
            if (failQueues > 0) {
                failQueues--
                throw java.io.IOException("queue failed")
            }
            return inner.queue(lock)
        }
    }

    private fun flaky(runner: SyncRunner) = FlakySync(RunnerHiddenLockSync(runner))

    private fun manager(sync: FlakySync) =
        HiddenCategoriesAuthManager(preferences, { sync }, EmptyCoroutineContext, Random(4)) { failures += it }

    private fun manager(runner: SyncRunner) =
        HiddenCategoriesAuthManager(preferences, { RunnerHiddenLockSync(runner) }, EmptyCoroutineContext, Random(4)) { failures += it }

    private suspend fun localHash(): HiddenPinHash? =
        HiddenCategoriesAuthManager.decodeLock(preferences.pinLock.changes().first())

    /** Signs in and finishes the first sync, then lets the manager look. */
    private suspend fun TestScope.signIn(runner: SyncRunner, auth: HiddenCategoriesAuthManager, account: String = "owner") {
        runner.start(connection(account))
        runCurrent()
        auth.reconcile()
        runCurrent()
        auth.reconcile()
    }

    private suspend fun legacy(pin: String) {
        val salt = "c2FsdHNhbHRzYWx0c2FsdA=="
        val digest = MessageDigest.getInstance("SHA-256").apply {
            update(salt.toByteArray())
            update(pin.toByteArray())
        }.digest().joinToString("") { "%02x".format(it) }
        preferences.pinSalt.set(salt)
        preferences.pinHash.set(digest)
    }

    @Test fun recentsClosesBeforeUnlockAndIgnoresAnEarlierFramesCommit() = runTest {
        val auth = manager(runner())
        val enabled = mutableMapOf<String, Boolean>()
        val pictures = RecentsPictures<String> { name, show ->
            if (enabled[name] == true && !show) assertFalse(auth.isUnlocked.value)
            enabled[name] = show
        }
        pictures.created("main", showsBooks = true)
        assertEquals(false, enabled["main"])
        auth.observeSession(pictures::sessionChanged)
        val initial = requireNotNull(pictures.frame.value)
        pictures.drawn("main", initial)
        assertEquals(true, enabled["main"])
        pictures.created("overlay", showsBooks = false)
        auth.unlock()
        assertEquals(mapOf("main" to false, "overlay" to false), enabled)
        val first = pictures.session.value
        pictures.categoriesChanged(first, hidden = true)
        assertNull(pictures.frame.value)
        auth.lock()
        val locked = requireNotNull(pictures.frame.value)
        assertEquals(false, enabled["main"])
        auth.unlock()
        pictures.drawn("main", locked)
        pictures.categoriesChanged(first, hidden = false)
        assertNull(pictures.frame.value)
        assertEquals(false, enabled["main"])
        auth.lock()
        pictures.destroyed("main")
        pictures.created("rotated", showsBooks = true)
        val current = requireNotNull(pictures.frame.value)
        pictures.drawn("main", current)
        assertEquals(false, enabled["rotated"])
        pictures.drawn("rotated", current)
        assertEquals(true, enabled["rotated"])
        assertEquals(true, enabled["overlay"])
    }

    @Test fun recentsAllowsAnUnlockedSessionWithoutHiddenCategoriesUntilOneAppears() {
        val enabled = mutableMapOf<String, Boolean>()
        val pictures = RecentsPictures<String> { name, show -> enabled[name] = show }
        pictures.sessionChanged(true)
        pictures.created("main", showsBooks = true)
        val session = pictures.session.value
        assertNull(pictures.frame.value)
        pictures.categoriesChanged(session, hidden = false)
        val empty = requireNotNull(pictures.frame.value)
        pictures.drawn("main", empty)
        assertEquals(true, enabled["main"])
        pictures.categoriesChanged(session, hidden = true)
        pictures.drawn("main", empty)
        assertEquals(false, enabled["main"])
        pictures.categoriesChanged(session, hidden = false)
        pictures.drawn("main", requireNotNull(pictures.frame.value))
        assertEquals(true, enabled["main"])
    }

    @Test fun aFirstSignInTakesTheAccountsLockOverTheLocalPin() = runTest {
        service.set(HiddenLock.enabled(remoteHash), now)
        val runner = runner()
        val auth = manager(runner)
        auth.setPin("2468")
        auth.unlock()
        signIn(runner, auth)

        assertEquals(remoteHash, localHash())
        assertTrue(service.lockPushes.isEmpty())
        assertFalse(auth.isUnlocked.value)
        assertTrue(auth.verifyPin("1357"))
        assertFalse(auth.verifyPin("2468"))
        assertTrue(failures.isEmpty())
    }

    @Test fun aFirstSignInSendsTheLocalPinWhenTheAccountHasNone() = runTest {
        val runner = runner()
        val auth = manager(runner)
        auth.setPin("2468")
        val mine = localHash()
        signIn(runner, auth)

        assertEquals(HiddenLock.enabled(mine!!), service.lockPushes.single().lock)
        assertEquals(mine, service.lock?.pin)
        assertNull(runner.hiddenLockView()?.pending)
        // The answer to its own lock changes nothing here.
        assertEquals(mine, localHash())
    }

    @Test fun noLockIsSentBeforeTheFirstPullEnds() = runTest {
        val runner = runner()
        val auth = manager(runner)
        auth.setPin("2468")
        // Signed in, the first pull not yet run.
        runner.queueHiddenLock(HiddenLock.DISABLED).let { assertFalse(it) }
        install.sync { saveState(io.grimoire.reading.sync.SyncState("owner", "dev_a")) }
        auth.reconcile()
        assertNull(runner.hiddenLockView()?.pending)
    }

    @Test fun aDeviceWithoutAPinSendsNothing() = runTest {
        val runner = runner()
        val auth = manager(runner)
        signIn(runner, auth)
        runner.syncNow()
        runCurrent()
        auth.reconcile()
        assertTrue(service.lockPushes.isEmpty())
        assertNull(service.lock)
    }

    @Test fun settingAPinSendsItAtOnce() = runTest {
        val runner = runner()
        val auth = manager(runner)
        signIn(runner, auth)
        auth.setPin("2468")
        runCurrent()
        assertEquals(localHash(), service.lock?.pin)
        assertTrue(auth.hasPin.first())
    }

    @Test fun removingThePinKeepsHiddenCategoriesHiddenAndRemovesItEverywhere() = runTest {
        val hidden = install.save(CategoryEntity(name = "Secret", isHidden = true))
        val runner = runner()
        val auth = manager(runner)
        signIn(runner, auth)
        auth.setPin("2468")
        runCurrent()
        preferences.biometricEnabled.set(true)
        auth.unlock()

        auth.clearPin()
        runCurrent()

        assertEquals(1L, install.long("SELECT isHidden FROM categories WHERE id = ?", hidden))
        assertFalse(auth.hasPin.first())
        assertFalse(auth.isUnlocked.value)
        assertFalse(preferences.biometricEnabled.changes().first())
        assertEquals(HiddenLock.DISABLED, service.lockPushes.last().lock)
        assertEquals(false, service.lock?.enabled)
    }

    @Test fun aNewerLockFromAnotherDeviceLocksAnUnlockedSessionAgain() = runTest {
        val runner = runner()
        val auth = manager(runner)
        signIn(runner, auth)
        auth.setPin("2468")
        runCurrent()
        auth.unlock()
        preferences.biometricEnabled.set(true)

        now += 1_000
        service.set(HiddenLock.enabled(remoteHash), now)
        runner.syncNow()
        runCurrent()
        auth.reconcile()

        assertFalse(auth.isUnlocked.value)
        assertEquals(remoteHash, localHash())
        // Biometrics stay this device's own choice.
        assertTrue(preferences.biometricEnabled.changes().first())
        // Who types the old PIN is told that it changed, until a PIN is set or accepted here.
        assertTrue(auth.pinChanged.first())
        auth.setPin("1357")
        assertFalse(auth.pinChanged.first())
    }

    @Test fun aRemovalFromAnotherDeviceRemovesThePinHere() = runTest {
        val runner = runner()
        val auth = manager(runner)
        signIn(runner, auth)
        auth.setPin("2468")
        runCurrent()
        now += 1_000
        service.set(HiddenLock.DISABLED, now)
        runner.syncNow()
        runCurrent()
        auth.reconcile()
        assertFalse(auth.hasPin.first())
        assertTrue(auth.pinChanged.first())
        // Nothing is sent back.
        assertEquals(1, service.lockPushes.size)
    }

    @Test fun theLocalSessionIsNotSyncedAndOwnAnswersDoNotLock() = runTest {
        val runner = runner()
        val auth = manager(runner)
        signIn(runner, auth)
        auth.setPin("2468")
        auth.unlock()
        runCurrent()
        auth.reconcile()
        // The service's answer to this device's own PIN keeps the session unlocked.
        assertTrue(auth.isUnlocked.value)
        auth.lock()
        auth.reconcile()
        assertEquals(1, service.lockPushes.size)
    }

    @Test fun anOldPinIsRehashedAtItsNextUnlockAndSent() = runTest {
        legacy("4321")
        val runner = runner()
        val auth = manager(runner)
        signIn(runner, auth)
        // An old PIN is never sent as it is.
        assertTrue(service.lockPushes.isEmpty())
        assertTrue(auth.hasPin.first())
        assertFalse(auth.verifyPin("1234"))

        assertTrue(auth.verifyPin("4321"))
        runCurrent()
        val hash = localHash()!!
        assertEquals(HiddenPin.ALGORITHM, hash.algorithm)
        assertEquals(HiddenPin.ITERATIONS, hash.iterations)
        assertEquals("", preferences.pinHash.changes().first())
        assertEquals("", preferences.pinSalt.changes().first())
        assertEquals(hash, service.lock?.pin)
        assertTrue(auth.verifyPin("4321"))
    }

    @Test fun anOldPinIsRehashedEvenWhenNotSyncing() = runTest {
        legacy("4321")
        val auth = manager(runner())
        assertTrue(auth.verifyPin("4321"))
        assertTrue(HiddenPin.verify("4321", localHash()!!))
        assertEquals("", preferences.pinHash.changes().first())
    }

    @Test fun anAccountLockThatArrivesBeforeTheOldPinIsUnlockedReplacesIt() = runTest {
        legacy("4321")
        service.set(HiddenLock.enabled(remoteHash), now)
        val runner = runner()
        val auth = manager(runner)
        signIn(runner, auth)
        assertEquals(remoteHash, localHash())
        assertEquals("", preferences.pinHash.changes().first())
        assertFalse(auth.verifyPin("4321"))
        assertTrue(auth.verifyPin("1357"))
        assertTrue(service.lockPushes.isEmpty())
    }

    @Test fun theAccountLockWinsOverAnOldPinUnlockedAfterItArrived() = runTest {
        legacy("4321")
        val runner = runner()
        val auth = manager(runner)
        signIn(runner, auth)
        service.set(HiddenLock.enabled(remoteHash), now)
        runner.syncNow()
        runCurrent()
        // The sync went through, and the manager has not looked yet: the unlock does.
        assertFalse(auth.verifyPin("4321"))
        assertEquals(remoteHash, localHash())
        assertTrue(service.lockPushes.isEmpty())
    }

    @Test fun signingOutForgetsWhichLockThePinAgreedWithAndTheNextAccountKeepsItsOwn() = runTest {
        val runner = runner()
        val auth = manager(runner)
        signIn(runner, auth)
        auth.setPin("2468")
        runCurrent()
        auth.reconcile()
        assertTrue(preferences.syncedLock.changes().first().startsWith("owner:"))

        runner.leave()
        assertNull(runner.hiddenLockView())
        auth.reconcile()
        assertEquals("", preferences.syncedLock.changes().first())
        // Nothing of the first account's lock is left to send for the next.
        assertTrue(install.sync { pendingHiddenLock() == null && hiddenLock() == null })

        val other = LockService { now }
        other.set(HiddenLock.enabled(remoteHash), now)
        val second = SyncRunner(
            install.database, backgroundScope, SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), { other }, emptyFlow(),
            SyncClock.wallOnly { now }, random = Random(5),
        )
        val next = manager(second)
        second.start(connection("someone else"), takeLibrary = true)
        runCurrent()
        next.reconcile()
        assertEquals(remoteHash, localHash())
        assertTrue(other.lockPushes.isEmpty())
    }

    @Test fun theManagerFollowsEachSync() = runTest {
        val runner = runner()
        val auth = manager(runner)
        backgroundScope.launch { auth.followSync() }
        runner.start(connection())
        runCurrent()
        auth.unlock()
        now += 1_000
        service.set(HiddenLock.enabled(remoteHash), now)
        runner.syncNow()
        runCurrent()
        assertEquals(remoteHash, localHash())
        assertFalse(auth.isUnlocked.value)
    }

    @Test fun aPinChangedWhileTheLastIsOnItsWayIsNotLostToAnOlderLock() = runTest {
        val runner = runner()
        val auth = manager(runner)
        signIn(runner, auth)
        // The first PIN goes, and its answer never comes back.
        service.loseNextLock = true
        auth.setPin("2468")
        runCurrent()
        assertTrue(runner.hiddenLockView()?.pending?.batch != null)
        // Meanwhile another device sets its own, and later still this device changes its PIN.
        now += 500
        service.set(HiddenLock.enabled(remoteHash), now)
        now += 500
        auth.setPin("8642")
        auth.unlock()
        val mine = localHash()!!
        runCurrent()
        auth.reconcile()

        // The newest choice, this device's second PIN, wins everywhere and the session stays open.
        assertEquals(HiddenLock.enabled(mine), service.lockPushes.last().lock)
        assertEquals(mine, service.lock?.pin)
        assertEquals(mine, localHash())
        assertTrue(auth.isUnlocked.value)
        assertNull(runner.hiddenLockView()?.pending)
    }

    @Test fun aLockSetAsideBlocksNeitherANewerLockNorTheNextChange() = runTest {
        val runner = runner()
        val auth = manager(runner)
        signIn(runner, auth)
        service.refuseLocks = true
        auth.setPin("2468")
        runCurrent()
        auth.reconcile()
        assertTrue(runner.hiddenLockView()?.pending?.rejection != null)
        // Refused once: the same lock is not queued again by itself.
        assertEquals(1, service.lockPushes.size)

        // A newer lock from another device is still taken, and the refused one goes.
        service.refuseLocks = false
        now += 1_000
        service.set(HiddenLock.enabled(remoteHash), now)
        auth.unlock()
        runner.syncNow()
        runCurrent()
        auth.reconcile()
        assertEquals(remoteHash, localHash())
        assertFalse(auth.isUnlocked.value)
        assertNull(runner.hiddenLockView()?.pending)

        // And the next change here is sent.
        now += 1_000
        auth.setPin("1357")
        runCurrent()
        assertEquals(localHash(), service.lock?.pin)
        assertTrue(HiddenPin.verify("1357", service.lock!!.pin!!))
    }

    @Test fun aChangeAfterARefusedLockIsSentInItsPlace() = runTest {
        val runner = runner()
        val auth = manager(runner)
        signIn(runner, auth)
        service.refuseLocks = true
        auth.setPin("2468")
        runCurrent()
        service.refuseLocks = false
        auth.setPin("1357")
        runCurrent()
        assertEquals(localHash(), service.lock?.pin)
        assertNull(runner.hiddenLockView()?.pending)
    }

    @Test fun anOldPinOfOtherDigitsStillUnlocksAndStaysAsItIs() = runTest {
        legacy("١٢٣٤")
        val runner = runner()
        val auth = manager(runner)
        signIn(runner, auth)
        assertTrue(auth.verifyPin("١٢٣٤"))
        runCurrent()
        auth.reconcile()
        // It cannot be a synced PIN: it stays the old hash, and nothing is sent.
        assertNull(localHash())
        assertTrue(preferences.pinHash.changes().first().isNotEmpty())
        assertTrue(service.lockPushes.isEmpty())
        assertNull(runner.hiddenLockView()?.pending)
        assertTrue(auth.verifyPin("١٢٣٤"))
        assertFalse(auth.verifyPin("1234"))
    }

    @Test fun changingASyncedPinSendsTheNewOne() = runTest {
        val runner = runner()
        val auth = manager(runner)
        signIn(runner, auth)
        auth.setPin("2468")
        runCurrent()
        auth.reconcile()
        val first = localHash()!!
        assertEquals(first, service.lock?.pin)

        auth.setPin("1357")
        runCurrent()
        auth.reconcile()
        val second = localHash()!!
        assertEquals(2, service.lockPushes.size)
        assertEquals(HiddenLock.enabled(second), service.lockPushes.last().lock)
        assertEquals(second, service.lock?.pin)
        assertTrue(HiddenPin.verify("1357", second))
    }

    @Test fun aLockNotTakenIsTakenAgainAndTheOldPinIsNeverSentOverIt() = runTest {
        val runner = runner()
        val auth = manager(runner)
        signIn(runner, auth)
        auth.setPin("2468")
        runCurrent()
        auth.reconcile()
        val bound = preferences.syncedLock.changes().first()
        val pushes = service.lockPushes.size

        now += 1_000
        val remote = service.set(HiddenLock.enabled(remoteHash), now)
        runner.syncNow()
        runCurrent()
        // Taking the account's lock fails, as a process that died before its write landed.
        store.failNextSet = preferences.pinLock.key()
        auth.reconcile()
        assertEquals(1, failures.size)
        assertEquals(bound, preferences.syncedLock.changes().first())
        assertTrue(HiddenPin.verify("2468", localHash()!!))

        // The next look takes it, and nothing of the old PIN goes.
        auth.reconcile()
        runCurrent()
        auth.reconcile()
        assertEquals(remoteHash, localHash())
        assertEquals(pushes, service.lockPushes.size)
        assertEquals(remote, service.lock)
        assertEquals("owner:${remote.seq}", preferences.syncedLock.changes().first())
    }

    @Test fun aRefusedLockGoesWhenThePinIsRemovedAndNothingIsSent() = runTest {
        val runner = runner()
        val auth = manager(runner)
        signIn(runner, auth)
        service.refuseLocks = true
        auth.setPin("2468")
        runCurrent()
        assertTrue(runner.hiddenLockView()?.pending?.rejection != null)

        auth.clearPin()
        runCurrent()
        // The account never had a lock: there is nothing to remove, and the refused one is gone.
        assertNull(runner.hiddenLockView()?.pending)
        assertEquals(1, service.lockPushes.size)
        assertNull(service.lock)
    }

    /** Signs in with a synced PIN, then lets another device's earlier lock reach the store unseen by the manager. */
    private suspend fun TestScope.unboundRemoteLock(runner: SyncRunner, auth: HiddenCategoriesAuthManager): HiddenLockRecord {
        signIn(runner, auth)
        auth.setPin("2468")
        runCurrent()
        auth.reconcile()
        now += 1_000
        val remote = service.set(HiddenLock.enabled(remoteHash), now)
        runner.syncNow()
        runCurrent()
        assertEquals(remote, runner.hiddenLockView()?.record)
        now += 1_000
        return remote
    }

    @Test fun aPinSetWhileAnEarlierLockWaitsUnseenIsSentAndKept() = runTest {
        val runner = runner()
        val auth = manager(runner)
        val remote = unboundRemoteLock(runner, auth)
        auth.unlock()

        auth.setPin("1357")
        val mine = localHash()!!
        assertTrue(HiddenPin.verify("1357", mine))
        assertEquals(HiddenLock.enabled(mine), runner.hiddenLockView()?.pending?.lock)
        assertTrue(runner.hiddenLockView()!!.pending!!.hlc > remote.hlc)
        assertTrue(auth.isUnlocked.value)

        runCurrent()
        auth.reconcile()
        assertEquals(mine, localHash())
        assertEquals(mine, service.lock?.pin)
        assertTrue(auth.isUnlocked.value)
        assertNull(runner.hiddenLockView()?.pending)
    }

    @Test fun aPinRemovedWhileAnEarlierLockWaitsUnseenStaysRemoved() = runTest {
        val runner = runner()
        val auth = manager(runner)
        unboundRemoteLock(runner, auth)

        auth.clearPin()
        assertEquals(HiddenLock.DISABLED, runner.hiddenLockView()?.pending?.lock)
        runCurrent()
        auth.reconcile()
        assertFalse(auth.hasPin.first())
        assertNull(localHash())
        assertEquals(false, service.lock?.enabled)
        assertEquals(HiddenLock.DISABLED, service.lockPushes.last().lock)
    }

    @Test fun aNewerLockStillWinsOverAPinSetHere() = runTest {
        val runner = runner()
        val auth = manager(runner)
        unboundRemoteLock(runner, auth)
        auth.setPin("1357")
        auth.unlock()
        // Another device sets a lock later still, before this one's arrives.
        val newer = service.set(HiddenLock.enabled(other), now + 60_000)
        runCurrent()
        auth.reconcile()
        assertEquals(newer, service.lock)
        assertEquals(other, localHash())
        assertFalse(auth.isUnlocked.value)
        assertNull(runner.hiddenLockView()?.pending)
    }

    @Test fun aPinQueuedWhoseSaveHereFailedIsWrittenHereNotOverwritten() = runTest {
        val runner = runner()
        val auth = manager(runner)
        unboundRemoteLock(runner, auth)
        store.failNextSet = preferences.pinLock.key()
        assertTrue(runCatching { auth.setPin("1357") }.isFailure)
        val queued = runner.hiddenLockView()?.pending?.lock?.pin!!
        assertTrue(HiddenPin.verify("2468", localHash()!!))

        auth.reconcile()
        assertEquals(queued, localHash())
        runCurrent()
        auth.reconcile()
        assertEquals(queued, service.lock?.pin)
        assertEquals(queued, localHash())
        assertTrue(auth.verifyPin("1357"))
    }

    @Test fun removingThePinTheAccountNeverHadSendsNothing() = runTest {
        val runner = runner()
        val auth = manager(runner)
        legacy("4321")
        signIn(runner, auth)
        auth.clearPin()
        runCurrent()
        auth.reconcile()
        assertTrue(service.lockPushes.isEmpty())
        assertNull(runner.hiddenLockView()?.pending)
        assertFalse(auth.hasPin.first())
    }

    @Test fun aPinSetBeforeTheFirstPullEndsWaitsForIt() = runTest {
        val runner = runner()
        val auth = manager(runner)
        install.sync { saveState(io.grimoire.reading.sync.SyncState("owner", "dev_a")) }
        auth.setPin("2468")
        assertNull(runner.hiddenLockView()?.pending)
        assertTrue(auth.hasPin.first())
    }

    @Test fun aPinWhoseSaveFailedButWasSentIsTakenFromTheAnswer() = runTest {
        val runner = runner()
        val auth = manager(runner)
        signIn(runner, auth)
        auth.setPin("2468")
        runCurrent()
        auth.reconcile()
        val pushes = service.lockPushes.size
        auth.unlock()

        store.failNextSet = preferences.pinLock.key()
        assertTrue(runCatching { auth.setPin("1357") }.isFailure)
        // The sync it asked for sends the new lock and stores the answer before anyone looks.
        runCurrent()
        assertNull(runner.hiddenLockView()?.pending)
        val sent = service.lock!!.pin!!
        assertTrue(HiddenPin.verify("1357", sent))
        assertTrue(HiddenPin.verify("2468", localHash()!!))

        auth.reconcile()
        runCurrent()
        assertEquals(sent, localHash())
        assertTrue(auth.isUnlocked.value)
        assertEquals(pushes + 1, service.lockPushes.size)
        assertEquals(sent, service.lock?.pin)
    }

    @Test fun aPinWhoseQueueFailedIsSavedAndSentNext() = runTest {
        val runner = runner()
        val sync = flaky(runner)
        val auth = manager(sync)
        signIn(runner, auth)
        sync.failQueues = 1
        auth.setPin("1357")
        assertEquals(1, failures.size)
        val mine = localHash()!!
        assertTrue(HiddenPin.verify("1357", mine))

        auth.reconcile()
        runCurrent()
        assertEquals(mine, service.lock?.pin)
        assertFalse(preferences.pinUnsent.changes().first())
    }

    @Test fun aChangeThatCouldNotBeQueuedIsNotUndoneByThisDevicesEarlierLock() = runTest {
        val runner = runner()
        val sync = flaky(runner)
        val auth = manager(sync)
        signIn(runner, auth)
        auth.setPin("2468")
        // Sent and answered, and not yet looked at here.
        runCurrent()
        val first = service.lock!!
        sync.failQueues = 2
        auth.setPin("1357")
        val mine = localHash()!!
        assertEquals(2, failures.size)
        assertTrue(preferences.pinUnsent.changes().first())

        auth.reconcile()
        runCurrent()
        auth.reconcile()
        assertEquals(mine, localHash())
        assertEquals(mine, service.lock?.pin)
        assertTrue(service.lock!!.seq > first.seq)
        assertFalse(preferences.pinUnsent.changes().first())
    }

    @Test fun anOldPinUnlockedAsAnotherDevicesLockArrivesIsCheckedAgainstThatLock() = runTest {
        legacy("4321")
        val runner = runner()
        val sync = flaky(runner)
        val auth = manager(sync)
        signIn(runner, auth)
        val start = sync.views
        // The lock lands between the check of the old PIN and its re-hash being saved.
        sync.beforeView = { n ->
            if (n == start + 2) install.sync { saveHiddenLock(HiddenLockRecord(true, remoteHash, 99, Hlc(now, 0, "dev_other"))) }
        }
        auth.unlock()
        assertFalse(auth.verifyPin("4321"))
        assertEquals(remoteHash, localHash())
        assertFalse(auth.isUnlocked.value)
        assertTrue(auth.verifyPin("1357"))
    }

    @Test fun anInvalidPinIsNeverSet() = runTest {
        val auth = manager(runner())
        for (pin in listOf("123", "123456789", "12a4")) {
            assertTrue(runCatching { auth.setPin(pin) }.isFailure)
        }
        assertFalse(auth.hasPin.first())
    }
}
