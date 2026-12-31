package io.grimoire.app.ui.screen.settings.backup

import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import androidx.core.net.toUri
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.data.backup.BackupError
import io.grimoire.app.data.backup.BackupManager
import io.grimoire.app.data.backup.BackupResult
import io.grimoire.app.data.backup.RestoreResult
import io.grimoire.app.data.backup.PendingBackupSettings
import io.grimoire.app.data.preferences.BackupPreferences
import io.grimoire.app.data.preferences.stateIn
import io.grimoire.app.data.schedule.SCHEDULE_MAX_COUNT
import io.grimoire.app.data.schedule.SCHEDULE_MIN_COUNT
import io.grimoire.app.data.schedule.ScheduleUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed class BackupUiEvent {
    data class Confirm(val folder: Uri, val omitted: Int) : BackupUiEvent()
    data class Saved(val fileName: String, val novelCount: Int) : BackupUiEvent()
    data class Restored(
        val novelCount: Int,
        val chapterCount: Int,
        val pendingSettings: PendingBackupSettings? = null,
        val reviewed: Int = 0,
    ) : BackupUiEvent()
    data class Error(val error: BackupError) : BackupUiEvent()
}

data class BackupUiState(
    val running: Boolean = false,
    val event: BackupUiEvent? = null,
)

/** The saved backup folder. [usable] is false once it was moved, deleted or its permission was revoked. */
data class BackupFolder(val uri: String, val usable: Boolean)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class BackupSettingsViewModel @Inject constructor(
    private val backupManager: BackupManager,
    private val backupPreferences: BackupPreferences,
) : ViewModel() {

    private val folderChecks = MutableStateFlow(0)

    /** Null until the saved folder has been read and checked. A blank [BackupFolder.uri] means none is set. */
    val folder: StateFlow<BackupFolder?> = combine(
        backupPreferences.backupFolderUri.changes(),
        folderChecks,
    ) { uri, _ -> uri }
        .mapLatest { uri -> BackupFolder(uri, usable = uri.isNotBlank() && backupManager.canWriteTo(uri.toUri())) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val enabled = backupPreferences.enabled.stateIn(viewModelScope)
    val intervalCount = backupPreferences.intervalCount.stateIn(viewModelScope)
    val intervalUnit = backupPreferences.intervalUnit.stateIn(viewModelScope)
    val preferredTimeOfDayMinutes = backupPreferences.preferredTimeOfDayMinutes.stateIn(viewModelScope)
    val onlyOnWifi = backupPreferences.onlyOnWifi.stateIn(viewModelScope)
    val requiresCharging = backupPreferences.requiresCharging.stateIn(viewModelScope)
    val lastAutoBackupAt = backupPreferences.lastAutoBackupAt.changes()
        .map { it.toLongOrNull() ?: 0L }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)
    val lastAutoBackupFile = backupPreferences.lastAutoBackupFile.stateIn(viewModelScope)
    val lastAutoBackupSuccess = backupPreferences.lastAutoBackupSuccess.stateIn(viewModelScope)
    val lastAutoBackupMessage = backupPreferences.lastAutoBackupMessage.stateIn(viewModelScope)

    private val _ui = MutableStateFlow(BackupUiState())
    val ui: StateFlow<BackupUiState> = _ui.asStateFlow()

    fun setFolderUri(uri: String) = viewModelScope.launch {
        backupPreferences.backupFolderUri.set(uri)
    }

    /** Looks at the folder again, for when it changed while the screen was in the background. */
    fun recheckFolder() = folderChecks.update { it + 1 }

    /** Saves the folder first, so the schedule never turns on without one. */
    fun enableWithFolder(uri: String) = viewModelScope.launch {
        backupPreferences.backupFolderUri.set(uri)
        backupPreferences.enabled.set(true)
    }

    fun setEnabled(value: Boolean) = viewModelScope.launch {
        backupPreferences.enabled.set(value)
    }

    fun setIntervalCount(value: Int) = viewModelScope.launch {
        backupPreferences.intervalCount.set(value.coerceIn(SCHEDULE_MIN_COUNT, SCHEDULE_MAX_COUNT))
    }

    fun setIntervalUnit(value: ScheduleUnit) = viewModelScope.launch {
        backupPreferences.intervalUnit.set(value)
    }

    fun setPreferredTimeOfDay(hour: Int, minute: Int) = viewModelScope.launch {
        val minutes = (hour.coerceIn(0, 23) * 60 + minute.coerceIn(0, 59))
        backupPreferences.preferredTimeOfDayMinutes.set(minutes)
    }

    fun setOnlyOnWifi(value: Boolean) = viewModelScope.launch {
        backupPreferences.onlyOnWifi.set(value)
    }

    fun setRequiresCharging(value: Boolean) = viewModelScope.launch {
        backupPreferences.requiresCharging.set(value)
    }

    fun backupNow(folderUri: Uri, confirmed: Int = 0) = viewModelScope.launch {
        _ui.value = _ui.value.copy(running = true, event = null)
        when (val result = backupManager.backupTo(folderUri, confirmed = confirmed)) {
            is BackupResult.Confirm ->
                _ui.value = BackupUiState(event = BackupUiEvent.Confirm(folderUri, result.omitted))
            is BackupResult.Success ->
                _ui.value = BackupUiState(
                    event = BackupUiEvent.Saved(result.fileName, result.novelCount),
                )
            is BackupResult.Failure ->
                _ui.value = BackupUiState(event = BackupUiEvent.Error(result.error))
        }
    }

    fun restoreFrom(fileUri: Uri) = viewModelScope.launch {
        _ui.value = _ui.value.copy(running = true, event = null)
        when (val result = backupManager.restoreFrom(fileUri)) {
            is RestoreResult.Success ->
                _ui.value = BackupUiState(
                    event = BackupUiEvent.Restored(result.novelCount, result.chapterCount, result.pendingSettings, result.reviewed),
                )
            is RestoreResult.Failure ->
                _ui.value = BackupUiState(event = BackupUiEvent.Error(result.error))
        }
    }

    fun retrySettings() = viewModelScope.launch {
        val result = _ui.value.event as? BackupUiEvent.Restored ?: return@launch
        val pending = result.pendingSettings ?: return@launch
        _ui.value = BackupUiState(running = true)
        _ui.value = BackupUiState(event = result.copy(pendingSettings = backupManager.retrySettings(pending)))
    }

    fun consumeEvent() {
        _ui.value = _ui.value.copy(event = null)
    }
}
