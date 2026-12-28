package io.grimoire.app.ui.screen.settings.account

import io.grimoire.app.auth.account.AccountSyncState
import androidx.annotation.StringRes
import io.grimoire.app.R
import io.grimoire.reading.sync.SyncPause
import io.grimoire.app.data.sync.SyncStatus
import io.grimoire.reading.sync.RemoteFailure

/** The sync status as one line of the account screen. Times are epoch milliseconds. */
internal sealed interface SyncLine {
    data object Off : SyncLine
    data object Syncing : SyncLine

    /** Waiting for a usable network connection; sync runs as soon as one returns. */
    data object Offline : SyncLine
    data class Rejected(val count: Int) : SyncLine
    data class Synced(val at: Long) : SyncLine

    /** Changes wait to be sent, and are tried again at [next] (when scheduled). */
    data class Waiting(val next: Long?) : SyncLine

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
    data class Quota(val code: String?, val next: Long?, val pause: SyncPause? = SyncPause.forQuota(code)) : SyncLine {
        @get:StringRes val headline: Int get() = pause?.headline ?: quotaHeadline(code)
        @get:StringRes val detail: Int? get() = when {
            pause != null -> pause.detail
            code == "book_storage" -> R.string.sync_status_book_storage_limit_body
            else -> R.string.sync_status_quota_body
        }
    }

    /** Anything else, also a failure on the device: again at [next], or on "Sync now" when null. */
    data class Failed(val next: Long?) : SyncLine

    /** Whether the line reads as a problem the person may act on. */
    val isProblem: Boolean
        get() = when (this) {
            Off, Syncing, Offline, is Synced, is Waiting, is Retrying -> false
            else -> true
        }

    /** Whether the status should offer a direct Manage account CTA to resolve a plan limit. */
    val showManageAccount: Boolean get() = this is Quota
}

internal fun syncLineOf(status: SyncStatus): SyncLine = when (status) {
    SyncStatus.Off -> SyncLine.Off
    SyncStatus.Syncing -> SyncLine.Syncing
    is SyncStatus.Offline -> SyncLine.Offline
    is SyncStatus.Synced -> when {
        status.sendsAt != null -> SyncLine.Waiting(status.sendsAt)
        status.report.unsent -> SyncLine.Waiting(status.next)
        status.rejected > 0 -> SyncLine.Rejected(status.rejected)
        else -> SyncLine.Synced(status.at)
    }
    is SyncStatus.Failed -> when (status.failure) {
        RemoteFailure.UNAVAILABLE, RemoteFailure.REQUEST_IN_FLIGHT ->
            status.next?.let { SyncLine.Retrying(it) } ?: SyncLine.Failed(null)
        RemoteFailure.SIGNED_OUT -> SyncLine.NotAccepted
        RemoteFailure.ACCOUNT_NOT_PROVISIONED -> SyncLine.NotProvisioned
        RemoteFailure.ACCOUNT_DELETING -> SyncLine.Deleting
        RemoteFailure.ACCOUNT_UNAVAILABLE -> SyncLine.AccountUnavailable
        RemoteFailure.QUOTA_EXCEEDED -> SyncLine.Quota(
            status.quotaCode?.takeIf { it.isNotBlank() }, status.next,
            status.pause ?: SyncPause.forQuota(status.quotaCode),
        )
        else -> SyncLine.Failed(status.next)
    }
}

@get:StringRes
internal val SyncPause.headline: Int get() = when (this) {
    SyncPause.DEVICE -> R.string.sync_status_device_off
    SyncPause.PLAN_ENDED, SyncPause.UNKNOWN -> R.string.sync_status_paused
}

@get:StringRes
internal val SyncPause.detail: Int? get() = when (this) {
    SyncPause.DEVICE -> R.string.sync_status_device_off_body
    SyncPause.PLAN_ENDED -> R.string.sync_status_paused_body
    SyncPause.UNKNOWN -> null
}

/** The headline for the limit the service calls [code]. One this version does not know gets the general one. */
@StringRes
internal fun quotaHeadline(code: String?): Int = when (code) {
    "novels" -> R.string.sync_quota_novels
    "chapter_states" -> R.string.sync_quota_chapter_states
    "categories" -> R.string.sync_quota_categories
    "sources" -> R.string.sync_quota_sources
    "devices", "device_limit" -> R.string.sync_status_paused
    "book_storage" -> R.string.sync_status_book_storage_limit
    else -> R.string.sync_status_quota
}

/** More links directly to the account only while the signed-in reader can resolve a pause. */
@StringRes
internal fun pauseHeadline(state: AccountSyncState): Int? {
    if (state.mode() != AccountScreenMode.SIGNED_IN || state.libraryChoice || state.signOutPending) return null
    return (state.sync as? SyncStatus.Failed)?.pause?.headline
}

/** What the account row of the settings menu says about the account. */
internal enum class AccountRowLine {
    /** The saved session is still being read. */
    LOADING,
    SIGNED_OUT,
    SIGNED_IN,
    EXPIRED,
    RESTORE_FAILED,

    /** Sync waits for the person to say whether this library goes to the account. */
    LIBRARY_CHOICE,
    LIMIT,

    /** Some edits were refused; the rest synced. */
    REJECTED,
    SYNC_FAILED,
}

internal fun accountRowLine(state: AccountSyncState): AccountRowLine = when (state.mode()) {
    AccountScreenMode.LOADING -> AccountRowLine.LOADING
    AccountScreenMode.RESTORE_FAILED -> AccountRowLine.RESTORE_FAILED
    AccountScreenMode.SIGNED_OUT -> AccountRowLine.SIGNED_OUT
    AccountScreenMode.EXPIRED -> AccountRowLine.EXPIRED
    AccountScreenMode.SIGNED_IN -> when {
        state.libraryChoice -> AccountRowLine.LIBRARY_CHOICE
        else -> when (val line = syncLineOf(state.sync)) {
            is SyncLine.Quota -> AccountRowLine.LIMIT
            is SyncLine.Rejected -> AccountRowLine.REJECTED
            // The account is still being made, which needs no action.
            SyncLine.NotProvisioned -> AccountRowLine.SIGNED_IN
            else -> if (line.isProblem) AccountRowLine.SYNC_FAILED else AccountRowLine.SIGNED_IN
        }
    }
}
