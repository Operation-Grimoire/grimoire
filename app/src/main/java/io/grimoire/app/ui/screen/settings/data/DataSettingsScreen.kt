package io.grimoire.app.ui.screen.settings.data

import io.grimoire.ui.icon.*
import android.text.format.Formatter
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import io.grimoire.ui.component.PlainTooltipIconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.ui.screen.settings.common.SettingsSectionHeader
import io.grimoire.app.R

private enum class ConfirmTarget { COVER_CACHE, BROWSE_DATA, INSTALLERS }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DataSettingsScreen(
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: DataSettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    val snackbarHost = remember { SnackbarHostState() }
    var confirm by remember { mutableStateOf<ConfirmTarget?>(null) }

    fun bytes(value: Long) = Formatter.formatShortFileSize(context, value)

    state.message?.let { message ->
        val msg = when (message) {
            DataSettingsMessage.CoverCacheCleared -> stringResource(R.string.data_cover_cache_cleared)
            is DataSettingsMessage.BrowseDataCleared -> pluralStringResource(
                R.plurals.data_browse_cleared,
                message.count,
                message.count,
            )
            is DataSettingsMessage.InstallerFilesCleared -> pluralStringResource(
                R.plurals.data_installers_cleared,
                message.count,
                message.count,
            )
        }
        androidx.compose.runtime.LaunchedEffect(msg) {
            snackbarHost.showSnackbar(msg)
            viewModel.consumeMessage()
        }
    }

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbarHost) },
        topBar = {
            TopAppBar(
                navigationIcon = {
                    PlainTooltipIconButton(onClick = onNavigateBack, tooltip = stringResource(R.string.action_back)) {
                        Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                title = { Text(stringResource(R.string.settings_data_title)) },
                actions = {
                    PlainTooltipIconButton(onClick = viewModel::refresh, enabled = !state.busy, tooltip = stringResource(R.string.action_refresh)) {
                        Icon(AppIcons.Refresh, contentDescription = stringResource(R.string.action_refresh))
                    }
                },
            )
        },
    ) { padding ->
        val b = state.breakdown
        Box(Modifier.padding(padding)) {
            if (state.loading || state.busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            LazyColumn {
                item {
                    Column(Modifier.padding(16.dp)) {
                        Text(
                            // Blank until measured, at the height the number will take.
                            text = b?.let { bytes(it.appTotalBytes) } ?: " ",
                            style = MaterialTheme.typography.headlineMedium,
                        )
                        Text(
                            text = b?.let { stringResource(R.string.data_storage_summary, bytes(it.deviceFreeBytes)) } ?: " ",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                item { SettingsSectionHeader(stringResource(R.string.data_clearable)) }
                item {
                    ClearableRow(
                        title = stringResource(R.string.data_cover_cache),
                        detail = b?.let { bytes(it.coverCacheBytes) },
                        enabled = b != null && b.coverCacheBytes > 0 && !state.busy,
                        onClear = { confirm = ConfirmTarget.COVER_CACHE },
                    )
                }
                item {
                    ClearableRow(
                        title = stringResource(R.string.data_browse),
                        detail = b?.let { pluralStringResource(R.plurals.data_browse_count, it.browseNovels, it.browseNovels) },
                        enabled = b != null && b.browseNovels > 0 && !state.busy,
                        onClear = { confirm = ConfirmTarget.BROWSE_DATA },
                    )
                }
                item {
                    ClearableRow(
                        title = stringResource(R.string.data_installer_files),
                        detail = b?.let { bytes(it.installerBytes) },
                        enabled = b != null && b.installerCount > 0 && !state.busy,
                        onClear = { confirm = ConfirmTarget.INSTALLERS },
                    )
                }

                item { SettingsSectionHeader(stringResource(R.string.data_in_use)) }
                item { StorageRow(stringResource(R.string.data_chapter_text), b?.let { bytes(it.downloadedTextBytes) }) }
                item { StorageRow(stringResource(R.string.data_chapter_images), b?.let { bytes(it.downloadedImageBytes) }) }
                item { StorageRow(stringResource(R.string.data_book_files), b?.let { bytes(it.bookFileBytes) }) }
                item { StorageRow(stringResource(R.string.data_extensions), b?.let { bytes(it.privateExtensionsBytes) }) }
                item { StorageRow(stringResource(R.string.data_database), b?.let { bytes(it.databaseBytes) }) }
            }
        }
    }

    confirm?.let { target ->
        val action = stringResource(
            when (target) {
                ConfirmTarget.COVER_CACHE -> R.string.data_clear_cover_action
                ConfirmTarget.BROWSE_DATA -> R.string.data_clear_browse_action
                ConfirmTarget.INSTALLERS -> R.string.data_clear_installer_action
            },
        )
        val (title, body, onConfirm) = when (target) {
            ConfirmTarget.COVER_CACHE -> Triple(
                stringResource(R.string.data_clear_cover_title),
                stringResource(R.string.data_clear_cover_message),
                viewModel::clearCoverCache,
            )
            ConfirmTarget.BROWSE_DATA -> Triple(
                stringResource(R.string.data_clear_browse_title),
                stringResource(R.string.data_clear_browse_message),
                viewModel::clearBrowseData,
            )
            ConfirmTarget.INSTALLERS -> Triple(
                stringResource(R.string.data_clear_installer_title),
                stringResource(R.string.data_clear_installer_message),
                viewModel::clearInstallerFiles,
            )
        }
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(title) },
            text = { Text(body) },
            confirmButton = {
                TextButton(onClick = {
                    onConfirm()
                    confirm = null
                }) { Text(action) }
            },
            dismissButton = {
                TextButton(onClick = { confirm = null }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}

/** Something the user can clear. A null [detail] means it is still being measured. */
@Composable
private fun ClearableRow(title: String, detail: String?, enabled: Boolean, onClear: () -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(detail ?: " ") },
        trailingContent = {
            TextButton(onClick = onClear, enabled = enabled) { Text(stringResource(R.string.action_clear)) }
        },
    )
}

@Composable
private fun StorageRow(title: String, size: String?) {
    ListItem(
        headlineContent = { Text(title) },
        trailingContent = { Text(size.orEmpty(), style = MaterialTheme.typography.bodyMedium) },
    )
}
