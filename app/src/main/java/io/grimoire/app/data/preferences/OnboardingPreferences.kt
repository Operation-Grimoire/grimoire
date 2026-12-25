package io.grimoire.app.data.preferences

import javax.inject.Inject
import javax.inject.Singleton

/** Device-local mark: whether the one-time Grimoire Cloud offer was shown on this device. */
const val CLOUD_INTRO_SEEN_KEY = "cloud_intro_seen"

@Singleton
class OnboardingPreferences @Inject constructor(store: PreferenceStore) {

    /** Whether the first-run welcome flow (app + reading languages) is done. */
    val done = store.getBoolean("onboarding_done", false)

    /**
     * Whether this device has already offered Grimoire Cloud sign-in (in setup or via the
     * one-time sheet). Device-only: never exported in backups and never synced.
     */
    val cloudIntroSeen = store.getBoolean(CLOUD_INTRO_SEEN_KEY, false)
}
