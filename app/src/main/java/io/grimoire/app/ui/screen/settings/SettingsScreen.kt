package io.grimoire.app.ui.screen.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.R
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.ui.screen.settings.account.AccountSettingsRow
import io.grimoire.app.ui.screen.settings.common.SettingsNavRow
import io.grimoire.app.ui.screen.settings.common.SettingsSectionHeader
import io.grimoire.app.ui.screen.settings.connections.ConnectionsSettingsViewModel
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.icon.*

/**
 * The settings menu. Haptics and the NovelUpdates panel moved into Library and Browse, so
 * [onNavigateToBehavior] and [onNavigateToNovelUpdates] stay only for the navigation graph.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("UNUSED_PARAMETER")
@Composable
fun SettingsScreen(
    accountState: AccountSyncState,
    onNavigateBack: () -> Unit,
    onNavigateToAccount: () -> Unit,
    onNavigateToAppearance: () -> Unit,
    onNavigateToBehavior: () -> Unit,
    onNavigateToLibrary: () -> Unit,
    onNavigateToBrowse: () -> Unit,
    onNavigateToLanguages: () -> Unit,
    onNavigateToReader: () -> Unit,
    onNavigateToTts: () -> Unit,
    onNavigateToLibraryUpdates: () -> Unit,
    onNavigateToBackup: () -> Unit,
    onNavigateToData: () -> Unit,
    onNavigateToPrivacy: () -> Unit,
    onNavigateToNovelUpdates: () -> Unit,
    onNavigateToConnections: () -> Unit,
    modifier: Modifier = Modifier,
    connectionsViewModel: ConnectionsSettingsViewModel = hiltViewModel(),
) {
    val githubLogin by connectionsViewModel.githubLogin.collectAsState()

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_title)) },
                navigationIcon = {
                    PlainTooltipIconButton(
                        onClick = onNavigateBack,
                        tooltip = stringResource(R.string.action_back),
                    ) {
                        Icon(
                            AppIcons.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                        )
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(Modifier.padding(padding)) {
            item {
                AccountSettingsRow(state = accountState, icon = AppIcons.AccountCircle, onClick = onNavigateToAccount)
            }

            item { SettingsSectionHeader(stringResource(R.string.settings_group_general)) }
            item {
                SettingsNavRow(
                    icon = AppIcons.ColorLens,
                    title = stringResource(R.string.settings_appearance_title),
                    onClick = onNavigateToAppearance,
                )
            }
            item {
                SettingsNavRow(
                    icon = AppIcons.Language,
                    title = stringResource(R.string.settings_languages_title),
                    onClick = onNavigateToLanguages,
                )
            }

            item { SettingsSectionHeader(stringResource(R.string.settings_group_novels)) }
            item {
                SettingsNavRow(
                    icon = AppIcons.LocalLibrary,
                    title = stringResource(R.string.settings_library_title),
                    onClick = onNavigateToLibrary,
                )
            }
            item {
                SettingsNavRow(
                    icon = AppIcons.Refresh,
                    title = stringResource(R.string.settings_library_updates_title),
                    onClick = onNavigateToLibraryUpdates,
                )
            }
            item {
                SettingsNavRow(
                    icon = AppIcons.Explore,
                    title = stringResource(R.string.settings_browse_title),
                    onClick = onNavigateToBrowse,
                )
            }

            item { SettingsSectionHeader(stringResource(R.string.settings_group_reading)) }
            item {
                SettingsNavRow(
                    icon = AppIcons.MenuBook,
                    title = stringResource(R.string.settings_reader_title),
                    onClick = onNavigateToReader,
                )
            }
            item {
                SettingsNavRow(
                    icon = AppIcons.RecordVoiceOver,
                    title = stringResource(R.string.settings_tts_title),
                    onClick = onNavigateToTts,
                )
            }

            item { SettingsSectionHeader(stringResource(R.string.settings_group_data)) }
            item {
                SettingsNavRow(
                    icon = AppIcons.Backup,
                    title = stringResource(R.string.settings_backup_title),
                    onClick = onNavigateToBackup,
                )
            }
            item {
                SettingsNavRow(
                    icon = AppIcons.Storage,
                    title = stringResource(R.string.settings_data_title),
                    onClick = onNavigateToData,
                )
            }
            item {
                SettingsNavRow(
                    icon = AppIcons.Shield,
                    title = stringResource(R.string.settings_privacy_title),
                    onClick = onNavigateToPrivacy,
                )
            }

            if (connectionsViewModel.githubAvailable) {
                item { SettingsSectionHeader(stringResource(R.string.settings_connections_title)) }
                item {
                    SettingsNavRow(
                        icon = AppIcons.GitHubMark,
                        title = stringResource(R.string.connections_github),
                        subtitle = githubLogin?.let { "@$it" },
                        onClick = onNavigateToConnections,
                    )
                }
            }
        }
    }
}
