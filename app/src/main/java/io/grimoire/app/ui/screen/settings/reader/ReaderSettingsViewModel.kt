package io.grimoire.app.ui.screen.settings.reader

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.data.preferences.ReaderPreferences
import io.grimoire.app.data.preferences.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Reader settings that only this page offers. The others are in the shared settings view model. */
@HiltViewModel
class ReaderSettingsViewModel @Inject constructor(private val prefs: ReaderPreferences) : ViewModel() {
    val showChapterProgress = prefs.showChapterProgressPercent.stateIn(viewModelScope)
    val showNovelProgress = prefs.showNovelProgressPercent.stateIn(viewModelScope)
    val animateGrimoire = prefs.grimoireEasterEggEnabled.stateIn(viewModelScope)

    fun setShowChapterProgress(value: Boolean) { viewModelScope.launch { prefs.showChapterProgressPercent.set(value) } }
    fun setShowNovelProgress(value: Boolean) { viewModelScope.launch { prefs.showNovelProgressPercent.set(value) } }
    fun setAnimateGrimoire(value: Boolean) { viewModelScope.launch { prefs.grimoireEasterEggEnabled.set(value) } }
}
