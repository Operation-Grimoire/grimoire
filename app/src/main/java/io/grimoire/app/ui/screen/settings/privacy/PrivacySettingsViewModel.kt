package io.grimoire.app.ui.screen.settings.privacy

import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.data.preferences.AnalyticsPreferences
import io.grimoire.app.data.crash.AptabaseCrashReporter
import io.grimoire.app.data.local.dao.CategoryDao
import kotlinx.coroutines.flow.combine
import io.grimoire.app.data.preferences.stateIn
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class PrivacySettingsViewModel @Inject constructor(
    private val analyticsPreferences: AnalyticsPreferences,
    private val crashReporter: AptabaseCrashReporter,
    hiddenAuth: HiddenCategoriesAuthManager,
    categoryDao: CategoryDao,
) : ViewModel() {

    /**
     * Whether the way to the hidden categories is shown. With a PIN, and also without one while
     * something is hidden: a PIN removed on another device leaves it hidden.
     */
    val showHiddenCategories: StateFlow<Boolean> = combine(hiddenAuth.hasPin, categoryDao.getAll()) { hasPin, categories ->
        hasPin || categories.any { it.isHidden }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val crashReportsEnabled: StateFlow<Boolean> =
        analyticsPreferences.crashReportsEnabled.stateIn(viewModelScope)
    val usageAnalyticsEnabled: StateFlow<Boolean> =
        analyticsPreferences.usageAnalyticsEnabled.stateIn(viewModelScope)

    fun setCrashReports(value: Boolean) {
        crashReporter.selectCollection(value)
        viewModelScope.launch { analyticsPreferences.crashReportsEnabled.set(value) }
    }
    fun setUsageAnalytics(value: Boolean) = viewModelScope.launch {
        analyticsPreferences.usageAnalyticsEnabled.set(value)
    }
}
