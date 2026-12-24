package io.grimoire.app.ui.screen.settings.browse

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.data.preferences.BrowseDisplayMode
import io.grimoire.app.data.preferences.ExtensionInstallerMode
import io.grimoire.app.ui.screen.settings.SettingsViewModel
import io.grimoire.app.ui.screen.settings.common.SettingsControlRow
import io.grimoire.app.ui.screen.settings.common.SettingsPageScaffold
import io.grimoire.app.ui.screen.settings.common.SettingsSectionHeader
import io.grimoire.app.ui.settings.SettingEntry
import io.grimoire.app.ui.settings.SettingsSwitchRow
import io.grimoire.ui.component.sheet.SingleChoiceSegmented

@Composable
fun BrowseSettingsScreen(
    onNavigateBack: () -> Unit,
    viewModel: SettingsViewModel,
    modifier: Modifier = Modifier,
) {
    val displayMode by viewModel.browseDisplayMode.collectAsState()
    val gridColumns by viewModel.browseGridColumns.collectAsState()
    val showNovelUpdates by viewModel.browseShowNovelUpdates.collectAsState()
    val showNovelUpdatesDetails by viewModel.novelUpdatesEnabled.collectAsState()
    val duplicatePinned by viewModel.browseDuplicatePinned.collectAsState()
    val extensionInstallerMode by viewModel.extensionInstallerMode.collectAsState()

    SettingsPageScaffold(stringResource(R.string.settings_browse_title), onNavigateBack, modifier) {
        SettingsControlRow(SettingEntry.BrowseLayout) {
            SingleChoiceSegmented(
                options = BrowseDisplayMode.entries,
                selected = displayMode,
                onSelect = { viewModel.setBrowseDisplayMode(it) },
                label = { mode ->
                    stringResource(
                        when (mode) {
                            BrowseDisplayMode.GRID -> R.string.settings_display_grid
                            BrowseDisplayMode.LIST -> R.string.settings_display_list
                        },
                    )
                },
                showSelectedIcon = true,
                contentPadding = PaddingValues(0.dp),
            )
        }
        AnimatedVisibility(visible = displayMode == BrowseDisplayMode.GRID) {
            SettingsControlRow(SettingEntry.BrowseColumns) {
                SingleChoiceSegmented(
                    options = listOf(2, 3, 4),
                    selected = gridColumns,
                    onSelect = { viewModel.setBrowseGridColumns(it) },
                    label = { "$it" },
                    showSelectedIcon = true,
                    contentPadding = PaddingValues(0.dp),
                )
            }
        }

        SettingsSwitchRow(SettingEntry.PinnedInGroups, duplicatePinned, { viewModel.setBrowseDuplicatePinned(it) })
        SettingsSwitchRow(
            SettingEntry.PrivateExtensions,
            subtitle = stringResource(R.string.browse_settings_private_extensions_summary),
            checked = extensionInstallerMode == ExtensionInstallerMode.PRIVATE,
            onCheckedChange = { enabled ->
                viewModel.setExtensionInstallerMode(
                    if (enabled) ExtensionInstallerMode.PRIVATE else ExtensionInstallerMode.SYSTEM,
                )
            },
        )

        SettingsSectionHeader(stringResource(R.string.settings_novelupdates_title))
        SettingsSwitchRow(SettingEntry.NovelUpdatesOnBrowse, showNovelUpdates, { viewModel.setBrowseShowNovelUpdates(it) })
        SettingsSwitchRow(
            SettingEntry.NovelUpdatesOnNovels,
            subtitle = stringResource(R.string.nu_settings_show_section_summary),
            checked = showNovelUpdatesDetails,
            onCheckedChange = { viewModel.setNovelUpdatesEnabled(it) },
        )
    }
}
