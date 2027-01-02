package io.grimoire.app.ui.screen.settings.account

import android.text.BidiFormatter
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import io.grimoire.app.ui.screen.extensions.DismissedOffersRow
import io.grimoire.app.ui.screen.extensions.LocalExtensionSync
import io.grimoire.app.ui.screen.extensions.OfferAccess
import io.grimoire.app.ui.settings.SettingsSwitchRow
import io.grimoire.ui.icon.Extension
import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.R
import io.grimoire.app.ui.cloud.RepositoryAddressNotice
import io.grimoire.app.auth.account.AccountConfig
import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountProblem
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.ui.screen.extensions.extensionSubject
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.data.sync.BookLockerUsage
import io.grimoire.app.ui.screen.settings.common.SettingsPageScaffold
import io.grimoire.app.ui.screen.settings.common.SettingsSectionHeader
import io.grimoire.app.ui.settings.SettingEntry
import io.grimoire.app.ui.settings.settingAnchor
import io.grimoire.app.ui.settings.titleText
import io.grimoire.ui.component.sheet.SheetTitle
import io.grimoire.ui.component.sheet.sheetListItemColors
import io.grimoire.ui.icon.AccountCircle
import io.grimoire.ui.icon.CloudDownload
import io.grimoire.ui.icon.CloudUpload
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.CheckCircle
import io.grimoire.ui.icon.ErrorOutline
import io.grimoire.ui.icon.Info
import io.grimoire.ui.icon.PauseCircle
import io.grimoire.ui.icon.Schedule
import io.grimoire.ui.icon.Storage
import io.grimoire.ui.icon.Sync
import io.grimoire.ui.icon.WarningAmber
import java.text.DateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The Grimoire account: sign in through the system browser (a Custom Tab on the portal), the account's sync status, "Sync now" and sign-out. Signing out keeps
 * the library on this device.
 */
@Composable
fun AccountSettingsScreen(
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: AccountSettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    val bookLockerUsage by viewModel.bookLockerUsage.collectAsState()
    val showSaveSourceBooks by viewModel.showSaveSourceBooks.collectAsState()
    val autoUpload by viewModel.autoUploadSourceBooks.collectAsState()
    val autoDownload by viewModel.autoDownload.collectAsState()
    val isAlmostFull by viewModel.isAlmostFull.collectAsState()
    val offerAccess by viewModel.offerAccess.collectAsState()
    var confirmSignOut by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.onAccountScreenEntered()
    }

    AccountSettingsContent(
        state = state,
        bookLockerUsage = bookLockerUsage,
        showSaveSourceBooks = showSaveSourceBooks,
        autoUpload = autoUpload,
        onAutoUpload = viewModel::setAutoUpload,
        autoDownload = autoDownload,
        isAlmostFull = isAlmostFull,
        onAutoDownload = viewModel::setAutoDownload,
        offerAccess = offerAccess,
        onNavigateBack = onNavigateBack,
        onSignIn = viewModel::signIn,
        onSignOut = { confirmSignOut = true },
        onSyncNow = viewModel::syncNow,
        onTakeLibrary = viewModel::takeLibrary,
        onRetryRestore = viewModel::retryRestore,
        onForgetSavedSignIn = viewModel::forgetSavedSignIn,
        onDismissProblem = viewModel::dismissProblem,
        modifier = modifier,
    )

    if (confirmSignOut && !state.signingOut && state.account is AccountState.SignedIn) {
        AlertDialog(
            onDismissRequest = { confirmSignOut = false },
            title = { Text(stringResource(R.string.account_sign_out_confirm_title)) },
            text = { Text(stringResource(R.string.account_sign_out_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmSignOut = false
                    viewModel.signOut()
                }) { Text(SettingEntry.SignOut.titleText) }
            },
            dismissButton = {
                TextButton(onClick = { confirmSignOut = false }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}

@Composable
internal fun AccountSettingsContent(
    state: AccountSyncState,
    bookLockerUsage: BookLockerUsage?,
    onNavigateBack: () -> Unit,
    onSignIn: () -> Unit,
    onSignOut: () -> Unit,
    onSyncNow: () -> Unit,
    onTakeLibrary: (String) -> Unit,
    onRetryRestore: () -> Unit,
    onForgetSavedSignIn: () -> Unit,
    onDismissProblem: () -> Unit,
    modifier: Modifier = Modifier,
    showSaveSourceBooks: Boolean = false,
    autoUpload: Boolean = false,
    onAutoUpload: (Boolean) -> Unit = {},
    /** Null without the switch. */
    autoDownload: Boolean? = null,
    isAlmostFull: Boolean = false,
    onAutoDownload: (Boolean) -> Unit = {},
    offerAccess: OfferAccess? = null,
    now: Instant? = null,
    zone: ZoneId? = null,
) {
    // Re-evaluate the current clock and time zone when the screen returns to foreground.
    var resumeTick by remember { mutableIntStateOf(0) }
    if (now == null || zone == null) {
        val lifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) resumeTick++
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
    }
    val effectiveNow = now ?: remember(resumeTick) { Instant.now() }
    val effectiveZone = zone ?: remember(resumeTick) { ZoneId.systemDefault() }
    SettingsPageScaffold(stringResource(R.string.settings_account_title), onNavigateBack, modifier) {
        Column(Modifier.padding(vertical = 8.dp)) {
            // The restore card says it already, with what to do.
            state.problem?.takeUnless { it == AccountProblem.CANCELLED || (state.restoreFailed && it == AccountProblem.RESTORE_FAILED) }?.let { problem ->
                val retry = onSignOut.takeIf { problem == AccountProblem.CLEAR_FAILED && state.account is AccountState.SignedIn && !state.signingOut }
                ProblemCard(problem, onDismiss = onDismissProblem, onRetry = retry)
            }
            when (state.mode()) {
                AccountScreenMode.LOADING -> Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center,
                ) { CircularProgressIndicator() }
                AccountScreenMode.RESTORE_FAILED -> RestoreFailedCard(
                    onRetry = onRetryRestore,
                    onForget = onForgetSavedSignIn,
                    signingOut = state.signingOut,
                )
                AccountScreenMode.SIGNED_OUT -> SignInCard(
                    title = stringResource(R.string.account_intro_title),
                    body = stringResource(R.string.account_intro_body),
                    action = stringResource(R.string.account_sign_in),
                    signingIn = state.signingIn,
                    onSignIn = onSignIn,
                )
                AccountScreenMode.EXPIRED -> SignInCard(
                    title = stringResource(R.string.account_expired_title),
                    body = stringResource(R.string.account_expired_body),
                    action = stringResource(R.string.account_sign_in_again),
                    signingIn = state.signingIn,
                    onSignIn = onSignIn,
                )
                AccountScreenMode.SIGNED_IN -> SignedInBody(
                    state = state,
                    account = (state.account as AccountState.SignedIn).account,
                    bookLockerUsage = bookLockerUsage,
                    showSaveSourceBooks = showSaveSourceBooks,
                    autoUpload = autoUpload,
                    onAutoUpload = onAutoUpload,
                    autoDownload = autoDownload,
                    isAlmostFull = isAlmostFull,
                    onAutoDownload = onAutoDownload,
                    offerAccess = offerAccess,
                    onSyncNow = onSyncNow,
                    onTakeLibrary = onTakeLibrary,
                    onSignOut = onSignOut,
                    now = effectiveNow,
                    zone = effectiveZone,
                )
            }
        }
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
private fun RestoreFailedCard(onRetry: () -> Unit, onForget: () -> Unit, signingOut: Boolean) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        shape = MaterialTheme.shapes.large,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.account_restore_failed_title), style = MaterialTheme.typography.titleLarge)
            Text(
                stringResource(R.string.account_restore_failed_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = onRetry, enabled = !signingOut, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.account_restore_retry))
            }
            OutlinedButton(onClick = onForget, enabled = !signingOut, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(if (signingOut) R.string.account_signing_out else R.string.account_restore_forget))
            }
        }
    }
}

@Composable
private fun SignedInBody(
    state: AccountSyncState,
    account: AccountInfo,
    bookLockerUsage: BookLockerUsage?,
    showSaveSourceBooks: Boolean,
    autoUpload: Boolean,
    onAutoUpload: (Boolean) -> Unit,
    autoDownload: Boolean?,
    isAlmostFull: Boolean,
    onAutoDownload: (Boolean) -> Unit,
    offerAccess: OfferAccess?,
    onSyncNow: () -> Unit,
    onTakeLibrary: (String) -> Unit,
    onSignOut: () -> Unit,
    now: Instant = Instant.now(),
    zone: ZoneId = ZoneId.systemDefault(),
) {
    val browser = LocalUriHandler.current
    val context = LocalContext.current
    fun openAccountPage(url: String) {
        try {
            browser.openUri(url)
        } catch (_: IllegalArgumentException) {
            Toast.makeText(context, R.string.account_problem_no_browser, Toast.LENGTH_SHORT).show()
        }
    }
    val openManageAccount: () -> Unit = { manageAccount(::openAccountPage) }
    val line = syncLineOf(state.sync)
    // The limit message has its own "Manage account" button.
    val atLimit = !state.libraryChoice && line.showManageAccount
    var showWhatSyncs by rememberSaveable { mutableStateOf(false) }

    SettingsSectionHeader(stringResource(R.string.account_section_account))
    ListItem(
        leadingContent = { Icon(AppIcons.AccountCircle, contentDescription = null, modifier = Modifier.size(40.dp)) },
        headlineContent = { Text(account.displayName ?: account.email ?: stringResource(R.string.account_signed_in)) },
        supportingContent = account.email?.takeIf { account.displayName != null }?.let { { Text(it) } },
    )
    if (!atLimit) {
        TextButton(onClick = openManageAccount, modifier = Modifier.padding(horizontal = 16.dp)) {
            Text(stringResource(R.string.account_manage))
        }
    }

    SettingsSectionHeader(stringResource(R.string.account_section_sync))
    if (state.libraryChoice) {
        LibraryChoiceCard({ onTakeLibrary(account.subject) }, onSignOut, state.signingOut)
    } else {
        SyncStatusItem(line, onManageAccount = openManageAccount)
        FlowRow(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val canSync = line != SyncLine.Syncing && !state.signOutPending && state.problem != AccountProblem.SYNC_NOT_STOPPED
            val syncAnchor = Modifier.settingAnchor(SettingEntry.SyncNow)
            if (atLimit) {
                OutlinedButton(onSyncNow, syncAnchor, enabled = canSync) { Text(SettingEntry.SyncNow.titleText) }
            } else {
                Button(onSyncNow, syncAnchor, enabled = canSync) { Text(SettingEntry.SyncNow.titleText) }
            }
            SignOutButton(onSignOut, state.signingOut)
        }
    }
    val extensionSync = LocalExtensionSync.current
    val extensions = extensionSync?.state?.collectAsState()?.value?.takeIf { it.account == state.extensionSubject() }
    val choices = extensions?.choices
    if (bookLockerUsage != null) {
        BookLockerStorageItem(bookLockerUsage, now = now, zone = zone)
    }
    TextButton(
        onClick = { openAccountPage(BOOK_LOCKER_ACCOUNT) },
        modifier = Modifier.padding(horizontal = 16.dp),
    ) {
        Text(stringResource(R.string.book_locker_manage_files))
    }
    if (showSaveSourceBooks) {
        SettingsSwitchRow(
            entry = SettingEntry.SaveSourceBooks,
            checked = autoUpload,
            onCheckedChange = onAutoUpload,
            subtitle = stringResource(R.string.source_book_imports_saved),
            icon = AppIcons.CloudUpload,
            enabled = canSwitchSaveSourceBooks(autoUpload, bookLockerUsage, state),
        )
    }
    if (autoDownload != null) {
        SettingsSwitchRow(
            entry = SettingEntry.DownloadLockerBooks,
            checked = autoDownload,
            onCheckedChange = onAutoDownload,
            subtitle = if (isAlmostFull) stringResource(R.string.book_locker_auto_download_full) else null,
            icon = AppIcons.CloudDownload,
        )
    }
    if (extensionSync != null && choices != null) {
        SettingsSwitchRow(
            entry = SettingEntry.SyncExtensions,
            checked = choices.enabled,
            onCheckedChange = extensionSync::answer,
            subtitle = stringResource(R.string.extsync_subtitle),
            icon = AppIcons.Extension,
        )
        RepositoryAddressNotice(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp))
        DismissedOffersRow(extensions.visibleDismissed(offerAccess), extensionSync::restore)
    }
    ListItem(
        leadingContent = { Icon(AppIcons.Info, contentDescription = null) },
        headlineContent = { Text(stringResource(R.string.account_what_syncs)) },
        modifier = Modifier.clickable { showWhatSyncs = true },
    )
    if (showWhatSyncs) WhatSyncsSheet(
        choices != null || (state.libraryChoice && extensionSync != null),
        onDismiss = { showWhatSyncs = false },
    )
}

internal sealed interface TrialStatusLabel {
    data object None : TrialStatusLabel
    data object Plain : TrialStatusLabel
    data object Ended : TrialStatusLabel
    data class Ends(val date: LocalDate, val includeYear: Boolean) : TrialStatusLabel
}

internal fun resolveTrialStatusLabel(
    trial: Boolean,
    trialEndsAt: String?,
    now: Instant = Instant.now(),
    zone: ZoneId = ZoneId.systemDefault(),
): TrialStatusLabel {
    if (!trial) return TrialStatusLabel.None
    val end = trialEndsAt?.trim()?.takeIf { it.isNotEmpty() }
        ?.let { runCatching { OffsetDateTime.parse(it).toInstant() }.getOrNull() }
        ?: return TrialStatusLabel.Plain
    if (!end.isAfter(now)) return TrialStatusLabel.Ended
    val endDate = end.atZone(zone).toLocalDate()
    val today = now.atZone(zone).toLocalDate()
    return TrialStatusLabel.Ends(date = endDate, includeYear = endDate.year != today.year)
}

internal fun formatTrialEndDate(
    date: LocalDate,
    includeYear: Boolean,
    locale: Locale,
): String {
    val skeleton = if (includeYear) "yMMMMd" else "MMMMd"
    val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale, skeleton)
    return DateTimeFormatter.ofPattern(pattern, locale).format(date)
}

@Composable
private fun BookLockerStorageItem(
    usage: BookLockerUsage,
    now: Instant = Instant.now(),
    zone: ZoneId = ZoneId.systemDefault(),
) {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    val bidi = BidiFormatter.getInstance()
    val used = bidi.unicodeWrap(Formatter.formatShortFileSize(context, usage.usedBytes))
    val limit = bidi.unicodeWrap(Formatter.formatShortFileSize(context, usage.limitBytes))
    val baseUsage = stringResource(R.string.book_locker_storage_usage, used, limit)
    val trialStatus = resolveTrialStatusLabel(usage.trial, usage.trialEndsAt, now = now, zone = zone)
    val trialLine = when (trialStatus) {
        TrialStatusLabel.None, TrialStatusLabel.Plain -> null
        TrialStatusLabel.Ended -> stringResource(R.string.book_locker_trial_ended)
        is TrialStatusLabel.Ends -> {
            val formatted = bidi.unicodeWrap(formatTrialEndDate(trialStatus.date, trialStatus.includeYear, locale))
            stringResource(R.string.book_locker_trial_ends, formatted)
        }
    }
    val usageText = if (trialStatus == TrialStatusLabel.Plain) {
        stringResource(R.string.book_locker_trial, baseUsage)
    } else {
        baseUsage
    }
    val spoken = when (trialStatus) {
        TrialStatusLabel.None -> stringResource(R.string.book_locker_storage_a11y, used, limit)
        TrialStatusLabel.Plain -> stringResource(
            R.string.book_locker_storage_a11y,
            used,
            stringResource(R.string.book_locker_trial, limit),
        )
        TrialStatusLabel.Ended, is TrialStatusLabel.Ends ->
            "${stringResource(R.string.book_locker_storage_a11y, used, limit)} ${trialLine.orEmpty()}"
    }
    ListItem(
        leadingContent = { Icon(AppIcons.Storage, contentDescription = null) },
        headlineContent = { Text(stringResource(R.string.book_locker_title)) },
        supportingContent = {
            Column {
                Text(
                    text = usageText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (trialLine != null) {
                    Text(
                        text = trialLine,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        modifier = Modifier.clearAndSetSemantics { contentDescription = spoken },
    )
}

@Composable
private fun SignOutButton(onClick: () -> Unit, signingOut: Boolean) {
    OutlinedButton(onClick, Modifier.settingAnchor(SettingEntry.SignOut), enabled = !signingOut) {
        Text(if (signingOut) stringResource(R.string.account_signing_out) else SettingEntry.SignOut.titleText)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WhatSyncsSheet(extensions: Boolean, onDismiss: () -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.navigationBarsPadding().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            SheetTitle(stringResource(R.string.account_what_syncs))
            listOf(
                R.string.account_what_syncs_library,
                R.string.account_what_syncs_reading,
                R.string.account_what_syncs_pin,
                R.string.account_what_syncs_books,
            ).forEach { item ->
                ListItem(
                    headlineContent = { Text(stringResource(item)) },
                    colors = sheetListItemColors(),
                )
            }
            if (extensions) {
                ListItem(
                    headlineContent = { Text(SettingEntry.SyncExtensions.titleText) },
                    supportingContent = { Text(stringResource(R.string.extsync_detail)) },
                    colors = sheetListItemColors(),
                )
            }
            listOf(R.string.account_what_syncs_private, if (extensions) R.string.extsync_footer else R.string.account_what_syncs_local).forEach { note ->
                Text(
                    stringResource(note),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun SyncStatusItem(line: SyncLine, onManageAccount: () -> Unit) {
    val time: (Long) -> String = { at ->
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(java.util.Date(at))
    }
    val (icon, text) = when (line) {
        SyncLine.Off -> AppIcons.PauseCircle to stringResource(R.string.sync_status_off)
        SyncLine.Syncing -> AppIcons.Sync to stringResource(R.string.sync_status_syncing)
        SyncLine.Offline -> AppIcons.Schedule to stringResource(R.string.sync_status_offline)
        is SyncLine.Rejected -> AppIcons.WarningAmber to stringResource(R.string.sync_status_rejected, line.count)
        is SyncLine.Synced -> AppIcons.CheckCircle to stringResource(R.string.sync_status_synced, time(line.at))
        is SyncLine.Waiting -> AppIcons.Schedule to stringResource(R.string.sync_status_waiting)
        is SyncLine.Retrying -> AppIcons.Schedule to stringResource(R.string.sync_status_retrying, time(line.next))
        SyncLine.NotAccepted -> AppIcons.ErrorOutline to stringResource(R.string.sync_status_not_accepted)
        SyncLine.NotProvisioned -> AppIcons.Schedule to stringResource(R.string.sync_status_not_provisioned)
        SyncLine.Deleting -> AppIcons.WarningAmber to stringResource(R.string.sync_status_deleting)
        SyncLine.AccountUnavailable -> AppIcons.ErrorOutline to stringResource(R.string.sync_status_account_unavailable)
        is SyncLine.Quota -> AppIcons.WarningAmber to stringResource(line.headline)
        is SyncLine.Failed -> AppIcons.ErrorOutline to (
            line.next?.let { stringResource(R.string.sync_status_failed_retrying, time(it)) }
                ?: stringResource(R.string.sync_status_failed)
            )
    }
    val detail = when {
        line is SyncLine.Waiting -> line.next?.let { stringResource(R.string.sync_status_waiting_body, time(it)) }
        line is SyncLine.Quota -> line.detail?.let { stringResource(it) }
        else -> null
    }
    val tint = if (line.isProblem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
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
            Button(
                onClick = onManageAccount,
                modifier = Modifier.padding(start = 56.dp, end = 16.dp, bottom = 8.dp),
            ) {
                Text(stringResource(R.string.account_manage))
            }
        }
    }
}

@Composable
private fun LibraryChoiceCard(onTakeLibrary: () -> Unit, onSignOut: () -> Unit, signingOut: Boolean) {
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
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = onTakeLibrary, enabled = !signingOut) { Text(stringResource(R.string.account_library_choice_confirm)) }
                SignOutButton(onSignOut, signingOut)
            }
        }
    }
}

@Composable
private fun ProblemCard(problem: AccountProblem, onDismiss: () -> Unit, onRetry: (() -> Unit)?) {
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
            if (onRetry != null) {
                TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
            } else if (problem != AccountProblem.SYNC_NOT_STOPPED) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_dismiss)) }
            }
        }
    }
}

internal const val BOOK_LOCKER_ACCOUNT = "${AccountConfig.PORTAL}/account"

internal fun manageAccount(open: (String) -> Unit) = open(AccountConfig.PORTAL)
