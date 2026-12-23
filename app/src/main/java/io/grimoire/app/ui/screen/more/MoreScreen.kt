package io.grimoire.app.ui.screen.more

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.R
import io.grimoire.app.ui.screen.settings.common.SettingsSwitchRow
import io.grimoire.ui.icon.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MoreScreen(
    viewModel: MoreViewModel = hiltViewModel(),
    onNavigateToTasks: () -> Unit,
    onNavigateToUpdates: () -> Unit,
    onNavigateToHistory: () -> Unit,
    onNavigateToWarnings: () -> Unit,
    onNavigateToDownloads: () -> Unit,
    onNavigateToStatistics: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onNavigateToTours: () -> Unit,
    onNavigateToAbout: () -> Unit,
) {
    val counts by viewModel.counts.collectAsState()
    val incognito by viewModel.incognito.collectAsState()

    Scaffold(
        // The app-level Scaffold already reserves the bottom-nav inset; without this
        // the inner Scaffold reserves it again, leaving an empty gap at the bottom.
        contentWindowInsets = WindowInsets(0),
        topBar = { TopAppBar(title = { Text(stringResource(R.string.more_title)) }) },
    ) { padding ->
        LazyColumn(modifier = Modifier.padding(padding)) {
            item {
                SettingsSwitchRow(
                    title = stringResource(R.string.more_incognito),
                    icon = AppIcons.VisibilityOff,
                    checked = incognito,
                    onCheckedChange = { viewModel.toggleIncognito() },
                )
            }

            item { GroupSpace() }
            item {
                val subscribed = counts?.subscribedUpdates ?: 0
                val updates = counts?.updates ?: 0
                MoreRow(
                    title = stringResource(R.string.more_updates),
                    icon = if (subscribed > 0) AppIcons.NewReleases else AppIcons.Inbox,
                    subtitle = when {
                        subscribed > 0 ->
                            pluralStringResource(R.plurals.more_subscribed_updates_summary, subscribed, subscribed)
                        updates > 0 -> pluralStringResource(R.plurals.more_updates_summary, updates, updates)
                        else -> null
                    },
                    onClick = onNavigateToUpdates,
                )
            }
            val issues = counts?.updateIssues ?: 0
            if (issues > 0) {
                item {
                    MoreRow(
                        title = stringResource(R.string.update_issues_title),
                        icon = AppIcons.WarningAmber,
                        iconTint = MaterialTheme.colorScheme.error,
                        subtitle = pluralStringResource(R.plurals.more_update_warnings_summary, issues, issues),
                        onClick = onNavigateToWarnings,
                    )
                }
            }
            item { MoreRow(stringResource(R.string.more_history), AppIcons.History, onNavigateToHistory) }
            item {
                val active = counts?.activeDownloads ?: 0
                MoreRow(
                    title = stringResource(R.string.more_downloads),
                    icon = AppIcons.Download,
                    subtitle = if (active > 0) {
                        pluralStringResource(R.plurals.more_downloads_in_progress, active, active)
                    } else {
                        null
                    },
                    onClick = onNavigateToDownloads,
                )
            }
            item { MoreRow(stringResource(R.string.more_tasks), AppIcons.PendingActions, onNavigateToTasks) }
            item { MoreRow(stringResource(R.string.more_statistics), AppIcons.BarChart, onNavigateToStatistics) }

            item { GroupSpace() }
            item { MoreRow(stringResource(R.string.settings_title), AppIcons.Settings, onNavigateToSettings) }
            item { MoreRow(stringResource(R.string.more_tours), AppIcons.Explore, onNavigateToTours) }
            item { MoreRow(stringResource(R.string.more_about), AppIcons.Info, onNavigateToAbout) }
        }
    }
}

@Composable
private fun GroupSpace() = Spacer(Modifier.height(24.dp))

/** [subtitle] is only for something new or wrong. A row that needs no attention shows its name alone. */
@Composable
private fun MoreRow(
    title: String,
    icon: ImageVector,
    onClick: () -> Unit,
    subtitle: String? = null,
    iconTint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = subtitle?.let { { Text(it) } },
        leadingContent = { Icon(icon, contentDescription = null, tint = iconTint) },
        modifier = Modifier.clickable(onClick = onClick),
    )
}
