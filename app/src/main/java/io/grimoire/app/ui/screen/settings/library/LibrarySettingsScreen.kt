package io.grimoire.app.ui.screen.settings.library

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.data.preferences.LibraryDisplayMode
import io.grimoire.app.ui.screen.settings.SettingsViewModel
import io.grimoire.app.ui.screen.settings.common.SettingsControlRow
import io.grimoire.app.ui.screen.settings.common.SettingsPageScaffold
import io.grimoire.app.ui.screen.settings.common.SettingsSectionHeader
import io.grimoire.app.ui.settings.SettingEntry
import io.grimoire.app.ui.settings.SettingsNavRow
import io.grimoire.app.ui.settings.SettingsSwitchRow
import io.grimoire.ui.component.sheet.SingleChoiceSegmented

@Composable
fun LibrarySettingsScreen(
    onNavigateBack: () -> Unit,
    onNavigateToHiddenCategories: () -> Unit,
    viewModel: SettingsViewModel,
    modifier: Modifier = Modifier,
) {
    val displayMode by viewModel.libraryDisplayMode.collectAsState()
    val gridColumns by viewModel.libraryGridColumns.collectAsState()
    val showAllTab by viewModel.libraryShowAllTab.collectAsState()
    val includeLockedInTotals by viewModel.libraryIncludeLockedInTotals.collectAsState()
    val showUnreadBadge by viewModel.libraryShowUnreadBadge.collectAsState()
    val showReadBadge by viewModel.libraryShowReadBadge.collectAsState()
    val showDownloadedBadge by viewModel.libraryShowDownloadedBadge.collectAsState()
    val showLockedBadge by viewModel.libraryShowLockedBadge.collectAsState()
    val showRatingBadge by viewModel.libraryShowRatingBadge.collectAsState()
    val showEpubBadge by viewModel.libraryShowEpubBadge.collectAsState()

    SettingsPageScaffold(stringResource(R.string.settings_library_title), onNavigateBack, modifier) {
        SettingsSectionHeader(stringResource(R.string.settings_section_display))
        SettingsControlRow(SettingEntry.LibraryLayout) {
            SingleChoiceSegmented(
                options = LibraryDisplayMode.entries,
                selected = displayMode,
                onSelect = { viewModel.setLibraryDisplayMode(it) },
                label = { mode ->
                    stringResource(
                        when (mode) {
                            LibraryDisplayMode.GRID -> R.string.settings_display_grid
                            LibraryDisplayMode.LIST -> R.string.settings_display_list
                        },
                    )
                },
                showSelectedIcon = true,
                contentPadding = PaddingValues(0.dp),
            )
        }
        AnimatedVisibility(visible = displayMode == LibraryDisplayMode.GRID) {
            SettingsControlRow(SettingEntry.LibraryColumns) {
                SingleChoiceSegmented(
                    options = listOf(2, 3, 4, 5),
                    selected = gridColumns,
                    onSelect = { viewModel.setLibraryGridColumns(it) },
                    label = { "$it" },
                    showSelectedIcon = true,
                    contentPadding = PaddingValues(0.dp),
                )
            }
        }

        SettingsSectionHeader(stringResource(R.string.settings_section_organization))
        SettingsSwitchRow(SettingEntry.AllTab, showAllTab, { viewModel.setLibraryShowAllTab(it) })
        SettingsNavRow(SettingEntry.HiddenCategories, onNavigateToHiddenCategories)

        SettingsSectionHeader(stringResource(R.string.library_settings_section_counts))
        SettingsSwitchRow(SettingEntry.LockedTotals, includeLockedInTotals, { viewModel.setLibraryIncludeLockedInTotals(it) })

        SettingsSectionHeader(stringResource(R.string.library_settings_section_badges))
        SettingsSwitchRow(SettingEntry.UnreadBadge, showUnreadBadge, { viewModel.setLibraryShowUnreadBadge(it) })
        SettingsSwitchRow(SettingEntry.ReadBadge, showReadBadge, { viewModel.setLibraryShowReadBadge(it) })
        SettingsSwitchRow(SettingEntry.DownloadedBadge, showDownloadedBadge, { viewModel.setLibraryShowDownloadedBadge(it) })
        SettingsSwitchRow(SettingEntry.LockedBadge, showLockedBadge, { viewModel.setLibraryShowLockedBadge(it) })
        SettingsSwitchRow(SettingEntry.RatingBadge, showRatingBadge, { viewModel.setLibraryShowRatingBadge(it) })
        SettingsSwitchRow(SettingEntry.EpubBadge, showEpubBadge, { viewModel.setLibraryShowEpubBadge(it) })
    }
}
