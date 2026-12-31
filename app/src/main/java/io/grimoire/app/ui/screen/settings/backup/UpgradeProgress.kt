package io.grimoire.app.ui.screen.settings.backup

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.data.backup.LibraryUpgrade
import io.grimoire.app.data.backup.damagedCopies
import io.grimoire.app.data.backup.rawRecovery
import io.grimoire.app.data.backup.recoveryFile
import io.grimoire.app.data.backup.writeDatabaseZip
import io.grimoire.app.ui.component.launchPicker
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun UpgradeProgress(status: LibraryUpgrade.Status, upgrade: LibraryUpgrade) {
    val context = LocalContext.current
    val savedMessage = stringResource(R.string.upgrade_saved)
    val saveFailure = stringResource(R.string.backup_create_file_failed)
    val missingPicker = stringResource(R.string.file_picker_missing)
    val retryMessage = stringResource(R.string.upgrade_retry)
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var savedCopy by rememberSaveable { mutableStateOf(false) }
    var reset by remember { mutableStateOf<Boolean?>(null) }
    var backupDate by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(status) {
        when (status) {
            LibraryUpgrade.Status.DAMAGED -> backupDate = withContext(Dispatchers.IO) {
                recoveryFile(context).takeIf { it.isFile }?.let {
                    java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it.lastModified()))
                }
            }
            LibraryUpgrade.Status.RESTORE, LibraryUpgrade.Status.RETRY_SETTINGS -> upgrade.restore()
            else -> Unit
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) scope.launch {
            saving = true
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    requireNotNull(context.contentResolver.openOutputStream(uri)).use { destination ->
                        writeDatabaseZip(context.getDatabasePath("grimoire.db"), destination)
                    }
                }.isSuccess
            }
            saving = false
            if (saved) savedCopy = true
            snackbar.showSnackbar(if (saved) savedMessage else saveFailure)
        }
    }
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            when (status) {
                LibraryUpgrade.Status.DAMAGED -> {
                    Text(stringResource(R.string.upgrade_damaged))
                    Text(stringResource(R.string.upgrade_private))
                    Button(enabled = !saving, onClick = {
                        export.launchPicker("damaged-library.zip") {
                            scope.launch { snackbar.showSnackbar(missingPicker) }
                        }
                    }) { Text(stringResource(R.string.action_save)) }
                    if (savedCopy) {
                        if (backupDate != null) Button(enabled = !saving, onClick = { reset = true }) {
                            Text(stringResource(R.string.onboarding_restore_action))
                        }
                        OutlinedButton(enabled = !saving, onClick = { reset = false }) {
                            Text(stringResource(R.string.upgrade_fresh))
                        }
                    }
                }
                LibraryUpgrade.Status.RESTORE_FAILED, LibraryUpgrade.Status.SETTINGS_FAILED -> {
                    val settings = status == LibraryUpgrade.Status.SETTINGS_FAILED
                    Text(stringResource(if (settings) R.string.restore_settings_failed else R.string.restore_failed))
                    Button(onClick = upgrade::retryRestore) {
                        Text(stringResource(R.string.account_restore_retry))
                    }
                    OutlinedButton(onClick = { scope.launch(Dispatchers.IO) { upgrade.finishRestore() } }) {
                        Text(stringResource(if (settings) R.string.upgrade_skip_settings else R.string.upgrade_skip_restore))
                    }
                }
                LibraryUpgrade.Status.RESTORE, LibraryUpgrade.Status.RETRY_SETTINGS -> CircularProgressIndicator()
                LibraryUpgrade.Status.RAW -> {
                    Text(stringResource(R.string.upgrade_raw))
                    Button(onClick = upgrade::retry) { Text(stringResource(R.string.action_ok)) }
                }
                LibraryUpgrade.Status.FAILED, LibraryUpgrade.Status.SPACE -> {
                    Text(if (status == LibraryUpgrade.Status.SPACE) {
                        stringResource(R.string.upgrade_space, stringResource(R.string.upgrade_mb, wholeMegabytes(upgrade.spaceNeeded)))
                    } else retryMessage)
                    Button(onClick = upgrade::retry) { Text(stringResource(R.string.action_retry)) }
                }
                else -> {
                    CircularProgressIndicator()
                    Text(stringResource(R.string.upgrade_preparing))
                }
            }
            SnackbarHost(snackbar)
        }
    }
    reset?.let { restore ->
        val action = stringResource(if (restore) R.string.onboarding_restore_action else R.string.upgrade_fresh)
        AlertDialog(
            onDismissRequest = { reset = null },
            title = { Text(action) },
            text = {
                Column {
                    Text(stringResource(R.string.upgrade_reset))
                    backupDate?.let { Text(stringResource(R.string.upgrade_restore_date, it)) }
                }
            },
            confirmButton = {
                Button(onClick = {
                    reset = null
                    scope.launch {
                        val started = withContext(Dispatchers.IO) { runCatching { upgrade.reset(restore) }.isSuccess }
                        if (!started) snackbar.showSnackbar(retryMessage)
                    }
                }) { Text(action) }
            },
            dismissButton = {
                OutlinedButton(onClick = { reset = null }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}

@Composable
internal fun RecoveryCopy(snackbar: SnackbarHostState, missing: () -> Unit) {
    val context = LocalContext.current
    CopyFile(recoveryFile(context), false, snackbar, missing)
    CopyFile(rawRecovery(context), true, snackbar, missing)
    var damaged by remember { mutableStateOf(emptyList<File>()) }
    LaunchedEffect(Unit) { damaged = withContext(Dispatchers.IO) { damagedCopies(context.noBackupFilesDir) } }
    damaged.forEach { folder -> key(folder.name) { CopyFile(folder, true, snackbar, missing, damaged = true) } }
}

@Composable
private fun CopyFile(file: File, raw: Boolean, snackbar: SnackbarHostState, missing: () -> Unit, damaged: Boolean = false) {
    val context = LocalContext.current
    val saveFailure = stringResource(R.string.backup_create_file_failed)
    val deleteFailure = stringResource(R.string.upgrade_delete_failed)
    val scope = rememberCoroutineScope()
    var bytes by remember { mutableLongStateOf(0) }
    var deleting by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { bytes = withContext(Dispatchers.IO) { if (damaged) file.walk().filter { it.isFile }.sumOf { it.length() } else file.length() } }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(if (raw) "application/zip" else "application/gzip")) { uri ->
        if (uri != null) scope.launch {
            busy = true
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    requireNotNull(context.contentResolver.openOutputStream(uri)).use { output ->
                        if (damaged) writeDatabaseZip(file.resolve("grimoire.db"), output)
                        else file.inputStream().use { check(it.copyTo(output) == bytes) }
                    }
                }.isSuccess
            }
            busy = false
            if (!saved) snackbar.showSnackbar(saveFailure)
        }
    }
    if (bytes == 0L) return
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(if (damaged) R.string.upgrade_damaged_copy else R.string.upgrade_copy, stringResource(R.string.upgrade_mb, wholeMegabytes(bytes))),
            style = MaterialTheme.typography.titleMedium)
        if (raw && !damaged) Text(stringResource(R.string.upgrade_raw))
        Text(stringResource(if (raw) R.string.upgrade_private else R.string.upgrade_copy_info), style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(enabled = !busy, onClick = { export.launchPicker(if (damaged) "damaged-library.zip" else file.name, missing) }) {
                Text(stringResource(R.string.action_save))
            }
            OutlinedButton(enabled = !busy, onClick = { deleting = true }) { Text(stringResource(R.string.action_delete)) }
        }
    }
    if (deleting) {
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text(stringResource(if (damaged) R.string.upgrade_delete_damaged else R.string.upgrade_delete_copy)) },
            text = if (damaged) { { Text(stringResource(R.string.upgrade_delete_imports)) } } else null,
            confirmButton = {
                Button(onClick = {
                    deleting = false
                    scope.launch {
                        busy = true
                        val removed = withContext(Dispatchers.IO) { if (damaged) file.deleteRecursively() else file.delete() }
                        if (removed) bytes = 0
                        busy = false
                        if (!removed) snackbar.showSnackbar(deleteFailure)
                    }
                }) { Text(stringResource(R.string.action_delete)) }
            },
            dismissButton = {
                OutlinedButton(onClick = { deleting = false }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}

internal fun wholeMegabytes(bytes: Long) = if (bytes <= 0) 0L else 1 + (bytes - 1) / 1_000_000
