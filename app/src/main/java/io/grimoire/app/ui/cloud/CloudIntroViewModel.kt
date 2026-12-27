package io.grimoire.app.ui.cloud

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.R
import io.grimoire.app.ui.screen.extensions.ExtensionSyncState
import io.grimoire.app.auth.account.AccountProblem
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.ui.screen.extensions.extensionSubject
import io.grimoire.app.auth.account.AccountSync
import io.grimoire.app.data.preferences.OnboardingPreferences
import io.grimoire.app.data.preferences.TourPreferences
import io.grimoire.app.data.sync.NetworkState
import io.grimoire.app.data.sync.SyncNetwork
import io.grimoire.app.data.sync.SyncStatus
import io.grimoire.app.data.tts.TtsPlaybackManager
import io.grimoire.app.data.tts.TtsPlaybackState
import io.grimoire.app.ui.screen.onboarding.problemMessageRes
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
 * - Persists visibility in [SavedStateHandle], so rotation, dark-mode changes, and process death
 *   while the sheet is open bring it back once without repeating it on a fresh launch.
 * - Persists `cloud_intro_seen = true` only when the screen is resumed and the sheet actually
 *   opens, never while backgrounded.
 * - If any dialog, tour, update notice, or other sheet appears during this start, defers to the
 *   next quiet start instead of popping up in the same session.
 * - Dismisses an already-open sheet if inbound navigation (link, notification, non-quiet launch)
 *   interrupts the first screen.
 * - Watches sign-in started from the sheet (including orphan redirects after process death) so
 *   `libraryChoice` navigates to Account & sync and failures/cancellations surface one short message.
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

    private val _questionAccount = MutableStateFlow<String?>(null)
    val questionAccount = _questionAccount.asStateFlow()

    private val _visible = MutableStateFlow(savedStateHandle[KEY_VISIBLE] ?: false)
    val visible: StateFlow<Boolean> = _visible.asStateFlow()

    /** One-shot string resource feedback when a sign-in started from this sheet fails or is cancelled. */
    private val _feedbackMessageRes = MutableStateFlow<Int?>(null)
    val feedbackMessageRes: StateFlow<Int?> = _feedbackMessageRes.asStateFlow()

    /** One-shot navigation request to Account & sync when popup sign-in requires a library choice. */
    private val _navigateToAccount = MutableStateFlow(false)
    val navigateToAccount: StateFlow<Boolean> = _navigateToAccount.asStateFlow()

    private val awaitingSignIn = MutableStateFlow(savedStateHandle[KEY_AWAITING_SIGN_IN] ?: false)

    private var settleJob: Job? = null
    private var updateCheckWaitJob: Job? = null

    private var decidedForThisSession: Boolean
        get() = savedStateHandle[KEY_DECIDED_SESSION] ?: false
        set(value) {
            savedStateHandle[KEY_DECIDED_SESSION] = value
        }

    // Live UI conditions observed by any in-flight settle job right before opening the sheet.
    private var latestIsOnFirstScreen = false
    private var latestLaunchedQuietly = false
    private var latestTourRunning = false
    private var latestOtherDialogVisible = false
    private var latestIsResumed = false
    private var latestUpdateCheckFinished = false

    init {
        viewModelScope.launch {
            combine(accountSync.state, awaitingSignIn) { state, waiting -> state to waiting }
                .collect { (state, waiting) ->
                    if (!waiting || state.signingIn) return@collect
                    when {
                        state.libraryChoice -> {
                            setAwaitingSignIn(false)
                            _navigateToAccount.value = true
                        }
                        state.account is AccountState.SignedIn && state.sync != SyncStatus.Off -> {
                            setAwaitingSignIn(false)
                        }
                        state.problem != null && state.problem != AccountProblem.CANCELLED -> {
                            setAwaitingSignIn(false)
                            _feedbackMessageRes.value = state.problem.problemMessageRes()
                            accountSync.dismissProblem()
                        }
                        state.signInCancelled -> {
                            setAwaitingSignIn(false)
                            _feedbackMessageRes.value = R.string.onboarding_cloud_cancelled
                            accountSync.dismissProblem()
                        }
                    }
                }
        }
    }

    private fun setVisible(value: Boolean) {
        savedStateHandle[KEY_VISIBLE] = value
        _visible.value = value
    }

    private fun setAwaitingSignIn(value: Boolean) {
        savedStateHandle[KEY_AWAITING_SIGN_IN] = value
        awaitingSignIn.value = value
    }

    /**
     * Re-evaluates whether this quiet app start should present or dismiss the one-time sheet.
     * - If the sheet is open and interrupted by inbound navigation, a link/notification, or
     *   another dialog/tour, closes it immediately.
     * - If any dialog, tour, or non-quiet launch happens before the sheet opens, marks this
     *   session decided without consuming `cloud_intro_seen` so the popup waits for the next
     *   quiet start.
     * - Backgrounding or waiting for the startup update check cancels any pending timer without
     *   consuming `cloud_intro_seen`.
     */
    internal fun evaluate(
        isOnFirstScreen: Boolean,
        launchedQuietly: Boolean,
        tourRunning: Boolean,
        otherDialogVisible: Boolean,
        isResumed: Boolean = true,
        updateCheckFinished: Boolean = true,
        settleMillis: Long = SETTLE_MS,
        updateCheckTimeoutMillis: Long = UPDATE_CHECK_TIMEOUT_MS,
        extensionState: ExtensionSyncState? = null,
    ) {
        latestIsOnFirstScreen = isOnFirstScreen
        latestLaunchedQuietly = launchedQuietly
        latestTourRunning = tourRunning
        latestOtherDialogVisible = otherDialogVisible
        latestIsResumed = isResumed
        latestUpdateCheckFinished = updateCheckFinished

        if (_questionAccount.value != null) {
            if (!launchedQuietly || !isOnFirstScreen || tourRunning || otherDialogVisible ||
                extensionState?.account != _questionAccount.value || extensionState?.choices?.answered == true
            ) {
                decidedForThisSession = true
                _questionAccount.value = null
            }
            return
        }

        if (_visible.value) {
            if (!launchedQuietly || !isOnFirstScreen || tourRunning || otherDialogVisible) {
                decidedForThisSession = true
                settleJob?.cancel()
                updateCheckWaitJob?.cancel()
                setVisible(false)
            }
            return
        }

        if (decidedForThisSession) return

        settleJob?.cancel()

        // Any dialog, tour, update notice, or non-quiet launch defers the popup to the next quiet start.
        if (!launchedQuietly || tourRunning || otherDialogVisible) {
            updateCheckWaitJob?.cancel()
            decidedForThisSession = true
            return
        }

        // Wait (without consuming this session) while away from the first screen or backgrounded.
        if (!isOnFirstScreen || !isResumed) {
            updateCheckWaitJob?.cancel()
            updateCheckWaitJob = null
            return
        }

        // Wait at most [updateCheckTimeoutMillis] for the startup update check. If it has not
        // finished by then, skip the popup for this start without marking it seen.
        if (!updateCheckFinished) {
            if (updateCheckWaitJob?.isActive != true) {
                updateCheckWaitJob = viewModelScope.launch {
                    if (updateCheckTimeoutMillis > 0L) delay(updateCheckTimeoutMillis)
                    if (!latestUpdateCheckFinished && !_visible.value) {
                        decidedForThisSession = true
                    }
                }
            }
            return
        }
        updateCheckWaitJob?.cancel()
        updateCheckWaitJob = null

        settleJob = viewModelScope.launch {
            if (settleMillis > 0L) delay(settleMillis)
            if (!latestIsResumed) return@launch
            // Wait until saved account state finishes loading (usually a few milliseconds).
            val accountState = accountSync.state.first { it.account != AccountState.Loading || it.restoreFailed }
            val onboardingDone = onboardingPreferences.done.changes().first()
            val alreadySeen = onboardingPreferences.cloudIntroSeen.changes().first()
            val welcomeTourVersion = tourPreferences.completedVersion(TourId.Welcome.key).changes().first()
            val welcomeTourDue = welcomeTourVersion < tourById(TourId.Welcome).version
            if (welcomeTourDue) {
                decidedForThisSession = true
                return@launch
            }
            val readAloudActive = isReadAloudActive()
            val gate = CloudIntroEligibility(
                onboardingDone = onboardingDone,
                alreadySeen = alreadySeen,
                accountState = accountState.account,
                restoreFailed = accountState.restoreFailed,
                networkState = syncNetwork.current,
                isOnFirstScreen = latestIsOnFirstScreen,
                launchedQuietly = latestLaunchedQuietly,
                tourRunningOrDue = latestTourRunning || welcomeTourDue,
                otherDialogVisible = latestOtherDialogVisible,
                readAloudActive = readAloudActive,
                isResumed = latestIsResumed,
                updateCheckFinished = latestUpdateCheckFinished,
            )
            if (extensionState != null &&
                accountState.extensionSubject() == extensionState.account &&
                shouldAskExtensionSync(gate.copy(alreadySeen = extensionState.choices.answered))
            ) {
                _questionAccount.value = extensionState.account
            }
            if (shouldShowCloudIntro(gate)) {
                decidedForThisSession = true
                setVisible(true)
                // Only persisted when the screen is resumed and the sheet actually appeared.
                onboardingPreferences.cloudIntroSeen.set(true)
            }
        }
    }

    /** Called when an orphan browser sign-in redirect arrives outside Account & sync after process death. */
    fun onOrphanSignInRedirect() {
        setAwaitingSignIn(true)
    }

    fun answerExtensions(answer: (Boolean) -> Unit, enabled: Boolean) {
        if (_questionAccount.value == null) return
        decidedForThisSession = true
        _questionAccount.value = null
        answer(enabled)
    }

    fun dismiss() {
        decidedForThisSession = true
        settleJob?.cancel()
        updateCheckWaitJob?.cancel()
        setVisible(false)
    }

    fun signIn() {
        decidedForThisSession = true
        settleJob?.cancel()
        updateCheckWaitJob?.cancel()
        setVisible(false)
        if (syncNetwork.current == NetworkState.OFFLINE) {
            _feedbackMessageRes.value = R.string.onboarding_cloud_offline
            return
        }
        setAwaitingSignIn(true)
        accountSync.signInAsync()
    }

    fun consumeFeedback() {
        _feedbackMessageRes.value = null
    }

    fun consumeNavigateToAccount() {
        _navigateToAccount.value = false
    }

    internal companion object {
        const val SETTLE_MS = 1_200L
        const val UPDATE_CHECK_TIMEOUT_MS = 5_000L
        private const val KEY_VISIBLE = "cloud_intro_visible"
        private const val KEY_DECIDED_SESSION = "cloud_intro_decided_session"
        private const val KEY_AWAITING_SIGN_IN = "cloud_intro_awaiting_sign_in"
    }
}
