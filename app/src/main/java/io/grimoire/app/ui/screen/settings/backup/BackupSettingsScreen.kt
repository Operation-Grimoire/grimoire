package io.grimoire.app.ui.screen.settings.backup

import androidx.lifecycle.compose.LifecycleResumeEffect
import io.grimoire.app.data.backup.BackupError
import io.grimoire.app.data.backup.incompleteSummary
import io.grimoire.app.data.backup.reviewSummary
import io.grimoire.app.ui.screen.settings.TimeOfDayRow
import io.grimoire.app.ui.screen.settings.LastRunRow
import io.grimoire.app.ui.screen.settings.common.SettingsPageScaffold
import io.grimoire.app.ui.screen.settings.common.SettingsSectionHeader
import io.grimoire.app.ui.settings.SettingEntry
import io.grimoire.app.ui.settings.SettingsSwitchRow
import io.grimoire.app.ui.settings.SettingsValueRow
import io.grimoire.app.ui.settings.settingAnchor
import io.grimoire.app.ui.settings.titleText
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.platform.LocalResources
import io.grimoire.app.data.backup.restoredCounts
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.ui.screen.settings.IntervalSelector
import io.grimoire.app.ui.screen.settings.TimeOfDayPickerDialog
import io.grimoire.app.ui.screen.settings.intervalSummary
import io.grimoire.app.R
import io.grimoire.app.ui.component.launchPicker
import kotlinx.coroutines.launch

@Composable
fun BackupSettingsScreen(
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: BackupSettingsViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val folder by viewModel.folder.collectAsState()
    val enabled by viewModel.enabled.collectAsState()
    val intervalCount by viewModel.intervalCount.collectAsState()
    val intervalUnit by viewModel.intervalUnit.collectAsState()
    val preferredMinutes by viewModel.preferredTimeOfDayMinutes.collectAsState()
    val onlyOnWifi by viewModel.onlyOnWifi.collectAsState()
    val requiresCharging by viewModel.requiresCharging.collectAsState()
    val lastAutoBackupAt by viewModel.lastAutoBackupAt.collectAsState()
    val lastAutoBackupSuccess by viewModel.lastAutoBackupSuccess.collectAsState()
    val lastAutoBackupMessage by viewModel.lastAutoBackupMessage.collectAsState()
    val uiState by viewModel.ui.collectAsState()

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val pickerMissingMessage = stringResource(R.string.file_picker_missing)
    val showPickerMissing: () -> Unit = {
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(pickerMissingMessage)
        }
    }

    var pendingRestoreUri by remember { mutableStateOf<Uri?>(null) }
    var pickerMode by rememberSaveable { mutableStateOf(FolderPickerMode.SELECT_ONLY) }
    var showTimePicker by remember { mutableStateOf(false) }

    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            when (pickerMode) {
                FolderPickerMode.SELECT_ONLY -> viewModel.setFolderUri(uri.toString())
                FolderPickerMode.BACKUP_NOW -> {
                    viewModel.setFolderUri(uri.toString())
                    viewModel.backupNow(uri)
                }
                FolderPickerMode.ENABLE_AUTOMATIC -> viewModel.enableWithFolder(uri.toString())
            }
        }
    }
    val chooseFolder: (FolderPickerMode) -> Unit = { mode ->
        pickerMode = mode
        folderPicker.launchPicker(
            folder?.uri?.takeIf { it.isNotBlank() }?.toUri() ?: defaultInitialUri(),
            onMissing = showPickerMissing,
        )
    }

    LifecycleResumeEffect(viewModel) {
        viewModel.recheckFolder()
        onPauseOrDispose {}
    }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            pendingRestoreUri = uri
        }
    }

    val eventMessage = when (val event = uiState.event) {
        is BackupUiEvent.Saved -> pluralStringResource(
            R.plurals.backup_saved,
            event.novelCount,
            event.fileName,
            event.novelCount,
        )
        is BackupUiEvent.Restored -> if (event.pendingSettings != null) null
            else LocalResources.current.restoredCounts(event.novelCount, event.chapterCount, event.reviewed)
        is BackupUiEvent.Error -> stringResource(event.error.messageRes)
        is BackupUiEvent.Confirm, null -> null
    }
    LaunchedEffect(uiState.event, eventMessage) {
        val msg = eventMessage
        if (msg != null) {
            snackbarHostState.showSnackbar(msg)
            viewModel.consumeEvent()
        }
    }

    SettingsPageScaffold(
        title = stringResource(R.string.settings_backup_title),
        onNavigateBack = onNavigateBack,
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) {
        Text(
            text = stringResource(R.string.backup_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )

        val current = folder
        val folderMissing = current != null && current.uri.isNotBlank() && !current.usable
        SettingsValueRow(
            SettingEntry.BackupFolder,
            value = when {
                current == null -> null
                current.uri.isBlank() -> stringResource(R.string.backup_folder_not_selected)
                folderMissing -> stringResource(R.string.backup_folder_unavailable)
                else -> displayFolderName(current.uri)
            },
            valueDescription = if (folderMissing) stringResource(R.string.backup_folder_inaccessible) else null,
            valueIsError = folderMissing,
            onClick = { chooseFolder(FolderPickerMode.SELECT_ONLY) },
        )

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Button(
                onClick = {
                    if (current?.usable == true) {
                        viewModel.backupNow(current.uri.toUri())
                    } else {
                        chooseFolder(FolderPickerMode.BACKUP_NOW)
                    }
                },
                enabled = !uiState.running && current != null,
                modifier = Modifier.weight(1f).settingAnchor(SettingEntry.BackUpNow),
            ) { Text(SettingEntry.BackUpNow.titleText) }
            OutlinedButton(
                onClick = {
                    filePicker.launchPicker(
                        arrayOf("application/gzip", "application/json", "application/octet-stream", "*/*"),
                        onMissing = showPickerMissing,
                    )
                },
                enabled = !uiState.running,
                modifier = Modifier.weight(1f).settingAnchor(SettingEntry.RestoreBackup),
            ) { Text(SettingEntry.RestoreBackup.titleText) }
        }

        RecoveryCopy(snackbarHostState, showPickerMissing)

        SettingsSectionHeader(stringResource(R.string.backup_scheduled))
        val needsFolder = enabled && current?.usable == false
        SettingsSwitchRow(
            SettingEntry.AutomaticBackup,
            subtitle = when {
                needsFolder -> stringResource(R.string.backup_choose_folder)
                enabled -> stringResource(R.string.schedule_runs_every, intervalSummary(intervalCount, intervalUnit))
                else -> null
            },
            subtitleIsError = needsFolder,
            checked = enabled,
            onCheckedChange = { turnOn ->
                if (turnOn && current?.usable != true) {
                    chooseFolder(FolderPickerMode.ENABLE_AUTOMATIC)
                } else {
                    viewModel.setEnabled(turnOn)
                }
            },
        )

        if (enabled) {
            IntervalSelector(
                count = intervalCount,
                unit = intervalUnit,
                onCountChange = viewModel::setIntervalCount,
                onUnitChange = viewModel::setIntervalUnit,
            )
            TimeOfDayRow(minutes = preferredMinutes, onClick = { showTimePicker = true })
            SettingsSwitchRow(SettingEntry.BackupOnWifi, onlyOnWifi, { viewModel.setOnlyOnWifi(it) })
            SettingsSwitchRow(SettingEntry.BackupWhileCharging, requiresCharging, { viewModel.setRequiresCharging(it) })
        }

        if (lastAutoBackupAt != 0L) {
            LastRunRow(
                title = stringResource(R.string.backup_last_automatic),
                at = lastAutoBackupAt,
                failure = if (lastAutoBackupSuccess) {
                    LocalResources.current.incompleteSummary(lastAutoBackupMessage)
                } else {
                    stringResource(BackupError.ofStored(lastAutoBackupMessage).messageRes)
                },
            )
        }
    }

    (uiState.event as? BackupUiEvent.Confirm)?.let { event ->
        ConfirmIncompleteBackup(event.omitted, viewModel::consumeEvent) { viewModel.backupNow(event.folder, event.omitted) }
    }

    val restored = uiState.event as? BackupUiEvent.Restored
    if (restored?.pendingSettings != null) {
        AlertDialog(
            onDismissRequest = viewModel::consumeEvent,
            text = {
                Text(stringResource(R.string.restore_settings_failed) + LocalResources.current.reviewSummary(restored.reviewed))
            },
            confirmButton = {
                Button(onClick = { viewModel.retrySettings() }) { Text(stringResource(R.string.restore_retry_settings)) }
            },
            dismissButton = {
                OutlinedButton(onClick = viewModel::consumeEvent) { Text(stringResource(R.string.action_close)) }
            },
        )
    }

    pendingRestoreUri?.let { uri ->
        AlertDialog(
            onDismissRequest = { pendingRestoreUri = null },
            title = { Text(stringResource(R.string.backup_restore_title)) },
            text = {
                Text(stringResource(R.string.backup_restore_message))
            },
            confirmButton = {
                Button(onClick = {
                    pendingRestoreUri = null
                    viewModel.restoreFrom(uri)
                }) { Text(SettingEntry.RestoreBackup.titleText) }
            },
            dismissButton = {
                OutlinedButton(onClick = { pendingRestoreUri = null }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }

    if (showTimePicker) {
        TimeOfDayPickerDialog(
            initialHour = preferredMinutes / 60,
            initialMinute = preferredMinutes % 60,
            onConfirm = { hour, minute ->
                viewModel.setPreferredTimeOfDay(hour, minute)
                showTimePicker = false
            },
            onDismiss = { showTimePicker = false },
        )
    }
}

private enum class FolderPickerMode { SELECT_ONLY, BACKUP_NOW, ENABLE_AUTOMATIC }

private fun displayFolderName(uri: String): String = runCatching {
    val parsed = uri.toUri()
    val last = parsed.lastPathSegment.orEmpty()
    last.substringAfterLast(':').ifBlank { last }.ifBlank { uri }
}.getOrDefault(uri)

private fun defaultInitialUri(): Uri? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
    // Point the SAF picker at the Downloads folder by default.
    return "content://com.android.externalstorage.documents/document/primary%3ADownload".toUri()
}

@Composable
internal fun ConfirmIncompleteBackup(omitted: Int, cancel: () -> Unit, save: () -> Unit) {
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text(stringResource(R.string.backup_incomplete_title)) },
        text = { Text(stringResource(R.string.backup_incomplete_question, omitted)) },
        confirmButton = { Button(onClick = save) { Text(stringResource(R.string.backup_save_rest)) } },
        dismissButton = { OutlinedButton(onClick = cancel) { Text(stringResource(R.string.action_cancel)) } },
    )
}
