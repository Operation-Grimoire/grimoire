package io.grimoire.app.ui.screen.updates

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.data.local.dao.LibraryUpdateDao
import io.grimoire.app.data.preferences.LibraryPreferences
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.domain.auth.whileShelvesVisible
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/** Drives the dot on the More tab. */
@HiltViewModel
class UnseenUpdatesViewModel @Inject constructor(
    libraryUpdateDao: LibraryUpdateDao,
    preferences: LibraryPreferences,
    authManager: HiddenCategoriesAuthManager,
) : ViewModel() {

    /**
     * True while a novel with notifications on has unread chapters found since the Updates
     * screen was last open.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val hasUnseen: StateFlow<Boolean> =
        combine(authManager.isUnlocked, preferences.updatesLastSeenAt.changes()) { unlocked, seenAt ->
            !unlocked to seenAt
        }
            .flatMapLatest { (excludeHidden, seenAt) -> libraryUpdateDao.countSubscribed(excludeHidden, seenAt) }
            .map { it > 0 }
            .stateIn(viewModelScope, whileShelvesVisible(authManager.isUnlocked), false)
}
