package io.grimoire.app.ui.screen.more

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.grimoire.app.R
import io.grimoire.app.ui.settings.SettingEntry
import io.grimoire.app.ui.settings.SettingsNavRow
import io.grimoire.app.ui.settings.SettingsNoticeRow
import io.grimoire.app.ui.settings.SettingsSearchButton
import io.grimoire.app.ui.settings.SettingsSwitchRow
import io.grimoire.app.ui.settings.settingAnchor
import io.grimoire.app.ui.settings.settingsSearchButtonSpace
import io.grimoire.app.ui.settings.titleText
import io.grimoire.ui.icon.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MoreScreen(
    viewModel: MoreViewModel = hiltViewModel(),
    onNavigateToUpdates: () -> Unit,
    onNavigateToHistory: () -> Unit,
    onNavigateToDownloads: () -> Unit,
    onNavigateToStatistics: () -> Unit,
    onNavigateToAccount: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onNavigateToAbout: () -> Unit,
    onSearch: () -> Unit,
) {
    val pause by viewModel.pause.collectAsStateWithLifecycle()
    val tiles by viewModel.tiles.collectAsStateWithLifecycle()
    val incognito by viewModel.incognito.collectAsStateWithLifecycle()

    Scaffold(
        // The app-level Scaffold already reserves the bottom-nav inset; without this
        // the inner Scaffold reserves it again, leaving an empty gap at the bottom.
        contentWindowInsets = WindowInsets(0),
        topBar = { TopAppBar(title = { Text(stringResource(R.string.more_title)) }) },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(TILE_GAP),
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                ) {
                    TileRow { tile ->
                        val failing = tiles?.failingNovels ?: 0
                        MoreTile(
                            SettingEntry.Updates, AppIcons.Inbox, tiles?.updates, onNavigateToUpdates, tile,
                            warning = if (failing > 0) pluralStringResource(R.plurals.updates_not_updating, failing, failing) else null,
                        )
                        MoreTile(SettingEntry.History, AppIcons.History, tiles?.history, onNavigateToHistory, tile)
                    }
                    TileRow { tile ->
                        MoreTile(SettingEntry.Downloads, AppIcons.Download, tiles?.downloads, onNavigateToDownloads, tile)
                        MoreTile(SettingEntry.Statistics, AppIcons.BarChart, tiles?.statistics, onNavigateToStatistics, tile)
                    }
                }
                SettingsSwitchRow(
                    SettingEntry.Incognito,
                    checked = incognito,
                    onCheckedChange = { viewModel.toggleIncognito() },
                    subtitle = stringResource(R.string.more_incognito_summary),
                    icon = AppIcons.VisibilityOff,
                )
                Spacer(Modifier.height(24.dp))
                pause?.let {
                    SettingsNoticeRow(
                        entry = SettingEntry.Account,
                        notice = stringResource(it),
                        icon = AppIcons.PauseCircle,
                        onClick = onNavigateToAccount,
                    )
                }
                SettingsNavRow(SettingEntry.Settings, onNavigateToSettings, icon = AppIcons.Settings)
                SettingsNavRow(SettingEntry.About, onNavigateToAbout, icon = AppIcons.Info)
                Spacer(Modifier.height(settingsSearchButtonSpace()))
            }
            SettingsSearchButton(onSearch, Modifier.align(Alignment.BottomCenter))
        }
    }
}

/** Two tiles as high as the higher one, for a name that wraps. [content] gives each the modifier it gets. */
@Composable
private fun TileRow(content: @Composable (Modifier) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(TILE_GAP), modifier = Modifier.height(IntrinsicSize.Min)) {
        content(Modifier.weight(1f).fillMaxHeight())
    }
}

/** The line for [status] is always there, blank or not, so the tile keeps its height while the page loads. */
@Composable
private fun MoreTile(
    entry: SettingEntry,
    icon: ImageVector,
    status: TileStatus?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    warning: String? = null,
) {
    val shape = MaterialTheme.shapes.large
    // With very large text a status may need a second line. It is reserved for every tile, used or not.
    val statusLines = if (LocalDensity.current.fontScale > 1.3f) 2 else 1
    val spoken = status?.spoken()
    Surface(
        onClick = onClick,
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainer,
        // Clipped first, so the tint of a found tile follows its corners.
        modifier = modifier.clip(shape).settingAnchor(entry).semantics { role = Role.Button },
    ) {
        Box(Modifier.padding(12.dp)) {
            Column {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text(entry.titleText, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(top = 12.dp))
                Text(
                    text = status?.text().orEmpty(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    minLines = statusLines,
                    maxLines = statusLines,
                    overflow = TextOverflow.Ellipsis,
                    modifier = if (spoken == null) Modifier else Modifier.semantics { contentDescription = spoken },
                )
            }
            if (warning != null) {
                Icon(
                    AppIcons.WarningAmber,
                    contentDescription = warning,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.align(Alignment.TopEnd),
                )
            }
        }
    }
}

@Composable
private fun TileStatus.text(): String = when (this) {
    is TileStatus.Count -> pluralStringResource(text, count, count)
    is TileStatus.Words -> stringResource(text)
    is TileStatus.ReadOn -> stringResource(
        R.string.more_history_on,
        // Leaves out the year while it is this one.
        DateUtils.formatDateTime(LocalContext.current, time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH),
    )
}

@Composable
private fun TileStatus.spoken(): String? =
    if (this is TileStatus.Count && spoken != null) pluralStringResource(spoken, count, count) else null

private val TILE_GAP = 8.dp
