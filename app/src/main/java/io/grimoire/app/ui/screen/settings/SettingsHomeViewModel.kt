package io.grimoire.app.ui.screen.settings

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.data.preferences.BackupPreferences
import io.grimoire.app.data.preferences.LibraryPreferences
import io.grimoire.app.data.preferences.LibraryUpdatePreferences
import io.grimoire.app.data.preferences.Preference
import io.grimoire.app.data.preferences.ReaderPreferences
import io.grimoire.app.data.preferences.TtsPreferences
import io.grimoire.app.data.preferences.UiPreferences
import io.grimoire.app.data.schedule.ScheduleUnit
import io.grimoire.app.data.storage.StorageManager
import io.grimoire.app.ui.screen.settings.data.usedBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

private const val TAG = "SettingsHome"

/** The current values at the end of the rows of the settings menu. */
@HiltViewModel
class SettingsHomeViewModel @Inject constructor(
    ui: UiPreferences,
    library: LibraryPreferences,
    libraryUpdates: LibraryUpdatePreferences,
    reader: ReaderPreferences,
    tts: TtsPreferences,
    backup: BackupPreferences,
    private val storageManager: StorageManager,
) : ViewModel() {

    /** Null until everything is read, so no row shows a default first. */
    internal val state: StateFlow<SettingsHomeState?> = combine(
        combine(ui.themeMode.changes(), library.displayMode.changes(), ::Pair),
        schedule(libraryUpdates.enabled, libraryUpdates.intervalCount, libraryUpdates.intervalUnit),
        combine(reader.readerFont.changes(), reader.fontSize.changes(), ::Pair),
        tts.enabled.changes(),
        schedule(backup.enabled, backup.intervalCount, backup.intervalUnit),
    ) { (theme, layout), updates, (font, fontSize), readAloud, backups ->
        SettingsHomeState(theme, layout, updates, font, fontSize, readAloud, backups)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _storageBytes = MutableStateFlow<Long?>(null)

    /** Null until it is measured for the first time. */
    val storageBytes: StateFlow<Long?> = _storageBytes.asStateFlow()
    private var measuring: Job? = null

    /** Measures again, for when the reader comes back from a page that changed it. */
    fun measureStorage() {
        measuring?.cancel()
        measuring = viewModelScope.launch {
            try {
                _storageBytes.value = storageManager.measure().usedBytes
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "Storage was not measured", failure)
            }
        }
    }

    private fun schedule(enabled: Preference<Boolean>, count: Preference<Int>, unit: Preference<ScheduleUnit>): Flow<Schedule> =
        combine(enabled.changes(), count.changes(), unit.changes(), ::Schedule)
}
