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
    /** Live custom repositories, present when extension sync is enabled or migrated on the account. */
    val repos: Long? = null,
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
    /** Devices the plan allows, distinct from the number registered in [usage]. */
    val entitledDevices: Long?,
    /** Plan identifier when reported by the service (e.g. `"free"` or a paid/trial plan). */
    val plan: String? = null,
    /** Billing status when reported by the service (e.g. `"trialing"`, `"active"`). */
    val billingStatus: String? = null,
    /** RFC 3339 UTC timestamp when the current billing or trial period ends, when reported. */
    val currentPeriodEnd: String? = null,
) {
    /** True when the account is on a non-free trial. */
    val isTrial: Boolean
        get() = billingStatus == "trialing" && !plan.equals("free", ignoreCase = true)

    /** RFC 3339 UTC timestamp when the trial ends, or null outside a non-free trial. */
    val trialEndsAt: String?
        get() = currentPeriodEnd?.takeIf { isTrial }

    // Keep the six-argument constructor and its Kotlin default-argument entry point for Desktop.
    constructor(
        status: AccountStatus,
        createdAt: String,
        usage: AccountUsage,
        bookLockerEnabled: Boolean? = null,
        bookBytes: Long? = null,
        bookStorageLimitBytes: Long? = null,
    ) : this(status, createdAt, usage, bookLockerEnabled, bookBytes, bookStorageLimitBytes, null)

    @Deprecated("Binary compatibility for existing clients", level = DeprecationLevel.HIDDEN)
    fun copy(
        status: AccountStatus = this.status,
        createdAt: String = this.createdAt,
        usage: AccountUsage = this.usage,
        bookLockerEnabled: Boolean? = this.bookLockerEnabled,
        bookBytes: Long? = this.bookBytes,
        bookStorageLimitBytes: Long? = this.bookStorageLimitBytes,
    ) = AccountSummary(
        status,
        createdAt,
        usage,
        bookLockerEnabled,
        bookBytes,
        bookStorageLimitBytes,
        entitledDevices,
        plan,
        billingStatus,
        currentPeriodEnd,
    )
}

/** What a device refusal tells us. Only a fresh account answer can explain it. */
enum class SyncPause {
    PLAN_ENDED, DEVICE, UNKNOWN;

    companion object {
        fun forQuota(code: String?, entitledDevices: Long? = null, bookStorageLimitBytes: Long? = null): SyncPause? =
            when (code) {
                "devices", "device_limit" -> when (entitledDevices) {
                    null -> UNKNOWN
                    0L -> PLAN_ENDED
                    else -> DEVICE
                }
                "book_storage" -> if (bookStorageLimitBytes == 0L) PLAN_ENDED else null
                else -> null
            }
    }
}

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

/** One page of live repositories and extensions returned by `GET /v1/extensions`. */
data class AccountExtensions(
    val repos: List<SyncRecord.Repo>,
    val sources: List<SyncRecord.Source>,
    /** Fails closed when absent or unknown so hidden-content gating never leaks. */
    val hasHiddenContent: Boolean = true,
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

    /** Lists live synced repositories and extensions (`GET /v1/extensions`), paginated by [nextToken]. */
    suspend fun listExtensions(nextToken: String? = null): AccountExtensions =
        throw UnsupportedOperationException("This remote does not list extensions")

    /** Removes a registered device. Idempotent. */
    suspend fun deleteDevice(deviceId: String)

    /** Requests deletion of the signed-in account. Idempotent. */
    suspend fun deleteAccount()

    companion object {
        const val DEFAULT_DEVICES_PAGE = 50
    }
}

/**
 * Only expose a completed account view. Any hidden page (including an unknown flag)
 * protects the whole result. A missing kind on one page does not end pagination.
 */
suspend fun AccountRemote.listAllExtensions(): AccountExtensions {
    val repos = mutableListOf<SyncRecord.Repo>()
    val sources = mutableListOf<SyncRecord.Source>()
    val seen = hashSetOf<String>()
    var hidden = false
    var token: String? = null
    do {
        val page = listExtensions(token)
        repos += page.repos
        sources += page.sources
        hidden = hidden || page.hasHiddenContent
        token = page.nextToken
        if (token != null && (token.isBlank() || !seen.add(token))) {
            throw SyncRemoteException(RemoteFailure.INVALID, "Extension listing did not advance")
        }
    } while (token != null)
    return AccountExtensions(repos, sources, hidden)
}
