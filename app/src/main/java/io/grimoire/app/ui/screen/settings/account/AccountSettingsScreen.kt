package io.grimoire.app.ui.screen.settings.account

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.R
import io.grimoire.app.auth.account.AccountConfig
import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountProblem
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.data.sync.SyncStatus
import io.grimoire.app.ui.screen.settings.common.SettingsSectionHeader
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.icon.AccountCircle
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.ArrowBack
import io.grimoire.ui.icon.CheckCircle
import io.grimoire.ui.icon.ErrorOutline
import io.grimoire.ui.icon.Info
import io.grimoire.ui.icon.PauseCircle
import io.grimoire.ui.icon.Schedule
import io.grimoire.ui.icon.Sync
import io.grimoire.ui.icon.WarningAmber
import java.text.DateFormat

/**
 * The Grimoire account: sign in through the system browser (a Custom Tab on the portal), the account's sync status, "Sync now" and sign-out. Signing out keeps
 * the library on this device.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccountSettingsScreen(
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: AccountSettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    var confirmSignOut by rememberSaveable { mutableStateOf(false) }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_account_title)) },
                navigationIcon = {
                    PlainTooltipIconButton(onClick = onNavigateBack, tooltip = stringResource(R.string.action_back)) {
                        Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(vertical = 8.dp),
        ) {
            // The restore card says it already, with what to do.
            state.problem?.takeUnless { it == AccountProblem.CANCELLED || (state.restoreFailed && it == AccountProblem.RESTORE_FAILED) }?.let { problem ->
                ProblemCard(problem, onDismiss = viewModel::dismissProblem)
            }
            when (state.mode()) {
                AccountScreenMode.LOADING -> Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center,
                ) { CircularProgressIndicator() }
                AccountScreenMode.RESTORE_FAILED -> RestoreFailedCard(
                    onRetry = viewModel::retryRestore,
                    onForget = viewModel::forgetSavedSignIn,
                )
                AccountScreenMode.SIGNED_OUT -> SignInCard(
                    title = stringResource(R.string.account_intro_title),
                    body = stringResource(R.string.account_intro_body),
                    action = stringResource(R.string.account_sign_in),
                    signingIn = state.signingIn,
                    onSignIn = viewModel::signIn,
                )
                AccountScreenMode.EXPIRED -> SignInCard(
                    title = stringResource(R.string.account_expired_title),
                    body = stringResource(R.string.account_expired_body),
                    action = stringResource(R.string.account_sign_in_again),
                    signingIn = state.signingIn,
                    onSignIn = viewModel::signIn,
                )
                AccountScreenMode.SIGNED_IN -> SignedInBody(
                    state = state,
                    account = (state.account as AccountState.SignedIn).account,
                    onSyncNow = viewModel::syncNow,
                    onTakeLibrary = viewModel::takeLibrary,
                    onSignOut = { confirmSignOut = true },
                )
            }
        }
    }

    if (confirmSignOut) {
        AlertDialog(
            onDismissRequest = { confirmSignOut = false },
            title = { Text(stringResource(R.string.account_sign_out_confirm_title)) },
            text = { Text(stringResource(R.string.account_sign_out_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmSignOut = false
                    viewModel.signOut()
                }) { Text(stringResource(R.string.account_sign_out)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmSignOut = false }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}

@Composable
private fun SignInCard(title: String, body: String, action: String, signingIn: Boolean, onSignIn: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        shape = MaterialTheme.shapes.large,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(
                AppIcons.Sync,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(32.dp),
            )
            Text(title, style = MaterialTheme.typography.titleLarge)
            Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick = onSignIn, enabled = !signingIn, modifier = Modifier.fillMaxWidth()) {
                if (signingIn) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.account_signing_in))
                } else {
                    Text(action)
                }
            }
            Text(
                stringResource(R.string.account_sign_in_browser_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun RestoreFailedCard(onRetry: () -> Unit, onForget: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        shape = MaterialTheme.shapes.large,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(
                AppIcons.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(32.dp),
            )
            Text(stringResource(R.string.account_restore_failed_title), style = MaterialTheme.typography.titleLarge)
            Text(
                stringResource(R.string.account_restore_failed_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.account_restore_retry))
            }
            OutlinedButton(onClick = onForget, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.account_restore_forget))
            }
        }
    }
}

@Composable
private fun SignedInBody(
    state: AccountSyncState,
    account: AccountInfo,
    onSyncNow: () -> Unit,
    onTakeLibrary: (String) -> Unit,
    onSignOut: () -> Unit,
) {
    SettingsSectionHeader(stringResource(R.string.account_section_account))
    ListItem(
        leadingContent = { Icon(AppIcons.AccountCircle, contentDescription = null, modifier = Modifier.size(40.dp)) },
        headlineContent = { Text(account.displayName ?: account.email ?: stringResource(R.string.account_signed_in)) },
        supportingContent = account.email?.takeIf { account.displayName != null }?.let { { Text(it) } },
    )

    val browser = LocalUriHandler.current
    val context = LocalContext.current
    val openManageAccount: () -> Unit = {
        try {
            manageAccount(browser::openUri)
        } catch (_: IllegalArgumentException) {
            Toast.makeText(context, R.string.account_problem_no_browser, Toast.LENGTH_SHORT).show()
        }
    }
    TextButton(
        onClick = openManageAccount,
        modifier = Modifier.padding(horizontal = 16.dp),
    ) {
        Text(stringResource(R.string.account_manage))
    }
    SettingsSectionHeader(stringResource(R.string.account_section_sync))
    if (state.libraryChoice) {
        LibraryChoiceCard { onTakeLibrary(account.subject) }
    } else {
        SyncStatusItem(syncLineOf(state.sync), onManageAccount = openManageAccount)
    }
    val syncing = state.sync is SyncStatus.Syncing
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        FilledTonalButton(onClick = onSyncNow, enabled = !syncing && !state.libraryChoice && !state.signOutPending && state.problem != AccountProblem.SYNC_NOT_STOPPED) {
            Icon(AppIcons.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.account_sync_now))
        }
        OutlinedButton(onClick = onSignOut) { Text(stringResource(R.string.account_sign_out)) }
    }
    ListItem(
        leadingContent = { Icon(AppIcons.Info, contentDescription = null) },
        headlineContent = {
            Text(
                stringResource(R.string.account_what_syncs),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
    )
}

@Composable
private fun SyncStatusItem(line: SyncLine, onManageAccount: () -> Unit) {
    val time: (Long) -> String = { at ->
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(java.util.Date(at))
    }
    val (icon, text) = when (line) {
        SyncLine.Off -> AppIcons.PauseCircle to stringResource(R.string.sync_status_off)
        SyncLine.Syncing -> AppIcons.Sync to stringResource(R.string.sync_status_syncing)
        is SyncLine.Rejected -> AppIcons.WarningAmber to stringResource(R.string.sync_status_rejected, line.count)
        is SyncLine.Synced -> AppIcons.CheckCircle to stringResource(R.string.sync_status_synced, time(line.at))
        is SyncLine.Retrying -> AppIcons.Schedule to stringResource(R.string.sync_status_retrying, time(line.next))
        SyncLine.NotAccepted -> AppIcons.ErrorOutline to stringResource(R.string.sync_status_not_accepted)
        SyncLine.NotProvisioned -> AppIcons.Schedule to stringResource(R.string.sync_status_not_provisioned)
        SyncLine.Deleting -> AppIcons.WarningAmber to stringResource(R.string.sync_status_deleting)
        SyncLine.AccountUnavailable -> AppIcons.ErrorOutline to stringResource(R.string.sync_status_account_unavailable)
        is SyncLine.Quota -> AppIcons.WarningAmber to when {
            line.isDeviceLimit -> stringResource(R.string.sync_status_device_limit)
            line.isBookStorageLimit -> stringResource(R.string.sync_status_book_storage_limit)
            else -> stringResource(R.string.sync_status_quota)
        }
        is SyncLine.Failed -> AppIcons.ErrorOutline to (
            line.next?.let { stringResource(R.string.sync_status_failed_retrying, time(it)) }
                ?: stringResource(R.string.sync_status_failed)
            )
    }
    // The service's code is an identifier: only a limit this version can name is shown.
    val detail = when {
        line is SyncLine.Quota && line.isDeviceLimit -> stringResource(R.string.sync_status_device_limit_body)
        line is SyncLine.Quota && line.isBookStorageLimit -> stringResource(R.string.sync_status_book_storage_limit_body)
        line is SyncLine.Quota -> line.code?.let(::quotaName)?.let { stringResource(R.string.sync_status_quota_code, stringResource(it)) }
        else -> null
    }
    val tint = if (line.isProblem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    Column {
        ListItem(
            leadingContent = {
                if (line == SyncLine.Syncing) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                } else {
                    Icon(icon, contentDescription = null, tint = tint)
                }
            },
            headlineContent = { Text(text) },
            supportingContent = detail?.let { { Text(it) } },
        )
        if (line.showManageAccount) {
            FilledTonalButton(
                onClick = onManageAccount,
                modifier = Modifier.padding(start = 56.dp, end = 16.dp, bottom = 8.dp),
            ) {
                Text(stringResource(R.string.account_manage))
            }
        }
    }
}

@Composable
private fun LibraryChoiceCard(onTakeLibrary: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        shape = MaterialTheme.shapes.large,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.account_library_choice_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.account_library_choice_body), style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onTakeLibrary) { Text(stringResource(R.string.account_library_choice_confirm)) }
        }
    }
}

@Composable
private fun ProblemCard(problem: AccountProblem, onDismiss: () -> Unit) {
    val text = when (problem) {
        AccountProblem.NO_BROWSER -> stringResource(R.string.account_problem_no_browser)
        AccountProblem.RESTORE_FAILED -> stringResource(R.string.account_problem_restore)
        AccountProblem.CLEAR_FAILED -> stringResource(R.string.account_problem_clear)
        AccountProblem.INVALID_REQUEST -> stringResource(R.string.account_problem_invalid_request)
        AccountProblem.INVALID_GRANT -> stringResource(R.string.account_problem_invalid_grant)
        AccountProblem.ACCESS_DENIED -> stringResource(R.string.account_problem_access_denied)
        AccountProblem.RATE_LIMITED -> stringResource(R.string.account_problem_rate_limited)
        AccountProblem.UNAVAILABLE -> stringResource(R.string.account_problem_unavailable)
        AccountProblem.NETWORK -> stringResource(R.string.account_problem_network)
        AccountProblem.STORAGE -> stringResource(R.string.account_problem_storage)
        AccountProblem.SYNC_NOT_STARTED -> stringResource(R.string.account_problem_sync_not_started)
        AccountProblem.SYNC_NOT_STOPPED -> stringResource(R.string.account_problem_sync_not_stopped)
        AccountProblem.SIGN_IN_FAILED, AccountProblem.CANCELLED -> stringResource(R.string.account_problem_sign_in_failed)
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(
            Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(AppIcons.ErrorOutline, contentDescription = null, tint = MaterialTheme.colorScheme.onErrorContainer)
            Spacer(Modifier.width(12.dp))
            Text(
                text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            if (problem != AccountProblem.SYNC_NOT_STOPPED) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_dismiss)) }
            }
        }
    }
}

/** The settings row that leads to the account screen, with who is signed in. */
@Composable
internal fun AccountSettingsRow(state: AccountSyncState, icon: ImageVector, onClick: () -> Unit) {
    val account = (state.account as? AccountState.SignedIn)?.account
    ListItem(
        leadingContent = { Icon(icon, contentDescription = null) },
        headlineContent = { Text(stringResource(R.string.settings_account_title)) },
        supportingContent = {
            Text(
                account?.let { stringResource(R.string.settings_account_signed_in, it.email ?: it.displayName ?: it.subject) }
                    ?: stringResource(R.string.settings_account_subtitle),
            )
        },
        modifier = Modifier.clickable(onClick = onClick),
    )
}

internal fun manageAccount(open: (String) -> Unit) = open(AccountConfig.PORTAL)
