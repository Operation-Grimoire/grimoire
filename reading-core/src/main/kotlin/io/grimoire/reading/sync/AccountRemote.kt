package io.grimoire.reading.sync

/** Lifecycle status of a sync account. */
enum class AccountStatus {
    ACTIVE,
    DELETING,

    /** A status reported by a newer version of the service. */
    UNKNOWN,
}

/** Counts of records currently held for a sync account. */
data class AccountUsage(
    val novels: Long,
    val chapterStates: Long,
    val categories: Long,
    val sources: Long,
    val devices: Long,
)

/** Summary returned by `GET /v1/account`. */
data class AccountSummary(
    val status: AccountStatus,
    /** RFC 3339 timestamp when the account was created. */
    val createdAt: String,
    val usage: AccountUsage,
    /** False, or null from a service before the Book Locker, when the deployment has no Book Locker storage. */
    val bookLockerEnabled: Boolean? = null,
    /** Bytes the account's Book Locker holds. */
    val bookBytes: Long? = null,
    /** The account's Book Locker limit, in bytes. */
    val bookStorageLimitBytes: Long? = null,
)

/** One registered device returned by `GET /v1/devices`. */
data class RegisteredDevice(
    val id: String,
    /** Device platform, or null if reported by a newer client this version does not know. */
    val platform: SyncDevice.Platform?,
    val appVersion: String,
    val displayName: String? = null,
    /** RFC 3339 timestamp when the device was registered. */
    val createdAt: String,
    /** RFC 3339 timestamp of the device's latest push, if any. */
    val lastPushAt: String? = null,
    /** RFC 3339 timestamp of the device's latest pull, if any. */
    val lastPullAt: String? = null,
)

/** One page of devices returned by `GET /v1/devices`. */
data class DeviceListPage(
    val devices: List<RegisteredDevice>,
    val nextToken: String? = null,
)

/**
 * Account and device management endpoints of the sync service. Reports every
 * failure as a [SyncRemoteException].
 */
interface AccountRemote {
    /** Reads the signed-in account's status, creation time, and record usage. */
    suspend fun getAccount(): AccountSummary

    /** Lists registered devices for the signed-in account, paginated by [nextToken]. */
    suspend fun listDevices(nextToken: String? = null, maxResults: Int = DEFAULT_DEVICES_PAGE): DeviceListPage

    /** Removes a registered device. Idempotent. */
    suspend fun deleteDevice(deviceId: String)

    /** Requests deletion of the signed-in account. Idempotent. */
    suspend fun deleteAccount()

    companion object {
        const val DEFAULT_DEVICES_PAGE = 50
    }
}
