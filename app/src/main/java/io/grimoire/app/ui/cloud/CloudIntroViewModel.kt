package io.grimoire.app.ui.cloud

import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.R
import io.grimoire.app.auth.account.AccountProblem
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSync
import io.grimoire.app.data.preferences.OnboardingPreferences
import io.grimoire.app.data.preferences.TourPreferences
import io.grimoire.app.data.sync.NetworkState
import io.grimoire.app.data.sync.SyncNetwork
import io.grimoire.app.data.tts.TtsPlaybackManager
import io.grimoire.app.data.tts.TtsPlaybackState
import io.grimoire.app.ui.screen.onboarding.messageRes
import io.grimoire.app.ui.screen.onboarding.toOnboardingFailure
import io.grimoire.app.ui.tour.TourId
import io.grimoire.app.ui.tour.tourById
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Coordinates the one-time Grimoire Cloud bottom sheet:
 * - Lives in ViewModel scope, so rotation and dark-mode changes keep an open sheet visible
 *   even after the one-time seen flag has already been persisted to DataStore.
 * - Persists `cloud_intro_seen = true` the moment the sheet actually opens, so process death
 *   or dismissal never repeats it.
 * - Watches sign-in started from the sheet so cancellation or failure surfaces one short
 *   message in the app without reopening the sheet.
 */
@HiltViewModel
class CloudIntroViewModel internal constructor(
    private val onboardingPreferences: OnboardingPreferences,
    private val tourPreferences: TourPreferences,
    private val accountSync: AccountSync,
    private val syncNetwork: SyncNetwork,
    private val isReadAloudActive: () -> Boolean,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    @Inject
    constructor(
        onboardingPreferences: OnboardingPreferences,
        tourPreferences: TourPreferences,
        accountSync: AccountSync,
        syncNetwork: SyncNetwork,
        ttsPlayback: TtsPlaybackManager,
        savedStateHandle: SavedStateHandle,
    ) : this(
        onboardingPreferences = onboardingPreferences,
        tourPreferences = tourPreferences,
        accountSync = accountSync,
        syncNetwork = syncNetwork,
        isReadAloudActive = {
            val s = ttsPlayback.state.value
            s != TtsPlaybackState.IDLE && s != TtsPlaybackState.ERROR
        },
        savedStateHandle = savedStateHandle,
    )

    /**
     * Set to true once the sheet actually appeared in this ViewModel session. Kept separate
     * from DataStore so rotation / theme changes keep the sheet on screen until dismissed.
     */
    private val _visible = MutableStateFlow(false)
    val visible: StateFlow<Boolean> = _visible.asStateFlow()

    /** One-shot string resource feedback when a sign-in started from this sheet fails or is cancelled. */
    private val _feedbackMessageRes = MutableStateFlow<Int?>(null)
    val feedbackMessageRes: StateFlow<Int?> = _feedbackMessageRes.asStateFlow()

    private var settleJob: Job? = null
    private var decidedForThisSession = false

    private var awaitingSignInResult: Boolean
        get() = savedStateHandle[KEY_AWAITING_SIGN_IN] ?: false
        set(value) {
            savedStateHandle[KEY_AWAITING_SIGN_IN] = value
        }

    init {
        viewModelScope.launch {
            accountSync.state.collect { state ->
                if (!awaitingSignInResult) return@collect
                if (state.signingIn) return@collect
                when {
                    state.account is AccountState.SignedIn -> {
                        awaitingSignInResult = false
                    }
                    state.problem != null && state.problem != AccountProblem.CANCELLED -> {
                        awaitingSignInResult = false
                        _feedbackMessageRes.value = state.problem.toOnboardingFailure().messageRes()
                        accountSync.dismissProblem()
                    }
                    state.signInCancelled -> {
                        awaitingSignInResult = false
                        _feedbackMessageRes.value = R.string.onboarding_cloud_cancelled
                        accountSync.dismissProblem()
                    }
                }
            }
        }
    }

    /**
     * Re-evaluates whether this quiet app start should present the one-time sheet.
     * Any blocking condition cancels the pending settle timer and leaves `cloud_intro_seen`
     * untouched so the sheet waits for the next quiet start.
     */
    fun evaluate(
        isOnFirstScreen: Boolean,
        launchedQuietly: Boolean,
        tourRunning: Boolean,
        otherDialogVisible: Boolean,
        settleMillis: Long = SETTLE_MS,
    ) {
        if (_visible.value || decidedForThisSession) return
        settleJob?.cancel()
        if (!isOnFirstScreen || !launchedQuietly || tourRunning || otherDialogVisible) {
            return
        }
        settleJob = viewModelScope.launch {
            if (settleMillis > 0L) delay(settleMillis)
            // Wait until saved account state finishes loading (usually a few milliseconds).
            val accountState = accountSync.state.first { it.account != AccountState.Loading || it.restoreFailed }
            val onboardingDone = onboardingPreferences.done.changes().first()
            val alreadySeen = onboardingPreferences.cloudIntroSeen.changes().first()
            val welcomeTourVersion = tourPreferences.completedVersion(TourId.Welcome.key).changes().first()
            val welcomeTourDue = welcomeTourVersion < tourById(TourId.Welcome).version
            val readAloudActive = isReadAloudActive()
            val eligible = shouldShowCloudIntro(
                CloudIntroEligibility(
                    onboardingDone = onboardingDone,
                    alreadySeen = alreadySeen,
                    accountState = accountState.account,
                    restoreFailed = accountState.restoreFailed,
                    networkState = syncNetwork.state.value,
                    isOnFirstScreen = isOnFirstScreen,
                    launchedQuietly = launchedQuietly,
                    tourRunningOrDue = tourRunning || welcomeTourDue,
                    otherDialogVisible = otherDialogVisible,
                    readAloudActive = readAloudActive,
                ),
            )
            if (eligible) {
                decidedForThisSession = true
                _visible.value = true
                // Counts as shown the moment it actually appears; survives process death and never repeats.
                onboardingPreferences.cloudIntroSeen.set(true)
            }
        }
    }

    /** Called when an external event interrupts the first screen before the sheet opened. */
    fun cancelPending() {
        settleJob?.cancel()
        settleJob = null
    }

    fun dismiss() {
        decidedForThisSession = true
        settleJob?.cancel()
        _visible.value = false
    }

    fun signIn() {
        decidedForThisSession = true
        settleJob?.cancel()
        _visible.value = false
        if (syncNetwork.state.value == NetworkState.OFFLINE) {
            _feedbackMessageRes.value = R.string.onboarding_cloud_offline
            return
        }
        awaitingSignInResult = true
        accountSync.signInAsync()
    }

    fun consumeFeedback() {
        _feedbackMessageRes.value = null
    }

    internal companion object {
        const val SETTLE_MS = 1_200L
        private const val KEY_AWAITING_SIGN_IN = "cloud_intro_awaiting_sign_in"
    }
}
