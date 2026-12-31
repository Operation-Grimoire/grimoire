package io.grimoire.app.domain.auth

import android.util.Log
import io.grimoire.app.data.preferences.HiddenCategoriesPreferences
import io.grimoire.reading.sync.HiddenLock
import io.grimoire.reading.sync.HiddenLockRecord
import io.grimoire.reading.sync.HiddenPin
import io.grimoire.reading.sync.HiddenPinHash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Random
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext

/**
 * The hidden-categories PIN, and whether this session is unlocked.
 *
 * The PIN is kept as a PBKDF2 hash ([HiddenPin]) and synced with the account: one lock
 * for every device, the newest one set winning. Whether the session is unlocked, and
 * whether biometrics unlock it, stay on this device. Removing the PIN keeps hidden
 * categories hidden.
 *
 * Sync is level-triggered: [reconcile] compares the local PIN with what sync knows
 * (see [HiddenLockSync.view]) after every sync and every local change, so a change lost
 * to process death is still sent or taken the next time.
 * - A PIN set or removed here is queued at once, stamped above any lock sync holds,
 *   before it is saved here. While it is on its way nothing is taken; should its save
 *   here not have landed, the pending lock is written here. A lock the service refused
 *   and set aside is not on its way, and blocks nothing.
 * - Sync holds another device's lock, newer than the one the local PIN last agreed
 *   with: it is taken, unless this device's own lock is still on its way. A different
 *   one locks the session.
 * - Otherwise a local PIN that differs from sync's is this device's change, and is sent.
 *   With no lock in sync, a PIN is sent only once a pull of every record has ended
 *   without one, and no PIN is never sent: a device without a PIN pushes nothing.
 *
 * A PIN from before synced PINs (SHA-256) is re-hashed at its next unlock, then sent.
 */
@Singleton
class HiddenCategoriesAuthManager internal constructor(
    private val preferences: HiddenCategoriesPreferences,
    private val syncFor: () -> HiddenLockSync,
    private val work: CoroutineContext,
    private val random: Random,
    /** A failure to bring the PIN in line with sync; the next sync or change tries again. */
    private val report: (Exception) -> Unit,
) {
    @Inject
    constructor(
        preferences: HiddenCategoriesPreferences,
        sync: dagger.Lazy<HiddenLockSync>,
    ) : this(
        preferences, { sync.get() }, Dispatchers.Default, SecureRandom(),
        { Log.w(TAG, "Could not bring the hidden-categories PIN in line with sync", it) },
    )

    private val sync by lazy(syncFor)
    private val mutex = Mutex()

    private val _isUnlocked = MutableStateFlow(false)
    val isUnlocked: StateFlow<Boolean> = _isUnlocked.asStateFlow()

    val hasPin: Flow<Boolean> = combine(preferences.pinLock.changes(), preferences.pinHash.changes()) { lock, legacy ->
        decodeLock(lock) != null || legacy.isNotEmpty()
    }
    val biometricEnabled: Flow<Boolean> = preferences.biometricEnabled.changes()

    /** The PIN was changed or removed elsewhere since it was last entered or set here. */
    val pinChanged: Flow<Boolean> = preferences.pinChanged.changes()

    /** Sets a new PIN (4 to 8 ASCII digits) and sends it to the account's other devices. */
    suspend fun setPin(pin: String) {
        val hash = withContext(work) { HiddenPin.create(pin, random) }
        try {
            mutex.withLock {
                changeLocked(HiddenLock.enabled(hash)) { savePin(hash) }
                preferences.pinChanged.set(false)
            }
        } finally {
            // Also when the save here failed: what was queued goes all the same.
            sync.requestSync()
        }
    }

    /** Whether [pin] is the PIN. A PIN from before synced PINs is re-hashed when it is. */
    suspend fun verifyPin(pin: String): Boolean = matchesPin(pin).also { matches ->
        if (matches && preferences.pinChanged.changes().first()) preferences.pinChanged.set(false)
    }

    private suspend fun matchesPin(pin: String): Boolean {
        val legacy = when (val local = mutex.withLock { local() }) {
            is Local.Pbkdf2 -> return withContext(work) { HiddenPin.verify(pin, local.hash) }
            is Local.Legacy -> local
            Local.None -> return false
        }
        if (!withContext(work) { legacy.verify(pin) }) return false
        // A lock sync brought before this unlock wins over the old PIN.
        reconcile()
        val upgrade = HiddenPin.isValidPin(pin)
        val hash = if (upgrade) withContext(work) { HiddenPin.create(pin, random) } else null
        val (migrated, after) = mutex.withLock {
            // Still the PIN just checked: it is re-hashed, unless it cannot be a synced PIN.
            val migrated = hash != null && local() == legacy
            if (migrated) {
                savePin(checkNotNull(hash))
                reconcileLocked()
            }
            // Another device's lock may have come meanwhile: the PIN is checked against what is here now.
            migrated to local()
        }
        if (migrated) sync.requestSync()
        return when (after) {
            is Local.Pbkdf2 -> withContext(work) { HiddenPin.verify(pin, after.hash) }
            is Local.Legacy -> withContext(work) { after.verify(pin) }
            Local.None -> false
        }
    }

    /**
     * Removes the PIN here and on the account's other devices. Hidden categories stay
     * hidden: they show again once a new PIN unlocks them.
     */
    suspend fun clearPin() {
        try {
            mutex.withLock {
                lock()
                changeLocked(HiddenLock.DISABLED) {
                    preferences.pinLock.set("")
                    clearLegacy()
                    preferences.biometricEnabled.set(false)
                }
                preferences.pinChanged.set(false)
            }
        } finally {
            sync.requestSync()
        }
    }

    suspend fun setBiometricEnabled(enabled: Boolean) {
        preferences.biometricEnabled.set(enabled)
    }

    // Installed once for the life of the process. Disable snapshots before any
    // collector can see an unlock. Only request a public frame after publishing a lock.
    private var sessionChanged: (Boolean) -> Unit = {}

    @Synchronized internal fun observeSession(observer: (Boolean) -> Unit) {
        sessionChanged = observer
        observer(isUnlocked.value)
    }

    @Synchronized fun unlock() {
        if (isUnlocked.value) return
        sessionChanged(true)
        _isUnlocked.value = true
    }

    @Synchronized fun lock() {
        if (!isUnlocked.value) return
        _isUnlocked.value = false
        sessionChanged(false)
    }

    /** Runs [reconcile] now and after every sync, for as long as the caller's scope runs. */
    suspend fun followSync() {
        sync.synced.onStart { emit(Unit) }.collect { reconcile() }
    }

    /** Brings the local PIN and sync's lock in line; see the class. */
    suspend fun reconcile() {
        mutex.withLock { reconcileLocked() }
    }

    /**
     * The person set [lock] here. It is queued first, stamped now: above any lock sync holds,
     * so a lock another device set earlier, stored but not yet taken here, cannot replace it.
     * Then [write] saves it here. Should the process die or [write] fail in between, the
     * pending lock is the newer choice and [reconcileLocked] writes it here.
     *
     * Should queueing fail, [HiddenCategoriesPreferences.pinUnsent] keeps the change the
     * newest until a reconcile queues it.
     *
     * Not queued when there is nothing to tell: sync is off, the account has no lock and
     * none is on its way (a removal), or the first pull has not ended (a PIN, which then
     * waits for that pull as at sign-in).
     */
    private suspend fun changeLocked(lock: HiddenLock, write: suspend () -> Unit) {
        var failed = false
        val queued = try {
            val view = sync.view()
            val active = view?.pending?.takeIf { it.rejection == null }
            val record = view?.record
            val send = when {
                view == null -> false
                active != null -> true
                record != null -> !(record.enabled == lock.enabled && record.pin == lock.pin)
                !lock.enabled -> false
                else -> !view.fullResync
            }
            send && sync.queue(lock)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            report(failure)
            failed = true
            false
        }
        write()
        // Saved after the PIN: the next reconcile queues it before it takes anything sync holds.
        if (failed) preferences.pinUnsent.set(true)
        // Binds the account's lock when it is this one, drops a refused lock it replaces, and
        // queues the change again when it could not be queued.
        if (!queued) reconcileLocked()
    }

    private suspend fun reconcileLocked() {
        try {
            val view = sync.view()
            if (view == null) {
                // Not syncing: the next account starts from its own lock.
                if (preferences.syncedLock.changes().first().isNotEmpty()) preferences.syncedLock.set("")
                if (preferences.pinUnsent.changes().first()) preferences.pinUnsent.set(false)
                return
            }
            if (preferences.pinUnsent.changes().first()) {
                // A change here that could not be queued: newer than anything sync holds.
                val unsent = local().lock
                if (unsent != null && sync.queue(unsent)) sync.requestSync()
                preferences.pinUnsent.set(false)
                return
            }
            val local = local()
            val mine = local.lock
            // A lock the service refused and set aside is not on its way: it decides nothing.
            val active = view.pending?.takeIf { it.rejection == null }
            val setAside = view.pending?.takeIf { it.rejection != null }
            if (active != null) {
                // This device's lock is on its way: the service's answer says whose won. It is
                // queued before it is written here, so a PIN here that differs is the older one,
                // left by a write that never landed.
                if (mine != active.lock) adopt(active.lock)
                return
            }
            val record = view.record
            val agreed = binding()?.takeIf { it.first == view.account }?.second ?: 0L
            if (record != null && record.seq > agreed) {
                val binding = "${view.account}:${record.seq}"
                // This device's own lock, answered: the PIN here may have changed since, and is sent below.
                if (record.hlc.deviceId == view.deviceId) {
                    // This device's own lock, sent before its save here landed: it is the newer
                    // choice, and is written here before the binding says the PIN agrees. Every
                    // change here is queued before it is saved, so a PIN that differs is the older.
                    if (!local.matches(record)) adopt(record)
                    preferences.syncedLock.set(binding)
                    if (setAside != null && setAside.lock != record.lock) sync.discardSetAside()
                    return
                } else {
                    // The PIN is taken before the binding says it agrees: should taking it fail or
                    // the process die between, the next reconcile takes it again rather than
                    // sending the old PIN here over the account's newer lock.
                    if (!local.matches(record)) {
                        // Before the PIN is taken: a process that dies between still says so.
                        if (local != Local.None) preferences.pinChanged.set(true)
                        adopt(record)
                        lock()
                    }
                    preferences.syncedLock.set(binding)
                    // What this device set and the service refused is older than what it now holds.
                    if (setAside != null) sync.discardSetAside()
                    return
                }
            }
            val wanted = when {
                record == null -> (local as? Local.Pbkdf2)?.takeIf { !view.fullResync }?.let { HiddenLock.enabled(it.hash) }
                local.matches(record) -> null
                local is Local.Pbkdf2 -> HiddenLock.enabled(local.hash)
                local is Local.None -> HiddenLock.DISABLED
                // An old PIN goes once it is re-hashed, at its next unlock.
                else -> null
            }
            when {
                // Refused once already: it waits for a retry, not for the same lock again.
                wanted != null && wanted == setAside?.lock -> Unit
                wanted != null -> if (sync.queue(wanted)) sync.requestSync()
                setAside != null && setAside.lock != mine -> sync.discardSetAside()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // The PIN on this device keeps working.
            report(failure)
        }
    }

    private suspend fun adopt(record: HiddenLockRecord) = adopt(record.lock)

    private suspend fun adopt(lock: HiddenLock) {
        preferences.pinLock.set(lock.pin?.let(::encodeLock).orEmpty())
        clearLegacy()
    }

    private suspend fun savePin(hash: HiddenPinHash) {
        preferences.pinLock.set(encodeLock(hash))
        clearLegacy()
    }

    private suspend fun clearLegacy() {
        preferences.pinHash.set("")
        preferences.pinSalt.set("")
    }

    private suspend fun binding(): Pair<String, Long>? {
        val text = preferences.syncedLock.changes().first()
        val at = text.lastIndexOf(':').takeIf { it > 0 } ?: return null
        return text.substring(0, at) to (text.substring(at + 1).toLongOrNull() ?: return null)
    }

    private suspend fun local(): Local {
        decodeLock(preferences.pinLock.changes().first())?.let { return Local.Pbkdf2(it) }
        val hash = preferences.pinHash.changes().first()
        val salt = preferences.pinSalt.changes().first()
        return if (hash.isNotEmpty() && salt.isNotEmpty()) Local.Legacy(salt, hash) else Local.None
    }

    private sealed interface Local {
        fun matches(record: HiddenLockRecord): Boolean

        /** This PIN as the account's lock; null for an old one, which cannot be sent. */
        val lock: HiddenLock?

        data object None : Local {
            override val lock get() = HiddenLock.DISABLED
            override fun matches(record: HiddenLockRecord) = !record.enabled
        }

        data class Pbkdf2(val hash: HiddenPinHash) : Local {
            override val lock get() = HiddenLock.enabled(hash)

            override fun matches(record: HiddenLockRecord) = record.enabled && record.pin == hash
        }

        /** Hex SHA-256 of the salt's text and the PIN. */
        data class Legacy(val salt: String, val hash: String) : Local {
            override val lock: HiddenLock? get() = null

            override fun matches(record: HiddenLockRecord) = false

            fun verify(pin: String): Boolean {
                val digest = MessageDigest.getInstance("SHA-256")
                digest.update(salt.toByteArray(Charsets.UTF_8))
                digest.update(pin.toByteArray(Charsets.UTF_8))
                val hex = digest.digest().joinToString("") { "%02x".format(it) }
                return MessageDigest.isEqual(hex.toByteArray(Charsets.UTF_8), hash.toByteArray(Charsets.UTF_8))
            }
        }
    }

    internal companion object {
        private const val TAG = "HiddenCategories"

        fun encodeLock(hash: HiddenPinHash): String = "${hash.algorithm}:${hash.iterations}:${hash.salt}:${hash.verifier}"

        /** Null for none, and for anything this version cannot check a PIN against. */
        fun decodeLock(text: String): HiddenPinHash? {
            val parts = text.split(':').takeIf { it.size == 4 } ?: return null
            return HiddenPinHash(parts[0], parts[1].toIntOrNull() ?: return null, parts[2], parts[3]).takeIf { it.isValid }
        }
    }
}
