package io.grimoire.reading.sync

/**
 * Whether the account's hidden categories are locked behind a PIN, and the PIN's hash.
 * One value for the whole account: the newest stamp wins it whole. [pin] is there
 * exactly when [enabled] is.
 *
 * Which categories are hidden is synced with each category. Whether a device is
 * unlocked, and whether it unlocks with biometrics, stay on the device.
 */
data class HiddenLock(val enabled: Boolean, val pin: HiddenPinHash? = null) {
    /** What the service takes: a valid [pin] with [enabled], and none without. Anything else costs a whole push. */
    val isValid: Boolean get() = if (enabled) pin?.isValid == true else pin == null

    companion object {
        /** Locked behind [pin]. */
        fun enabled(pin: HiddenPinHash) = HiddenLock(true, pin)

        /** No PIN. Sent only when someone removes theirs. */
        val DISABLED = HiddenLock(false)
    }
}

/** The account's [HiddenLock] as the service holds it. */
data class HiddenLockRecord(
    val enabled: Boolean,
    val pin: HiddenPinHash? = null,
    /** Its place in the account's change sequence. */
    val seq: Long,
    /** The stamp of the lock that won. */
    val hlc: Hlc,
) {
    val lock: HiddenLock get() = HiddenLock(enabled, pin)
}

/** A [HiddenLock] with the stamp it was set at. */
data class StampedHiddenLock(val lock: HiddenLock, val hlc: Hlc)

/** What the service did with the lock in a push. */
sealed interface HiddenLockResult {
    /** [record] is the lock after this push, whichever stamp won: with [EditResult.Outcome.SUPERSEDED], a newer one. */
    data class Accepted(val outcome: EditResult.Outcome, val record: HiddenLockRecord) : HiddenLockResult

    /** Nothing was written. [serverTime] comes with [Rejection.CLOCK_AHEAD]. */
    data class Rejected(val reason: Rejection, val serverTime: Long? = null) : HiddenLockResult
}

/**
 * The lock this device set and the service has not answered yet: at most one. A newer
 * one takes its place. It goes in a push of its own, with [batch] saved as its token
 * until the answer is known.
 */
data class PendingHiddenLock(
    val lock: HiddenLock,
    val hlc: Hlc,
    /** As [QueuedEdit.notBefore]: the bound a re-stamp starts from. */
    val notBefore: Hlc?,
    val batch: String? = null,
    /** Set when the service refused it. It stays, and is not sent again until [SyncEngine.retryRejected]. */
    val rejection: Rejection? = null,
)

/** What sync knows of the account's lock on this device. Null fields: none yet. */
data class HiddenLockView(
    /** The account this sync state belongs to. */
    val account: String,
    /** This device's id: a [record] stamped by it is this device's own lock. */
    val deviceId: String,
    /** The lock as the service last returned it. */
    val record: HiddenLockRecord?,
    /** This device's own lock, until the service answers it. */
    val pending: PendingHiddenLock?,
    /** False once a pull of every record has ended: [record] is then all the service had. */
    val fullResync: Boolean,
)

/**
 * Stamps [lock] and makes it the device's pending lock, in place of any before it. Call
 * it in the transaction that makes the local change. Returns null, and keeps nothing,
 * when sync is not set up on this device. Throws [IllegalArgumentException] for a lock
 * the service would refuse: one of those costs the whole push it goes in.
 */
suspend fun SyncTransaction.queueHiddenLock(
    lock: HiddenLock,
    clock: SyncClock,
    anchor: MonotonicAnchor? = null,
): PendingHiddenLock? {
    require(lock.isValid) { "Not a lock the service takes" }
    val state = state() ?: return null
    val stamp = Hlc.stamp(
        state.time(clock.wallMillis(), clock.monotonicMillis(), clock.generation(), anchor),
        state.deviceId, state.floor, state.lastQueued, hiddenLock()?.hlc, pendingHiddenLock()?.hlc,
    )
    saveState(state.copy(lastQueued = stamp))
    val pending = PendingHiddenLock(lock, stamp, Hlc.newest(state.serverTime?.let { Hlc(it, 0, "") }, state.floor))
    savePendingHiddenLock(pending)
    return pending
}

/** What sync knows of the lock, or null when sync is not set up on this device. */
suspend fun SyncTransaction.hiddenLockView(): HiddenLockView? {
    val state = state() ?: return null
    return HiddenLockView(state.account, state.deviceId, hiddenLock(), pendingHiddenLock(), state.fullResync)
}
