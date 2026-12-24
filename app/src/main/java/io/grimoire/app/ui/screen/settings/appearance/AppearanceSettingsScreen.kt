package io.grimoire.app.ui.screen.settings.appearance

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.grimoire.app.R
import io.grimoire.app.ui.screen.settings.SettingsViewModel
import io.grimoire.app.ui.screen.settings.common.SettingsControlRow
import io.grimoire.app.ui.screen.settings.common.SettingsPageScaffold
import io.grimoire.app.ui.settings.SettingEntry
import io.grimoire.app.ui.settings.SettingsSwitchRow
import io.grimoire.app.ui.settings.settingAnchor
import io.grimoire.app.ui.settings.titleText
import io.grimoire.ui.component.ColorThemePicker
import io.grimoire.ui.component.ThemeModeSegmentedRow
import io.grimoire.ui.theme.ThemeMode

@Composable
fun AppearanceSettingsScreen(
    onNavigateBack: () -> Unit,
    viewModel: SettingsViewModel,
    modifier: Modifier = Modifier,
) {
    val themeMode by viewModel.themeMode.collectAsState()
    val useDynamicColor by viewModel.useDynamicColor.collectAsState()
    val colorTheme by viewModel.colorTheme.collectAsState()
    val renderSynopsisLinks by viewModel.renderSynopsisLinks.collectAsState()
    val hapticsEnabled by viewModel.hapticsEnabled.collectAsState()

    SettingsPageScaffold(stringResource(R.string.settings_appearance_title), onNavigateBack, modifier) {
        SettingsControlRow(SettingEntry.Theme) {
            ThemeModeSegmentedRow(selected = themeMode, onSelected = viewModel::setThemeMode)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            SettingsSwitchRow(
                SettingEntry.DynamicColor,
                subtitle = stringResource(R.string.appearance_dynamic_color_summary),
                checked = useDynamicColor,
                onCheckedChange = { viewModel.setDynamicColor(it) },
            )
        }

        val systemDark = isSystemInDarkTheme()
        ColorThemePicker(
            title = SettingEntry.AppColorTheme.titleText,
            selected = colorTheme,
            enabled = !useDynamicColor || Build.VERSION.SDK_INT < Build.VERSION_CODES.S,
            darkPreview = themeMode == ThemeMode.DARK || (themeMode == ThemeMode.SYSTEM && systemDark),
            onSelected = viewModel::setColorTheme,
            modifier = Modifier.settingAnchor(SettingEntry.AppColorTheme),
        )

        SettingsSwitchRow(
            SettingEntry.SynopsisLinks,
            subtitle = stringResource(R.string.appearance_synopsis_links_summary),
            checked = renderSynopsisLinks,
            onCheckedChange = { viewModel.setRenderSynopsisLinks(it) },
        )
        SettingsSwitchRow(
            SettingEntry.Haptics,
            subtitle = stringResource(R.string.behavior_haptics_summary),
            checked = hapticsEnabled,
            onCheckedChange = { viewModel.setHapticsEnabled(it) },
        )
    }
}
