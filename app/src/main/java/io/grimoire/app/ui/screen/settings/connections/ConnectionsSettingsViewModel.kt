package io.grimoire.app.ui.screen.settings.connections

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.auth.github.GitHubAuthRepository
import io.grimoire.app.auth.github.GitHubAuthState
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/** The GitHub row of the settings menu. */
@HiltViewModel
class ConnectionsSettingsViewModel @Inject constructor(
    githubAuthRepository: GitHubAuthRepository,
) : ViewModel() {

    /** False in a build that can't sign in to GitHub, which then hides the row. */
    val githubAvailable: Boolean = githubAuthRepository.isClientConfigured()

    /** The connected GitHub user, or null when nobody is connected. */
    val githubLogin: StateFlow<String?> = githubAuthRepository.state
        .map(::loginOf)
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            loginOf(githubAuthRepository.state.value),
        )

    private fun loginOf(state: GitHubAuthState): String? = (state as? GitHubAuthState.Connected)?.login
}
