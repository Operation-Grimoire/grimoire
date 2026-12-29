package io.grimoire.app.domain.auth

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class InstallerRelockTest {
    private var locks = 0
    private var asleep = 0L
    private var signal: (() -> Unit)? = null

    private fun TestScope.relock() = HiddenRelock(
        backgroundScope, { currentTime + asleep }, { false },
        { left -> signal = left; { signal = null } }, { locks++ },
    )

    @Test fun homeThenInstallerResultThenSleepBeforeTheDelayedProcessStop() = runTest {
        val relock = relock()
        relock.started()
        signal!!() // Home, while Android is also returning the installer result.
        relock.ended()
        // Screen off after the result, before ProcessLifecycleOwner's delayed stop.
        assertNull(signal)
        asleep = 60_000
        relock.left()
        relock.returned()
        relock.resumed()
        assertEquals("Home was real and the screen was off for a minute", 1, locks)
    }

    @Test fun recentAppsOverTheInstallerForAMinuteWithoutAProcessStop() = runTest {
        val relock = relock()
        relock.started()
        signal!!()
        advanceTimeBy(60_000)
        // A covering UI can take focus without ever stopping the underlying activity.
        relock.resumed()
        assertEquals("A minute away in Recents must lock on resume", 1, locks)
    }

    @Test fun aConfirmedHomeDepartureStillCountsFromHomeWhenTheInstallerAnswersBeforeStop() = runTest {
        val relock = relock()
        relock.started()
        signal!!()
        relock.ended()
        advanceTimeBy(700) // ProcessLifecycleOwner reports stop late.
        relock.left()
        advanceTimeBy(29_500)
        relock.returned()
        assertEquals("Back 30.2 seconds after Home", 1, locks)
    }
}
