package io.grimoire.reading.sync

/** What a device tells the service about itself. */
data class SyncDevice(val platform: Platform, val appVersion: String, val displayName: String? = null) {
    enum class Platform { ANDROID, DESKTOP_WINDOWS, DESKTOP_MACOS, DESKTOP_LINUX }
}

/** An edit with the stamp it was made at. */
data class StampedEdit(val edit: SyncEdit, val hlc: Hlc)

/**
 * One result per edit, in the order sent. [serverTime] is epoch milliseconds.
 * [hiddenLock] answers the lock of the push, and is there exactly when one was sent.
 * [cursor] is returned when the push's cursor was at the head and all records are in the answer.
 * [chapterMarks] answers a whole-list mark, and is present exactly when the service understood it.
 * [features] lists the optional sync features the service currently advertises.
 */
data class PushResponse(
    val results: List<EditResult>,
    val serverTime: Long,
    val hiddenLock: HiddenLockResult? = null,
    val cursor: String? = null,
    val chapterMarks: ChapterMarksResult? = null,
    val features: SyncFeatures = SyncFeatures(),
)

/**
 * Changes after a cursor, oldest first. Ask again with [cursor] until [upToDate]. The
 * cursor moves past changes of the lock too, so [changes] may be empty while it moves.
 * [hiddenLock] is the account's lock when it changed after the cursor asked from.
 * [blocks] holds compact chapter-state blocks when the pull asked with `blocks = true`.
 * [features] lists the optional sync features the service currently advertises.
 */
data class PullResponse(
    val changes: List<SyncRecord>,
    val cursor: String,
    val upToDate: Boolean,
    val serverTime: Long,
    val hiddenLock: HiddenLockRecord? = null,
    val blocks: List<ChapterBlock> = emptyList(),
    val features: SyncFeatures = SyncFeatures(),
)

enum class RemoteFailure {
    /** The cursor is too old to continue from. Pull again from the start. */
    CURSOR_EXPIRED,

    /** A push with the same token is still being processed. */
    REQUEST_IN_FLIGHT,

    /** The token was used before with a different request. */
    TOKEN_MISMATCH,

    /** The service does not know this device, or it was removed. */
    DEVICE_NOT_REGISTERED,

    /** No session, or one the service refused. */
    SIGNED_OUT,

    /** The signed-in identity has not been provisioned for sync yet. */
    ACCOUNT_NOT_PROVISIONED,

    /** The account is being deleted and cannot accept sync requests. */
    ACCOUNT_DELETING,

    /** The account is unavailable for another reason. */
    ACCOUNT_UNAVAILABLE,

    /** The account is at a limit. */
    QUOTA_EXCEEDED,

    /** The network or the service failed; trying again later may work. */
    UNAVAILABLE,

    /** The service refused the request as invalid; sending it again fails the same way. */
    INVALID,
}

class SyncRemoteException(
    val failure: RemoteFailure,
    message: String? = null,
    cause: Throwable? = null,
    /**
     * With [RemoteFailure.INVALID] for a push: the edits the service named as the ones
     * it could not read, each by its place in the push, counted from 0. Empty when it
     * named none.
     */
    val unreadable: List<Int> = emptyList(),
    /**
     * With [RemoteFailure.UNAVAILABLE] from throttling (HTTP 429): how many seconds the
     * service asked this device to wait before trying again, if given.
     */
    val retryAfterSeconds: Long? = null,
    /**
     * With [RemoteFailure.QUOTA_EXCEEDED] (HTTP 402): which limit the account reached
     * (for example `novels`, `chapter_states`, `categories`, `sources`, `devices`,
     * `device_limit`, `book_storage`), if given via `quotaCode` or `reason`.
     */
    val quotaCode: String? = null,
    /**
     * With [RemoteFailure.UNAVAILABLE]: the service itself turned the request away at a
     * rate limit, and applied nothing of it. That is an answer, so a push that failed
     * this way does not wait for one. Not set for a refusal by something between here
     * and the service, which says nothing of an earlier try.
     */
    val throttled: Boolean = false,
) : Exception(message ?: failure.name, cause) {
    /** Explanation of this refusal only. Do not persist it across syncs. */
    var pause: SyncPause? = SyncPause.forQuota(quotaCode)
        internal set

    /** Includes settled file answers even when a later push or pull failed. */
    var report: SyncReport? = null
        internal set
}

/**
 * The sync service as the engine uses it. An implementation maps these calls to the
 * service's client and reports every failure as a [SyncRemoteException]. It keeps no
 * state and retries nothing: the engine decides what to send again.
 */
interface SyncRemote {
    /** Registers the device, or updates its details. Safe to repeat. */
    suspend fun register(deviceId: String, device: SyncDevice)

    /**
     * Sends up to [SyncEngine.MAX_BATCH] edits. Sending the same [clientToken] and
     * edits again returns the first response, so a retry cannot apply an edit twice.
     */
    suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse

    /**
     * As the other [push], with the account's hidden-categories lock. [edits] may be
     * empty when [hiddenLock] is there. A remote that does not send locks takes only a
     * null one.
     */
    suspend fun push(
        deviceId: String,
        clientToken: String,
        edits: List<StampedEdit>,
        hiddenLock: StampedHiddenLock?,
    ): PushResponse {
        if (hiddenLock != null) throw UnsupportedOperationException("This remote does not send a hidden-categories lock")
        return push(deviceId, clientToken, edits)
    }

    /**
     * As the other [push], with an optional push [cursor] and whole-list [chapterMarks].
     * A push with [chapterMarks] carries empty [edits] and a null [hiddenLock].
     */
    suspend fun push(
        deviceId: String,
        clientToken: String,
        edits: List<StampedEdit>,
        hiddenLock: StampedHiddenLock?,
        cursor: String?,
        chapterMarks: ChapterMarks?,
    ): PushResponse {
        if (chapterMarks != null) {
            throw UnsupportedOperationException("This remote does not send chapterMarks")
        }
        return if (hiddenLock != null) push(deviceId, clientToken, edits, hiddenLock)
        else push(deviceId, clientToken, edits)
    }

    /** A null [cursor] asks for every record. */
    suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse

    /** As the other [pull], asking for compact chapter blocks when [blocks] is true. */
    suspend fun pull(deviceId: String, cursor: String?, limit: Int, blocks: Boolean): PullResponse =
        pull(deviceId, cursor, limit)
}
