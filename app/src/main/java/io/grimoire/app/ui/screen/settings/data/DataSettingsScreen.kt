package io.grimoire.app.ui.screen.settings.data

import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.Refresh
import io.grimoire.ui.component.PlainTooltipIconButton
import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import io.grimoire.app.ui.screen.settings.common.SettingsPageScaffold
import io.grimoire.app.ui.screen.settings.common.SettingsSectionHeader
import io.grimoire.app.ui.settings.SettingEntry
import io.grimoire.app.ui.settings.settingAnchor
import io.grimoire.app.ui.settings.titleText
import io.grimoire.app.R
import io.grimoire.app.data.storage.RemovedFiles

private enum class ConfirmTarget { COVER_CACHE, BROWSE_DATA, INSTALLERS }

@Composable
fun DataSettingsScreen(
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: DataSettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    val snackbarHost = remember { SnackbarHostState() }
    var clearFiles by remember { mutableStateOf<RemovedFiles?>(null) }
    var confirm by remember { mutableStateOf<ConfirmTarget?>(null) }

    fun bytes(value: Long) = Formatter.formatShortFileSize(context, value)

    state.message?.let { message ->
        val msg = when (message) {
            DataSettingsMessage.ClearFailed -> stringResource(R.string.data_clear_removed_failed)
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

    SettingsPageScaffold(
        title = stringResource(R.string.settings_data_title),
        onNavigateBack = onNavigateBack,
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbarHost) },
        actions = {
            val label = stringResource(R.string.action_refresh)
            PlainTooltipIconButton(onClick = viewModel::refresh, enabled = !state.busy, tooltip = label) {
                Icon(AppIcons.Refresh, contentDescription = label)
            }
        },
        overlay = { if (state.loading || state.busy) LinearProgressIndicator(Modifier.fillMaxWidth()) },
    ) {
        val b = state.breakdown
        val used = b?.let { bytes(it.files.usedBytes) }
        val usedDescription = used?.let { stringResource(R.string.data_usage_description, it) }
        Column(Modifier.padding(16.dp)) {
            Text(
                // Blank until measured, at the height the number will take.
                text = used ?: " ",
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.semantics { if (usedDescription != null) contentDescription = usedDescription },
            )
            Text(
                text = b?.let { stringResource(R.string.data_storage_summary, bytes(it.deviceFreeBytes)) } ?: " ",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            StorageUsageBar(b, ::bytes, Modifier.padding(top = 16.dp))
        }

        SettingsSectionHeader(stringResource(R.string.data_clearable))
        ClearableRow(
            SettingEntry.CoverCache,
            detail = b?.let { bytes(it.files.coverCacheBytes) },
            enabled = b != null && b.files.coverCacheBytes > 0 && !state.busy,
            onClear = { confirm = ConfirmTarget.COVER_CACHE },
        )
        ClearableRow(
            SettingEntry.BrowseData,
            detail = b?.let { pluralStringResource(R.plurals.data_browse_count, it.browseNovels, it.browseNovels) },
            enabled = b != null && b.browseNovels > 0 && !state.busy,
            onClear = { confirm = ConfirmTarget.BROWSE_DATA },
        )
        ClearableRow(
            SettingEntry.RemovedBooks,
            detail = b?.let { bytes(it.removed.bytes) },
            enabled = b != null && b.removed.bytes > 0 && !state.busy,
            onClear = { clearFiles = b?.removed },
        )
        ClearableRow(
            SettingEntry.InstallerFiles,
            detail = b?.let { bytes(it.files.installerBytes) },
            enabled = b != null && b.installerCount > 0 && !state.busy,
            onClear = { confirm = ConfirmTarget.INSTALLERS },
        )

        SettingsSectionHeader(stringResource(R.string.data_in_use))
        StorageRow(stringResource(R.string.data_chapter_text), b?.let { bytes(it.keptTextBytes) })
        StorageRow(stringResource(R.string.data_chapter_images), b?.let { bytes(it.keptImageBytes) })
        StorageRow(stringResource(R.string.data_book_files), b?.let { bytes(it.keptBookBytes) })
        StorageRow(stringResource(R.string.data_extensions), b?.let { bytes(it.files.privateExtensionsBytes) })
        StorageRow(stringResource(R.string.data_database), b?.let { bytes(it.libraryDataBytes) })
    }

    clearFiles?.let { files ->
        AlertDialog(
            onDismissRequest = { clearFiles = null },
            title = { Text(stringResource(R.string.data_delete_removed_title)) },
            text = { Text(stringResource(R.string.data_clear_removed_message, bytes(files.bytes))) },
            confirmButton = {
                TextButton(onClick = {
                    clearFiles = null
                    viewModel.clearRemovedBooks(files)
                }) { Text(stringResource(R.string.data_delete_files), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { clearFiles = null }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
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
private fun ClearableRow(entry: SettingEntry, detail: String?, enabled: Boolean, onClear: () -> Unit) {
    ListItem(
        headlineContent = { Text(entry.titleText) },
        supportingContent = { Text(detail ?: " ") },
        trailingContent = {
            TextButton(onClick = onClear, enabled = enabled) { Text(stringResource(R.string.action_clear)) }
        },
        modifier = Modifier.settingAnchor(entry),
    )
}

@Composable
private fun StorageRow(title: String, size: String?) {
    ListItem(
        headlineContent = { Text(title) },
        trailingContent = { Text(size.orEmpty(), style = MaterialTheme.typography.bodyMedium) },
    )
}
