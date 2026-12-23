package io.grimoire.app.ui.screen.settings.source

import android.util.Log
import io.grimoire.app.ui.screen.settings.common.SettingWriter
import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.api.source.feature.ConfigurableSource
import io.grimoire.api.source.feature.MultiHostSource
import io.grimoire.api.source.feature.MultiLanguageSource
import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.pref.PrefValue
import io.grimoire.api.model.pref.SourcePreference
import io.grimoire.api.source.feature.WebViewLoginSource
import io.grimoire.app.R
import io.grimoire.app.ui.screen.webview.SOURCE_LOGIN_RESULT_KEY
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import io.grimoire.app.data.preferences.AppLanguagePreferences
import io.grimoire.app.data.preferences.SourceSettingsPreferences
import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.util.AppLocale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SourceSettingsViewModel @Inject constructor(
    @ApplicationContext context: Context,
    private val savedStateHandle: SavedStateHandle,
    private val extensionManager: ExtensionManager,
    private val sourceSettings: SourceSettingsPreferences,
    private val appLanguages: AppLanguagePreferences,
) : ViewModel() {

    /** Resources in the in-app UI language, for error text surfaced to the screen. */
    private val localizedContext = AppLocale.wrap(context)

    val pkg: String = checkNotNull(savedStateHandle["pkg"])

    private val loaded get() = extensionManager.extensions.value
        .firstOrNull { it.info.packageName == pkg }

    val sourceName: String =
        loaded?.info?.label?.substringAfter(": ", loaded?.info?.label.orEmpty()).orEmpty()
            .ifEmpty { pkg }

    val preferences: List<SourcePreference> =
        (loaded?.source as? ConfigurableSource)?.getPreferences().orEmpty()

    private val _values = MutableStateFlow<Map<String, String>>(emptyMap())
    val values: StateFlow<Map<String, String>> = _values.asStateFlow()

    private val writer = SettingWriter(viewModelScope)

    /** Text fields edited since they were last saved. */
    private val unsavedText = mutableSetOf<String>()

    /** Whether the source supports validating its configuration (e.g. login). */
    val canValidate: Boolean = loaded?.source is ConfigurableSource

    /** Whether the source signs in through a WebView (locked-chapter access). */
    val supportsWebViewLogin: Boolean = loaded?.source is WebViewLoginSource

    enum class LoginUiState { UNKNOWN, SIGNED_IN, SIGNED_OUT }

    private val _loginState = MutableStateFlow(LoginUiState.UNKNOWN)
    val loginState: StateFlow<LoginUiState> = _loginState.asStateFlow()

    /** Multi-language sources get the dedicated content-language picker row. */
    val isMultiLanguage: Boolean =
        loaded?.source is MultiLanguageSource || loaded?.source?.lang == Language.MULTI

    /** Mirror hosts for a multi-host source, most-preferred first (empty otherwise). */
    val hosts: List<String> = (loaded?.source as? MultiHostSource)?.hosts.orEmpty()
    val isMultiHost: Boolean = hosts.isNotEmpty()

    /** The pinned mirror; falls back to the source's first host when unset. */
    val activeHost: StateFlow<String> = sourceSettings.activeHost(pkg).changes()
        .map { it.ifBlank { hosts.firstOrNull().orEmpty() } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), hosts.firstOrNull().orEmpty())

    fun setActiveHost(host: String) {
        viewModelScope.launch {
            sourceSettings.activeHost(pkg).set(host)
            extensionManager.reapplyPreferences(pkg)
        }
    }

    /**
     * Shown on the "Content languages" row: whether this source has its own set, and
     * how many languages the set it uses now has (0 means every language).
     */
    data class LanguageSummary(val override: Boolean, val languageCount: Int)

    val languageSummary: StateFlow<LanguageSummary> = combine(
        sourceSettings.contentLanguagesOverride(pkg).changes(),
        sourceSettings.contentLanguages(pkg).changes(),
        appLanguages.enabled.changes(),
    ) { override, perSource, global ->
        val effective = if (override) perSource else global
        LanguageSummary(override = override, languageCount = effective.size)
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        LanguageSummary(override = false, languageCount = 0),
    )

    sealed interface ValidationState {
        data object Idle : ValidationState
        data object Running : ValidationState
        data class Done(val success: Boolean, val message: String) : ValidationState
    }

    private val _validation = MutableStateFlow<ValidationState>(ValidationState.Idle)
    val validation: StateFlow<ValidationState> = _validation.asStateFlow()

    init {
        viewModelScope.launch {
            val keys = preferences.map { it.key }
            val stored = sourceSettings.snapshot(pkg, keys)
            _values.value = preferences.associate { pref ->
                val current = stored[pref.key].orEmpty()
                pref.key to current.ifEmpty { defaultValue(pref) }
            }
        }
        if (supportsWebViewLogin) {
            // Poll on creation: navigating back from the login WebView recreates
            // this VM, and the source confirms its session over the network so a
            // single immediate check right after login often reports signed-out.
            checkLoginState(retry = true)
            // Re-check after returning from the login WebView (it sets this key).
            viewModelScope.launch {
                savedStateHandle.getStateFlow(SOURCE_LOGIN_RESULT_KEY, false).collect { done ->
                    if (done) {
                        savedStateHandle[SOURCE_LOGIN_RESULT_KEY] = false
                        checkLoginState(retry = true)
                    }
                }
            }
        }
    }

    private var loginCheckJob: Job? = null

    /**
     * Refreshes the source's sign-in state.
     *
     * A source confirms its session over the network, and right after the login
     * WebView returns the server may not report the session as live on the very
     * first check. When [retry] is set we keep polling with backoff for a few
     * seconds so a freshly-completed login is picked up. The first result is
     * surfaced immediately (so the row never sticks on "Checking…"); later
     * attempts can still upgrade a signed-out result to signed-in.
     */
    fun checkLoginState(retry: Boolean = false) {
        if (loaded?.source !is WebViewLoginSource) return
        loginCheckJob?.cancel()
        loginCheckJob = viewModelScope.launch {
            // First entry is immediate; the rest back off to ~7s total.
            val waits = if (retry) {
                longArrayOf(0, 300, 500, 800, 1200, 1800, 2500)
            } else {
                longArrayOf(0)
            }
            for ((i, wait) in waits.withIndex()) {
                if (wait > 0) delay(wait)
                val src = loaded?.source as? WebViewLoginSource ?: return@launch
                val signedIn = withContext(Dispatchers.IO) {
                    runCatching { src.isLoggedIn() }.getOrDefault(false)
                }
                if (signedIn) {
                    _loginState.value = LoginUiState.SIGNED_IN
                    return@launch
                }
                // Show "Not signed in" after the first miss rather than holding
                // the row on "Checking…" for the whole poll; keep polling in
                // case the session comes up a moment later (just-logged-in case).
                if (i == 0) _loginState.value = LoginUiState.SIGNED_OUT
            }
        }
    }

    fun logout() {
        val src = loaded?.source as? WebViewLoginSource ?: return
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runCatching { src.logout() } }
            checkLoginState()
        }
    }

    private fun defaultValue(pref: SourcePreference): String = when (pref) {
        is SourcePreference.EditText -> pref.default
        is SourcePreference.Switch -> pref.default.toString()
    }

    /** Changes a setting. A switch is saved at once, text when [saveText] is called. */
    fun update(pref: SourcePreference, value: String) {
        // The saved values are still being read and would overwrite this one.
        if (pref.key !in _values.value) return
        _values.update { it + (pref.key to value) }
        _validation.value = ValidationState.Idle
        when (pref) {
            is SourcePreference.EditText -> unsavedText += pref.key
            is SourcePreference.Switch -> save(setOf(pref.key))
        }
    }

    /** Saves edited text fields: when one loses focus, and when the screen is left. */
    fun saveText() {
        if (unsavedText.isEmpty()) return
        save(unsavedText.toSet())
        unsavedText.clear()
    }

    private fun save(keys: Set<String>) {
        val changed = _values.value.filterKeys { it in keys }
        writer.write {
            changed.forEach { (key, value) -> sourceSettings.pref(pkg, key).set(value) }
            extensionManager.reapplyPreferences(pkg)
        }
    }

    /**
     * Saves pending text, pushes the values into the source and asks it to
     * validate them, so the user can confirm e.g. their login works before
     * relying on it.
     */
    /** Convert the editing form's string values into the typed [PrefValue]s the
     *  source's [SourcePreference] declarations call for (absent keys → default). */
    private fun typedValues(): Map<String, PrefValue> =
        preferences.mapNotNull { pref ->
            val raw = _values.value[pref.key] ?: return@mapNotNull null
            pref.key to when (pref) {
                is SourcePreference.Switch -> PrefValue.Bool(raw.toBooleanStrictOrNull() ?: pref.default)
                is SourcePreference.EditText ->
                    if (pref.isPassword) PrefValue.Sensitive(raw) else PrefValue.Str(raw)
            }
        }.toMap()

    fun validate() {
        val configurable = loaded?.source as? ConfigurableSource ?: return
        if (_validation.value is ValidationState.Running) return
        saveText()
        _validation.value = ValidationState.Running
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    configurable.setPreferences(typedValues())
                    configurable.validateConfiguration()
                }
            }
            _validation.value = result.fold(
                onSuccess = { res ->
                    if (res == null) {
                        ValidationState.Done(
                            true,
                            localizedContext.getString(R.string.source_validate_nothing),
                        )
                    } else {
                        ValidationState.Done(res.success, res.message)
                    }
                },
                onFailure = { e ->
                    Log.w("SourceSettings", "Could not check the settings of $pkg", e)
                    ValidationState.Done(false, localizedContext.getString(R.string.source_validate_failed))
                },
            )
        }
    }
}
