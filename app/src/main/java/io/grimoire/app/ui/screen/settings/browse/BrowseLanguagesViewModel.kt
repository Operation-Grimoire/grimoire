package io.grimoire.app.ui.screen.settings.browse

import io.grimoire.app.ui.screen.settings.common.SettingWriter
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.api.model.lang.Language
import io.grimoire.app.data.preferences.AppLanguagePreferences
import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.util.ContentLanguages
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class BrowseLanguagesViewModel @Inject constructor(
    private val appLanguages: AppLanguagePreferences,
    private val extensionManager: ExtensionManager,
) : ViewModel() {

    val available: List<Language> = ContentLanguages.SELECTABLE

    private val writer = SettingWriter(viewModelScope)

    private val _enabled = MutableStateFlow<Set<Language>?>(null)

    /** Null until the saved languages have been read. */
    val enabled: StateFlow<Set<Language>?> = _enabled.asStateFlow()

    init {
        viewModelScope.launch {
            _enabled.value = appLanguages.enabled.changes().first()
        }
    }

    fun toggle(language: Language) {
        val current = _enabled.value ?: return
        val changed = if (language in current) current - language else current + language
        _enabled.value = changed
        writer.write {
            appLanguages.enabled.set(changed)
            extensionManager.reapplyAllPreferences()
        }
    }
}
