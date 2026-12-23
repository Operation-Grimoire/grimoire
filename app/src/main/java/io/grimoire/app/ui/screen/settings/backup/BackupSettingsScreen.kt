package io.grimoire.app.ui.screen.settings.backup

import androidx.lifecycle.compose.LifecycleResumeEffect
import io.grimoire.app.data.backup.BackupError
import io.grimoire.app.ui.screen.settings.TimeOfDayRow
import io.grimoire.app.ui.screen.settings.LastRunRow
import io.grimoire.app.ui.screen.settings.common.SettingsSwitchRow
import io.grimoire.app.ui.screen.settings.common.SettingsNavRow
import io.grimoire.app.ui.screen.settings.common.SettingsSectionHeader
import io.grimoire.ui.icon.*
import android.content.Intent
import io.grimoire.ui.component.PlainTooltipIconButton
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.ui.screen.settings.IntervalSelector
import io.grimoire.app.ui.screen.settings.TimeOfDayPickerDialog
import io.grimoire.app.ui.screen.settings.intervalSummary
import io.grimoire.app.R
import io.grimoire.app.ui.component.launchPicker
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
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
        is BackupUiEvent.Restored -> pluralStringResource(
            R.plurals.backup_restored,
            event.novelCount,
            event.novelCount,
            event.chapterCount,
        )
        is BackupUiEvent.Error -> stringResource(event.error.messageRes)
        null -> null
    }
    LaunchedEffect(uiState.event, eventMessage) {
        val msg = eventMessage
        if (msg != null) {
            snackbarHostState.showSnackbar(msg)
            viewModel.consumeEvent()
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                navigationIcon = {
                    PlainTooltipIconButton(onClick = onNavigateBack, tooltip = stringResource(R.string.action_back)) {
                        Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                title = { Text(stringResource(R.string.settings_backup_title)) },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        LazyColumn(Modifier.padding(padding)) {
            item {
                Text(
                    text = stringResource(R.string.backup_description),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }

            item {
                val current = folder
                val missing = current != null && current.uri.isNotBlank() && !current.usable
                SettingsNavRow(
                    title = stringResource(R.string.backup_folder),
                    subtitle = when {
                        // Holds the line's height until the folder is known.
                        current == null -> " "
                        current.uri.isBlank() -> stringResource(R.string.backup_folder_not_selected)
                        missing -> stringResource(R.string.backup_folder_inaccessible)
                        else -> displayFolderName(current.uri)
                    },
                    subtitleIsError = missing,
                    onClick = { chooseFolder(FolderPickerMode.SELECT_ONLY) },
                )
            }

            item {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Button(
                        onClick = {
                            val current = folder
                            if (current?.usable == true) {
                                viewModel.backupNow(current.uri.toUri())
                            } else {
                                chooseFolder(FolderPickerMode.BACKUP_NOW)
                            }
                        },
                        enabled = !uiState.running && folder != null,
                        modifier = Modifier.weight(1f),
                    ) { Text(stringResource(R.string.backup_now)) }
                    OutlinedButton(
                        onClick = {
                            filePicker.launchPicker(
                                arrayOf("application/gzip", "application/json", "application/octet-stream", "*/*"),
                                onMissing = showPickerMissing,
                            )
                        },
                        enabled = !uiState.running,
                        modifier = Modifier.weight(1f),
                    ) { Text(stringResource(R.string.onboarding_restore_action)) }
                }
            }

            item { SettingsSectionHeader(stringResource(R.string.backup_scheduled)) }

            item {
                val needsFolder = enabled && folder?.usable == false
                SettingsSwitchRow(
                    title = stringResource(R.string.backup_automatic),
                    subtitle = when {
                        needsFolder -> stringResource(R.string.backup_choose_folder)
                        enabled -> stringResource(R.string.schedule_runs_every, intervalSummary(intervalCount, intervalUnit))
                        else -> null
                    },
                    subtitleIsError = needsFolder,
                    checked = enabled,
                    onCheckedChange = { turnOn ->
                        if (turnOn && folder?.usable != true) {
                            chooseFolder(FolderPickerMode.ENABLE_AUTOMATIC)
                        } else {
                            viewModel.setEnabled(turnOn)
                        }
                    },
                )
            }

            if (enabled) {
                item {
                    IntervalSelector(
                        count = intervalCount,
                        unit = intervalUnit,
                        onCountChange = viewModel::setIntervalCount,
                        onUnitChange = viewModel::setIntervalUnit,
                    )
                }
                item {
                    TimeOfDayRow(minutes = preferredMinutes, onClick = { showTimePicker = true })
                }
                item {
                    SettingsSwitchRow(
                        title = stringResource(R.string.backup_wifi_only),
                        checked = onlyOnWifi,
                        onCheckedChange = { viewModel.setOnlyOnWifi(it) },
                    )
                }
                item {
                    SettingsSwitchRow(
                        title = stringResource(R.string.backup_charging_only),
                        checked = requiresCharging,
                        onCheckedChange = { viewModel.setRequiresCharging(it) },
                    )
                }
            }

            if (lastAutoBackupAt != 0L) {
                item {
                    LastRunRow(
                        title = stringResource(R.string.backup_last_automatic),
                        at = lastAutoBackupAt,
                        failure = if (lastAutoBackupSuccess) {
                            null
                        } else {
                            stringResource(BackupError.ofStored(lastAutoBackupMessage).messageRes)
                        },
                    )
                }
            }

            item { Column(Modifier.padding(PaddingValues(bottom = 24.dp))) {} }
        }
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
                }) { Text(stringResource(R.string.onboarding_restore_action)) }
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
