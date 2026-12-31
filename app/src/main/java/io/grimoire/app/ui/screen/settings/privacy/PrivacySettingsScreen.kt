package io.grimoire.app.ui.screen.settings.privacy

import io.grimoire.app.ui.settings.SettingsNavRow
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.R
import io.grimoire.app.ui.screen.settings.common.SettingsPageScaffold
import io.grimoire.app.ui.settings.SettingEntry
import io.grimoire.app.ui.settings.SettingsSwitchRow

@Composable
fun PrivacySettingsScreen(
    onNavigateBack: () -> Unit,
    onNavigateToHiddenCategories: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: PrivacySettingsViewModel = hiltViewModel(),
) {
    val crashReports by viewModel.crashReportsEnabled.collectAsState()
    val usageAnalytics by viewModel.usageAnalyticsEnabled.collectAsState()

    val showHiddenCategories by viewModel.showHiddenCategories.collectAsState()

    SettingsPageScaffold(stringResource(R.string.settings_privacy_title), onNavigateBack, modifier) {
        // Where hidden categories are unlocked, for who looks for it here.
        if (showHiddenCategories) SettingsNavRow(SettingEntry.HiddenCategories, onClick = onNavigateToHiddenCategories)
        Text(
            stringResource(R.string.privacy_diagnostics_note),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        SettingsSwitchRow(
            SettingEntry.CrashReports,
            subtitle = stringResource(R.string.privacy_crash_reports_summary),
            checked = crashReports,
            onCheckedChange = { viewModel.setCrashReports(it) },
        )
        SettingsSwitchRow(
            SettingEntry.UsageAnalytics,
            subtitle = stringResource(R.string.privacy_usage_analytics_summary),
            checked = usageAnalytics,
            onCheckedChange = { viewModel.setUsageAnalytics(it) },
        )
    }
}
