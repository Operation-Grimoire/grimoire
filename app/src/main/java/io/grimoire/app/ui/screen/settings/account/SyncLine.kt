package io.grimoire.app.ui.screen.settings.account

import androidx.annotation.StringRes
import io.grimoire.app.R
import io.grimoire.app.data.sync.SyncStatus
import io.grimoire.reading.sync.RemoteFailure

/** The sync status as one line of the account screen. Times are epoch milliseconds. */
internal sealed interface SyncLine {
    data object Off : SyncLine
    data object Syncing : SyncLine
    data class Rejected(val count: Int) : SyncLine
    data class Synced(val at: Long) : SyncLine

    /** Retry at [next] after an outage, a requested wait or a push still in progress. */
    data class Retrying(val next: Long) : SyncLine

    /** The service refused the sign-in. Sync waits for "Sync now" or a new sign-in. */
    data object NotAccepted : SyncLine

    /** The account is still being made at the service. */
    data object NotProvisioned : SyncLine

    /** The account is being deleted. */
    data object Deleting : SyncLine

    /** The service takes no sync for this account, for another reason. */
    data object AccountUnavailable : SyncLine

    /** The account is at a limit ([code] names it when the service did). */
    data class Quota(val code: String?, val next: Long?) : SyncLine {
        val isDeviceLimit: Boolean get() = code == "device_limit" || code == "devices"
        val isBookStorageLimit: Boolean get() = code == "book_storage"
    }

    /** Anything else, also a failure on the device: again at [next], or on "Sync now" when null. */
    data class Failed(val next: Long?) : SyncLine

    /** Whether the line reads as a problem the person may act on. */
    val isProblem: Boolean
        get() = when (this) {
            Off, Syncing, is Synced, is Retrying -> false
            else -> true
        }

    /** Whether the status should offer a direct Manage account CTA to resolve a plan limit. */
    val showManageAccount: Boolean get() = this is Quota
}

internal fun syncLineOf(status: SyncStatus): SyncLine = when (status) {
    SyncStatus.Off -> SyncLine.Off
    SyncStatus.Syncing -> SyncLine.Syncing
    is SyncStatus.Synced -> if (status.rejected > 0) {
        SyncLine.Rejected(status.rejected)
    } else {
        SyncLine.Synced(status.at)
    }
    is SyncStatus.Failed -> when (status.failure) {
        RemoteFailure.UNAVAILABLE, RemoteFailure.REQUEST_IN_FLIGHT ->
            status.next?.let { SyncLine.Retrying(it) } ?: SyncLine.Failed(null)
        RemoteFailure.SIGNED_OUT -> SyncLine.NotAccepted
        RemoteFailure.ACCOUNT_NOT_PROVISIONED -> SyncLine.NotProvisioned
        RemoteFailure.ACCOUNT_DELETING -> SyncLine.Deleting
        RemoteFailure.ACCOUNT_UNAVAILABLE -> SyncLine.AccountUnavailable
        RemoteFailure.QUOTA_EXCEEDED -> SyncLine.Quota(status.quotaCode?.takeIf { it.isNotBlank() }, status.next)
        else -> SyncLine.Failed(status.next)
    }
}

/** The name of the limit the service calls [code], or null for one this version does not know. */
@StringRes
internal fun quotaName(code: String): Int? = when (code) {
    "novels" -> R.string.sync_quota_novels
    "chapter_states" -> R.string.sync_quota_chapter_states
    "categories" -> R.string.sync_quota_categories
    "sources" -> R.string.sync_quota_sources
    "devices", "device_limit" -> R.string.sync_quota_devices
    "book_storage" -> R.string.sync_quota_book_storage
    else -> null
}
