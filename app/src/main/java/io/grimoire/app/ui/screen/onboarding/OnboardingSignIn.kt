package io.grimoire.app.ui.screen.onboarding

import android.text.BidiFormatter
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.auth.account.AccountConfig
import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountProblem
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.data.sync.NetworkState
import io.grimoire.app.ui.screen.settings.account.AccountScreenMode
import io.grimoire.app.ui.screen.settings.account.SyncLine
import io.grimoire.app.ui.screen.settings.account.mode
import io.grimoire.app.ui.screen.settings.account.quotaHeadline
import io.grimoire.app.ui.screen.settings.account.syncLineOf
import io.grimoire.ui.icon.AccountCircle
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.CheckCircle
import io.grimoire.ui.icon.ErrorOutline
import io.grimoire.ui.icon.Info
import io.grimoire.ui.icon.Restore
import io.grimoire.ui.icon.Schedule
import io.grimoire.ui.icon.Sync
import io.grimoire.ui.icon.WarningAmber
import java.text.DateFormat
import java.util.Date

/** Why sign-in on the welcome step did not finish. */
internal enum class OnboardingSignInFailure {
    CANCELLED,
    OFFLINE,
    EXPIRED,
    RESTORE_FAILED,
    NO_BROWSER,
    NETWORK,
    INVALID_REQUEST,
    INVALID_GRANT,
    ACCESS_DENIED,
    RATE_LIMITED,
    UNAVAILABLE,
    STORAGE,
    CLEAR_FAILED,
    SIGN_IN_FAILED,
}

/** What the Grimoire Cloud section on the welcome step shows. */
internal sealed interface OnboardingSignInState {
    /** Reading the saved session at startup. */
    data object Loading : OnboardingSignInState

    /** Signed out: offers Sign in at equal weight with Restore backup. */
    data object Idle : OnboardingSignInState

    /** Browser sign-in is open and waiting for the redirect. */
    data object SigningIn : OnboardingSignInState

    /** Cancelled, offline, expired, unreadable saved session, or failed exchange. */
    data class Failed(val reason: OnboardingSignInFailure) : OnboardingSignInState

    /** Signed in, but this device's library was previously synced with another account. */
    data class LibraryChoice(val account: AccountInfo) : OnboardingSignInState

    /** Signed in with live sync status. Setup can be finished while sync runs. */
    data class SignedIn(
        val account: AccountInfo,
        val syncLine: SyncLine,
        val syncProblem: AccountProblem? = null,
        val signOutPending: Boolean = false,
    ) : OnboardingSignInState
}

/** Pure projection from account sync + network state to the welcome step's sign-in section. */
internal fun onboardingSignInState(
    account: AccountSyncState,
    network: NetworkState,
    offlineAttempted: Boolean,
): OnboardingSignInState {
    if (account.signingIn) return OnboardingSignInState.SigningIn
    return when (account.mode()) {
        AccountScreenMode.LOADING -> OnboardingSignInState.Loading
        AccountScreenMode.RESTORE_FAILED -> OnboardingSignInState.Failed(OnboardingSignInFailure.RESTORE_FAILED)
        AccountScreenMode.EXPIRED -> when {
            offlineAttempted && network == NetworkState.OFFLINE ->
                OnboardingSignInState.Failed(OnboardingSignInFailure.OFFLINE)
            account.problem != null && account.problem != AccountProblem.CANCELLED ->
                OnboardingSignInState.Failed(account.problem.toOnboardingFailure())
            account.signInCancelled -> OnboardingSignInState.Failed(OnboardingSignInFailure.CANCELLED)
            else -> OnboardingSignInState.Failed(OnboardingSignInFailure.EXPIRED)
        }
        AccountScreenMode.SIGNED_OUT -> when {
            offlineAttempted && network == NetworkState.OFFLINE ->
                OnboardingSignInState.Failed(OnboardingSignInFailure.OFFLINE)
            account.problem != null && account.problem != AccountProblem.CANCELLED ->
                OnboardingSignInState.Failed(account.problem.toOnboardingFailure())
            account.signInCancelled -> OnboardingSignInState.Failed(OnboardingSignInFailure.CANCELLED)
            else -> OnboardingSignInState.Idle
        }
        AccountScreenMode.SIGNED_IN -> {
            val info = (account.account as AccountState.SignedIn).account
            if (account.libraryChoice) {
                OnboardingSignInState.LibraryChoice(info)
            } else {
                OnboardingSignInState.SignedIn(
                    account = info,
                    syncLine = syncLineOf(account.sync),
                    syncProblem = account.problem,
                    signOutPending = account.signOutPending,
                )
            }
        }
    }
}

internal fun AccountProblem.toOnboardingFailure(): OnboardingSignInFailure = when (this) {
    AccountProblem.CANCELLED -> OnboardingSignInFailure.CANCELLED
    AccountProblem.NO_BROWSER -> OnboardingSignInFailure.NO_BROWSER
    AccountProblem.RESTORE_FAILED -> OnboardingSignInFailure.RESTORE_FAILED
    AccountProblem.CLEAR_FAILED -> OnboardingSignInFailure.CLEAR_FAILED
    AccountProblem.INVALID_REQUEST -> OnboardingSignInFailure.INVALID_REQUEST
    AccountProblem.INVALID_GRANT -> OnboardingSignInFailure.INVALID_GRANT
    AccountProblem.ACCESS_DENIED -> OnboardingSignInFailure.ACCESS_DENIED
    AccountProblem.RATE_LIMITED -> OnboardingSignInFailure.RATE_LIMITED
    AccountProblem.UNAVAILABLE -> OnboardingSignInFailure.UNAVAILABLE
    AccountProblem.NETWORK -> OnboardingSignInFailure.NETWORK
    AccountProblem.STORAGE -> OnboardingSignInFailure.STORAGE
    AccountProblem.SIGN_IN_FAILED,
    AccountProblem.SYNC_NOT_STARTED,
    AccountProblem.SYNC_NOT_STOPPED,
    -> OnboardingSignInFailure.SIGN_IN_FAILED
}

@StringRes
internal fun OnboardingSignInFailure.messageRes(): Int = when (this) {
    OnboardingSignInFailure.CANCELLED -> R.string.onboarding_cloud_cancelled
    OnboardingSignInFailure.OFFLINE -> R.string.onboarding_cloud_offline
    OnboardingSignInFailure.EXPIRED -> R.string.account_expired_body
    OnboardingSignInFailure.RESTORE_FAILED -> R.string.account_restore_failed_body
    OnboardingSignInFailure.NO_BROWSER -> R.string.account_problem_no_browser
    OnboardingSignInFailure.NETWORK -> R.string.account_problem_network
    OnboardingSignInFailure.INVALID_REQUEST -> R.string.account_problem_invalid_request
    OnboardingSignInFailure.INVALID_GRANT -> R.string.account_problem_invalid_grant
    OnboardingSignInFailure.ACCESS_DENIED -> R.string.account_problem_access_denied
    OnboardingSignInFailure.RATE_LIMITED -> R.string.account_problem_rate_limited
    OnboardingSignInFailure.UNAVAILABLE -> R.string.account_problem_unavailable
    OnboardingSignInFailure.STORAGE -> R.string.account_problem_storage
    OnboardingSignInFailure.CLEAR_FAILED -> R.string.account_problem_clear
    OnboardingSignInFailure.SIGN_IN_FAILED -> R.string.account_problem_sign_in_failed
}

/**
 * Returning-user card on the welcome step: Grimoire Cloud sign-in and Restore backup sit side
 * by side at equal weight, both optional, with the bottom bar's Continue button staying primary.
 */
@Composable
internal fun ReturningUserCard(
    signInState: OnboardingSignInState,
    restoreState: OnboardingRestoreState,
    onSignIn: () -> Unit,
    onDismissSignInFailure: () -> Unit,
    onRetryRestoreSession: () -> Unit,
    onForgetSavedSignIn: () -> Unit,
    onTakeLibrary: (String) -> Unit,
    onSyncNow: () -> Unit,
    onSignOut: () -> Unit,
    onPickBackup: () -> Unit,
    onEnterAfterRestore: () -> Unit,
    onDismissRestoreError: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val browser = LocalUriHandler.current
    val openManageAccount: () -> Unit = {
        try {
            browser.openUri(AccountConfig.PORTAL)
        } catch (_: IllegalArgumentException) {
            Toast.makeText(context, R.string.account_problem_no_browser, Toast.LENGTH_SHORT).show()
        }
    }

    OutlinedCard(
        shape = RoundedCornerShape(18.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.padding(16.dp),
        ) {
            Text(
                text = stringResource(R.string.onboarding_restore_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )

            CloudSignInSection(
                state = signInState,
                onSignIn = onSignIn,
                onDismissFailure = onDismissSignInFailure,
                onRetryRestoreSession = onRetryRestoreSession,
                onForgetSavedSignIn = onForgetSavedSignIn,
                onTakeLibrary = onTakeLibrary,
                onSyncNow = onSyncNow,
                onSignOut = onSignOut,
                onManageAccount = openManageAccount,
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

            BackupRestoreSection(
                restoreState = restoreState,
                onPickBackup = onPickBackup,
                onEnterLibrary = onEnterAfterRestore,
                onDismissError = onDismissRestoreError,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CloudSignInSection(
    state: OnboardingSignInState,
    onSignIn: () -> Unit,
    onDismissFailure: () -> Unit,
    onRetryRestoreSession: () -> Unit,
    onForgetSavedSignIn: () -> Unit,
    onTakeLibrary: (String) -> Unit,
    onSyncNow: () -> Unit,
    onSignOut: () -> Unit,
    onManageAccount: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        when (state) {
            OnboardingSignInState.Loading, OnboardingSignInState.Idle -> {
                Row(
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = AppIcons.Sync,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.onboarding_cloud_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = stringResource(R.string.onboarding_cloud_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                FilledTonalButton(
                    onClick = onSignIn,
                    enabled = state == OnboardingSignInState.Idle,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = AppIcons.AccountCircle,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.account_sign_in))
                }
            }

            OnboardingSignInState.SigningIn -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    modifier = Modifier.padding(vertical = 4.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(22.dp),
                        strokeWidth = 2.5.dp,
                    )
                    Text(
                        text = stringResource(R.string.account_signing_in),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }

            is OnboardingSignInState.Failed -> {
                val isCancelled = state.reason == OnboardingSignInFailure.CANCELLED
                val isRestoreFailed = state.reason == OnboardingSignInFailure.RESTORE_FAILED
                val isExpired = state.reason == OnboardingSignInFailure.EXPIRED
                val heading = when {
                    isRestoreFailed -> stringResource(R.string.account_restore_failed_title)
                    isExpired -> stringResource(R.string.account_expired_title)
                    else -> stringResource(R.string.onboarding_cloud_title)
                }
                Row(
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = if (isCancelled) AppIcons.Info else AppIcons.ErrorOutline,
                        contentDescription = null,
                        tint = if (isCancelled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = heading,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isCancelled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                        )
                        Text(
                            text = stringResource(state.reason.messageRes()),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                when {
                    isRestoreFailed -> FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilledTonalButton(onClick = onRetryRestoreSession) {
                            Text(stringResource(R.string.account_restore_retry))
                        }
                        OutlinedButton(onClick = onForgetSavedSignIn) {
                            Text(stringResource(R.string.account_restore_forget))
                        }
                    }
                    isExpired -> FilledTonalButton(
                        onClick = onSignIn,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.account_sign_in_again))
                    }
                    else -> FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(onClick = onSignIn) {
                            Text(stringResource(R.string.account_restore_retry))
                        }
                        TextButton(onClick = onDismissFailure) {
                            Text(stringResource(R.string.action_dismiss))
                        }
                    }
                }
            }

            is OnboardingSignInState.LibraryChoice -> {
                Row(
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = AppIcons.WarningAmber,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = stringResource(R.string.account_library_choice_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = stringResource(R.string.account_library_choice_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(onClick = { onTakeLibrary(state.account.subject) }) {
                        Text(stringResource(R.string.account_library_choice_confirm))
                    }
                    OutlinedButton(onClick = onSignOut) {
                        Text(stringResource(R.string.account_sign_out))
                    }
                }
            }

            is OnboardingSignInState.SignedIn -> {
                SignedInSummary(
                    state = state,
                    onSyncNow = onSyncNow,
                    onSignOut = onSignOut,
                    onManageAccount = onManageAccount,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SignedInSummary(
    state: OnboardingSignInState.SignedIn,
    onSyncNow: () -> Unit,
    onSignOut: () -> Unit,
    onManageAccount: () -> Unit,
) {
    val line = state.syncLine
    val problem = state.syncProblem
    val time: (Long) -> String = { at ->
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(at))
    }
    val rawIdentity = state.account.displayName ?: state.account.email ?: stringResource(R.string.account_signed_in)
    val identity = BidiFormatter.getInstance().unicodeWrap(rawIdentity)

    val isSyncing = problem == null && !state.signOutPending &&
        (line == SyncLine.Syncing || line == SyncLine.Off)
    val isError = problem != null || line.isProblem

    val statusText = when {
        problem == AccountProblem.SYNC_NOT_STARTED -> stringResource(R.string.account_problem_sync_not_started)
        problem == AccountProblem.SYNC_NOT_STOPPED -> stringResource(R.string.account_problem_sync_not_stopped)
        isSyncing -> stringResource(R.string.onboarding_cloud_syncing)
        line is SyncLine.Synced -> stringResource(R.string.onboarding_cloud_synced)
        line == SyncLine.Offline -> stringResource(R.string.sync_status_offline)
        line is SyncLine.Waiting -> stringResource(R.string.sync_status_waiting)
        line is SyncLine.Retrying -> stringResource(R.string.sync_status_retrying, time(line.next))
        line is SyncLine.Rejected -> stringResource(R.string.sync_status_rejected, line.count)
        line is SyncLine.Quota -> stringResource(quotaHeadline(line.code))
        line == SyncLine.NotProvisioned -> stringResource(R.string.sync_status_not_provisioned)
        line == SyncLine.Deleting -> stringResource(R.string.sync_status_deleting)
        line == SyncLine.AccountUnavailable -> stringResource(R.string.sync_status_account_unavailable)
        line == SyncLine.NotAccepted -> stringResource(R.string.sync_status_not_accepted)
        line is SyncLine.Failed -> stringResource(R.string.sync_status_failed)
        else -> stringResource(R.string.onboarding_cloud_syncing)
    }

    val detailText = when {
        problem != null -> null
        line !is SyncLine.Quota -> null
        line.isDeviceLimit -> stringResource(R.string.sync_status_device_limit_body)
        line.isBookStorageLimit -> stringResource(R.string.sync_status_book_storage_limit_body)
        else -> stringResource(R.string.sync_status_quota_body)
    }

    Row(
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (isSyncing) {
            CircularProgressIndicator(
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(22.dp),
                strokeWidth = 2.5.dp,
            )
        } else {
            val icon = when {
                problem != null -> AppIcons.ErrorOutline
                line is SyncLine.Synced -> AppIcons.CheckCircle
                line == SyncLine.Offline || line is SyncLine.Waiting || line is SyncLine.Retrying ||
                    line == SyncLine.NotProvisioned -> AppIcons.Schedule
                line is SyncLine.Quota || line is SyncLine.Rejected || line == SyncLine.Deleting -> AppIcons.WarningAmber
                else -> AppIcons.ErrorOutline
            }
            val tint = when {
                isError -> MaterialTheme.colorScheme.error
                line is SyncLine.Synced -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.padding(top = 2.dp),
            )
        }

        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = identity,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodySmall,
                color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (detailText != null) {
                Text(
                    text = detailText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    val showManage = problem == null && (line.showManageAccount || line == SyncLine.AccountUnavailable)
    val showRetry = problem == AccountProblem.SYNC_NOT_STARTED ||
        (problem == null && (line is SyncLine.Failed || line == SyncLine.NotProvisioned || line == SyncLine.NotAccepted || line is SyncLine.Quota))
    val showSignOut = problem == AccountProblem.SYNC_NOT_STOPPED ||
        (problem == null && (line == SyncLine.Deleting || line == SyncLine.AccountUnavailable || line == SyncLine.NotAccepted))

    if (showManage || showRetry || showSignOut) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (showManage) {
                FilledTonalButton(onClick = onManageAccount) {
                    Text(stringResource(R.string.account_manage))
                }
            }
            if (showRetry) {
                OutlinedButton(onClick = onSyncNow, enabled = !state.signOutPending) {
                    Text(stringResource(R.string.account_sync_now))
                }
            }
            if (showSignOut) {
                if (showManage || showRetry) {
                    TextButton(onClick = onSignOut) {
                        Text(stringResource(R.string.account_sign_out))
                    }
                } else {
                    OutlinedButton(onClick = onSignOut) {
                        Text(stringResource(R.string.account_sign_out))
                    }
                }
            }
        }
    }
}

@Composable
private fun BackupRestoreSection(
    restoreState: OnboardingRestoreState,
    onPickBackup: () -> Unit,
    onEnterLibrary: () -> Unit,
    onDismissError: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        when (restoreState) {
            OnboardingRestoreState.Idle -> {
                Row(
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = AppIcons.Restore,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.onboarding_backup_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = stringResource(R.string.onboarding_restore_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                FilledTonalButton(
                    onClick = onPickBackup,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = AppIcons.Restore,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.onboarding_restore_action))
                }
            }

            OnboardingRestoreState.Restoring -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    modifier = Modifier.padding(vertical = 4.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(22.dp),
                        strokeWidth = 2.5.dp,
                    )
                    Text(
                        text = stringResource(R.string.onboarding_restoring),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }

            is OnboardingRestoreState.Success -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = AppIcons.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.onboarding_restore_done_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = pluralStringResource(
                                R.plurals.backup_restored,
                                restoreState.novelCount,
                                restoreState.novelCount,
                                restoreState.chapterCount,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Button(
                    onClick = onEnterLibrary,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.onboarding_enter_library))
                }
            }

            is OnboardingRestoreState.Error -> {
                Row(
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = AppIcons.ErrorOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.restore_failed),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Text(
                            text = stringResource(restoreState.error.messageRes),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onPickBackup,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.onboarding_restore_action))
                    }
                    TextButton(onClick = onDismissError) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            }
        }
    }
}
