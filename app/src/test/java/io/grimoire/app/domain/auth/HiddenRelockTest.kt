package io.grimoire.app.domain.auth

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HiddenRelockTest {
    private var locks = 0
    private var mayInstall = false
    private var asleep = 0L
    /** What Android tells the app on the way home or to the recent apps. */
    private var turnedAway: (() -> Unit)? = null

    private fun TestScope.relock() = HiddenRelock(
        backgroundScope, { currentTime + asleep }, { mayInstall },
        { left -> turnedAway = left; { turnedAway = null } }, { locks++ },
    )

    private fun TestScope.after(seconds: Int) {
        advanceTimeBy(seconds * 1000L)
        runCurrent()
    }

    @Test fun theTimeAwayCountsFromTheScreenTurningOffWhenTheDeviceSleepsBeforeTheAppIsLeft() = runTest {
        val relock = relock()
        relock.started()
        turnedAway!!() // Screen went dark before the delayed process stop.
        asleep = 600_000
        relock.left()
        relock.returned()
        assertEquals(1, locks)
    }

    @Test fun leavingShortlyBeforeTheLimitStillHasTheUsualHalfMinute() = runTest {
        val relock = relock()
        relock.started()
        // The installer is open over the app before it covers it.
        after(105)
        relock.left()
        after(16)
        assertNull(turnedAway)
        relock.returned()
        assertEquals(0, locks)

        relock.started()
        after(105)
        relock.left()
        after(29)
        assertEquals(0, locks)
        after(1)
        assertEquals(1, locks)
    }

    @Test fun asleepWithoutEverBeingLeftLocksOnTheWayBackToo() = runTest {
        val relock = relock()
        relock.started()
        turnedAway!!()
        asleep = 600_000
        relock.resumed()
        relock.resumed()
        assertEquals(1, locks)
        relock.left()
        after(5)
        relock.returned()
        assertEquals(1, locks)
    }

    @Test fun turningAwayForAMomentDoesNotShortenALaterAbsence() = runTest {
        val relock = relock()
        relock.started()
        turnedAway!!()
        after(5)
        relock.resumed()
        after(60)
        relock.left()
        after(29)
        relock.returned()

        // The app never lost the reader, so Android says nothing about it coming back.
        relock.started()
        turnedAway!!()
        relock.ended()
        after(600)
        relock.left()
        after(29)
        relock.returned()
        assertEquals(0, locks)
    }

    @Test fun aTripEndsAtItsLimitAlsoWhenTheAppIsNeverLeft() = runTest {
        val relock = relock()
        relock.started()
        after(121)
        assertNull(turnedAway)
        assertEquals(0, locks)
    }

    @Test fun thereIsNeverMoreThanOneWatcherAndNoneAfterATrip() = runTest {
        var watching = 0
        val relock = HiddenRelock(backgroundScope, { currentTime }, { false }, { leave ->
            assertEquals(0, watching)
            watching++
            turnedAway = leave
            val stop: () -> Unit = { watching--; turnedAway = null }
            stop
        }) { locks++ }
        repeat(2) {
            relock.started()
            relock.left()
            after(45)
            relock.returned()
            relock.ended()
            assertEquals(0, watching)
        }
        assertEquals(0, locks)
        relock.started()
        relock.started()
        turnedAway!!()
        relock.ended()
        assertEquals(0, watching)
    }

    @Test fun leavingForAnotherAppLocksAfterHalfAMinute() = runTest {
        val relock = relock()
        relock.left()
        after(29)
        assertEquals(0, locks)
        after(1)
        assertEquals(1, locks)
    }

    @Test fun aShortLookElsewhereDoesNotLock() = runTest {
        val relock = relock()
        relock.left()
        after(29)
        relock.returned()
        after(600)
        assertEquals(0, locks)
    }

    @Test fun theSettingOpenedFromAnOfferHasTwoMinutesFromTheTapOn() = runTest {
        val relock = relock()
        relock.started()
        after(5)
        relock.left()
        after(100)
        relock.returned()
        relock.ended()
        after(600)
        assertEquals(0, locks)
        assertNull(turnedAway)
    }

    @Test fun aLongAbsenceLocksOnThatTripToo() = runTest {
        val relock = relock()
        relock.started()
        relock.left()
        after(119)
        assertEquals(0, locks)
        after(1)
        assertEquals(1, locks)
        assertNull(turnedAway)
        relock.returned()
        assertEquals(1, locks)
    }

    @Test fun aSleepingDeviceDoesNotStopTheClock() = runTest {
        val relock = relock()
        relock.started()
        relock.left()
        after(10)
        asleep = 600_000
        relock.returned()
        assertEquals(1, locks)
        relock.left()
        asleep += 600_000
        relock.returned()
        assertEquals(2, locks)
    }

    @Test fun theScreenTurningOffOrGoingHomeEndsTheLongerTime() = runTest {
        val relock = relock()
        relock.started()
        relock.left()
        after(10)
        turnedAway!!()
        assertNull(turnedAway)
        after(19)
        assertEquals(0, locks)
        after(1)
        assertEquals(1, locks)

        relock.returned()
        relock.started()
        relock.left()
        after(50)
        turnedAway!!()
        runCurrent()
        assertEquals(2, locks)
    }

    @Test fun goingHomeFromTheInstallerItselfCountsAsLeaving() = runTest {
        val relock = relock()
        relock.started()
        turnedAway!!()
        relock.left()
        after(30)
        assertEquals(1, locks)
    }

    @Test fun onlyTheOneTripIsLonger() = runTest {
        val relock = relock()
        relock.started()
        relock.left()
        after(60)
        relock.returned()
        relock.left()
        after(30)
        assertEquals(1, locks)

        relock.returned()
        relock.started()
        relock.ended()
        relock.left()
        after(30)
        assertEquals(2, locks)
    }

    @Test fun theScreenTurningOffLocksAtOnce() = runTest {
        val relock = relock()
        relock.screenOff()
        assertEquals(1, locks)
        // Android says later that the app was left, and it comes back within the half minute.
        relock.left()
        after(5)
        relock.returned()
        after(600)
        assertEquals(1, locks)
    }

    @Test fun theScreenTurningOffDuringATripLocksAndEndsIt() = runTest {
        val relock = relock()
        relock.started()
        relock.left()
        after(10)
        relock.screenOff()
        assertEquals(1, locks)
        assertNull(turnedAway)
        after(600)
        assertEquals(1, locks)
        relock.ended()
        relock.returned()
        assertEquals(1, locks)
        // Unlocked again, the usual half minute counts and no more than that.
        relock.left()
        after(30)
        assertEquals(2, locks)
    }

    @Test fun anInstallerThatNeedsNoSettingGetsNoLongerTime() = runTest {
        mayInstall = true
        val relock = relock()
        relock.started()
        assertNull(turnedAway)
        relock.left()
        after(30)
        assertEquals(1, locks)
    }
}
