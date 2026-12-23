package io.grimoire.app.ui.screen.settings.privacy

import androidx.compose.material3.MaterialTheme
import io.grimoire.app.ui.screen.settings.common.SettingsSwitchRow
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
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.R
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.ArrowBack

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PrivacySettingsScreen(
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: PrivacySettingsViewModel = hiltViewModel(),
) {
    val crashReports by viewModel.crashReportsEnabled.collectAsState()
    val usageAnalytics by viewModel.usageAnalyticsEnabled.collectAsState()

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                navigationIcon = {
                    PlainTooltipIconButton(onClick = onNavigateBack, tooltip = stringResource(R.string.action_back)) {
                        Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                title = { Text(stringResource(R.string.settings_privacy_title)) },
            )
        },
    ) { padding ->
        LazyColumn(Modifier.padding(padding)) {
            item {
                Text(
                    stringResource(R.string.privacy_diagnostics_note),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            item {
                SettingsSwitchRow(
                    title = stringResource(R.string.privacy_crash_reports),
                    subtitle = stringResource(R.string.privacy_crash_reports_summary),
                    checked = crashReports,
                    onCheckedChange = { viewModel.setCrashReports(it) },
                )
            }
            item {
                SettingsSwitchRow(
                    title = stringResource(R.string.privacy_usage_analytics),
                    subtitle = stringResource(R.string.privacy_usage_analytics_summary),
                    checked = usageAnalytics,
                    onCheckedChange = { viewModel.setUsageAnalytics(it) },
                )
            }
        }
    }
}
