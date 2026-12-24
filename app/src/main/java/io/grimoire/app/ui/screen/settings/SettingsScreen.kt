package io.grimoire.app.ui.screen.settings

import android.text.format.Formatter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.grimoire.app.R
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.ui.screen.settings.common.SettingsPageScaffold
import io.grimoire.app.ui.screen.settings.common.SettingsSectionHeader
import io.grimoire.app.ui.screen.settings.connections.ConnectionsSettingsViewModel
import io.grimoire.app.ui.settings.SettingEntry
import io.grimoire.app.ui.settings.SettingsNavRow
import io.grimoire.app.ui.settings.SettingsSearchButton
import io.grimoire.app.ui.settings.settingsSearchButtonSpace
import io.grimoire.app.util.AppLocale
import io.grimoire.ui.icon.*

/** The settings menu. Each row ends with the current value of its page. */
@Composable
fun SettingsScreen(
    accountState: AccountSyncState,
    onNavigateBack: () -> Unit,
    onNavigateToAccount: () -> Unit,
    onNavigateToAppearance: () -> Unit,
    onNavigateToLibrary: () -> Unit,
    onNavigateToBrowse: () -> Unit,
    onNavigateToLanguages: () -> Unit,
    onNavigateToReader: () -> Unit,
    onNavigateToTts: () -> Unit,
    onNavigateToLibraryUpdates: () -> Unit,
    onNavigateToBackup: () -> Unit,
    onNavigateToData: () -> Unit,
    onNavigateToPrivacy: () -> Unit,
    onNavigateToConnections: () -> Unit,
    onSearch: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SettingsHomeViewModel = hiltViewModel(),
    connectionsViewModel: ConnectionsSettingsViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val state by viewModel.state.collectAsState()
    val storageBytes by viewModel.storageBytes.collectAsState()
    val githubLogin by connectionsViewModel.githubLogin.collectAsState()
    // A new language restarts the activity, which reads it again.
    val languageTag = remember(context) { AppLocale.storedTag(context) }

    LifecycleResumeEffect(viewModel) {
        viewModel.measureStorage()
        onPauseOrDispose {}
    }

    SettingsPageScaffold(
        title = stringResource(R.string.settings_title),
        onNavigateBack = onNavigateBack,
        modifier = modifier,
        bottomSpace = settingsSearchButtonSpace(),
        overlay = { SettingsSearchButton(onClick = onSearch, modifier = Modifier.align(Alignment.BottomCenter)) },
    ) {
        HomeRow(SettingEntry.Account, AppIcons.AccountCircle, accountValue(accountState), onNavigateToAccount)

        SettingsSectionHeader(stringResource(R.string.settings_group_general))
        HomeRow(SettingEntry.Appearance, AppIcons.ColorLens, state?.let { themeValue(it.theme) }, onNavigateToAppearance)
        HomeRow(SettingEntry.Languages, AppIcons.Language, appLanguageValue(languageTag), onNavigateToLanguages)

        SettingsSectionHeader(stringResource(R.string.settings_group_novels))
        HomeRow(
            SettingEntry.Library, AppIcons.LocalLibrary,
            state?.let { libraryLayoutValue(it.libraryLayout) }, onNavigateToLibrary,
        )
        HomeRow(
            SettingEntry.LibraryUpdates, AppIcons.Refresh,
            state?.let { scheduleValue(it.libraryUpdates) }, onNavigateToLibraryUpdates,
        )
        HomeRow(SettingEntry.Browse, AppIcons.Explore, value = null, onNavigateToBrowse)

        SettingsSectionHeader(stringResource(R.string.settings_group_reading))
        HomeRow(
            SettingEntry.Reader, AppIcons.MenuBook,
            state?.let { readerValue(it.font, it.fontSize) }, onNavigateToReader,
        )
        HomeRow(SettingEntry.ReadAloud, AppIcons.RecordVoiceOver, state?.let { onOffValue(it.readAloud) }, onNavigateToTts)

        SettingsSectionHeader(stringResource(R.string.settings_group_data))
        HomeRow(SettingEntry.Backup, AppIcons.Backup, state?.let { scheduleValue(it.backup) }, onNavigateToBackup)
        HomeRow(
            SettingEntry.Storage, AppIcons.Storage,
            storageBytes?.let { storageValue(Formatter.formatShortFileSize(context, it)) }, onNavigateToData,
        )
        HomeRow(SettingEntry.Privacy, AppIcons.Shield, value = null, onNavigateToPrivacy)

        if (connectionsViewModel.githubAvailable) {
            SettingsSectionHeader(stringResource(R.string.settings_connections_title))
            HomeRow(
                SettingEntry.GitHub, AppIcons.GitHubMark,
                githubLogin?.let { HomeValue(ValueText.Literal("@$it")) }, onNavigateToConnections,
            )
        }
    }
}

@Composable
private fun HomeRow(entry: SettingEntry, icon: ImageVector, value: HomeValue?, onClick: () -> Unit) {
    SettingsNavRow(
        entry = entry,
        icon = icon,
        value = value?.text?.asString(),
        valueDescription = value?.spoken?.asString(),
        valueIsError = value?.isError == true,
        onClick = onClick,
    )
}
