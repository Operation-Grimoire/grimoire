package io.grimoire.app.data.sync

import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.sync.BookRest
import io.grimoire.reading.sync.FetchPause
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** What the runner does when the app is left, when a place is about to be shown, and at the account's daily limit. */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncRunnerSendingTest {
    private val remote = StandInRemote()
    private val install = LibraryInstall(remote, Random(1), Random(2))
    private val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
    private val connection = SyncConnection(SyncSession("owner", "http://127.0.0.1:1") { "token" }, INTERVAL)
    private var enqueued = 0
    private var incognito = false

    private fun TestScope.runner() = SyncRunner(
        database = install.database,
        scope = backgroundScope,
        device = SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
        remoteFor = { remote },
        changes = changes,
        clock = SyncClock.wallOnly { testScheduler.currentTime },
        random = Random(1),
    )

    private fun TestScope.leaving(runner: SyncRunner) = SendOnLeave(runner, backgroundScope, { incognito }) { enqueued++ }

    /** A runner that has just synced, with a chapter the reader can move in. */
    private suspend fun TestScope.synced(): SyncRunner {
        val novel = install.save(NovelEntity(sourceId = 17, url = "/n/1", title = "Novel 1", favorite = true))
        install.save(ChapterEntity(novelId = novel, url = "/c/1", name = "Chapter 1"))
        val runner = runner()
        runner.start(connection)
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)
        remote.calls.clear()
        return runner
    }

    private suspend fun scrollTo(progress: Double) {
        install.exec("UPDATE chapters SET readProgress = ?", progress)
        changes.emit(Unit)
    }

    private fun count(from: String): Long = install.database.sql.query("SELECT COUNT(*) FROM $from") { it.long(0)!! }.single()

    /** The answer at the daily limit, as the client reads it: not an answer about the changes. */
    private fun limit(seconds: Long?) = SyncRemoteException(
        RemoteFailure.UNAVAILABLE, "Too many changes today", retryAfterSeconds = seconds, throttled = true,
    )

    private fun waiting() = count("sync_outbox WHERE rejection IS NULL") + count("sync_changes")

    // Leaving the app

    @Test fun leavingSendsThePlaceAtOnce() = runTest {
        val runner = synced()
        advanceTimeBy(1_000)
        scrollTo(0.4)
        runCurrent()
        leaving(runner).left()
        runCurrent()
        assertEquals(listOf("pull", "push 1", "pull"), remote.calls)
        assertEquals(1, enqueued)
        // The work the system then runs finds nothing left to do.
        remote.calls.clear()
        assertEquals(SyncRunner.Sending.DONE, sendAfterLeaving(runner) { incognito })
        assertEquals(emptyList<String>(), remote.calls)
    }

    @Test fun aPauseKeepsReadingChangesWithoutWakingTheWorker() = runTest {
        val runner = synced()
        scrollTo(0.25)
        remote.refusal = SyncRemoteException(RemoteFailure.QUOTA_EXCEEDED, quotaCode = "devices")
        runner.syncNow()
        runCurrent()
        assertNull(runner.live.value)
        assertTrue(waiting() > 0)
        remote.calls.clear()
        remote.sent.clear()
        advanceTimeBy(1_000)
        scrollTo(0.75)
        leaving(runner).left()
        runner.returned()
        runner.nudge()
        runner.refresh()
        assertFalse(runner.latest())
        assertEquals(SyncRunner.Sending.STOPPED, sendAfterLeaving(runner) { false })
        advanceTimeBy(INTERVAL * 3)
        assertEquals(0, enqueued)
        assertTrue(remote.calls.isEmpty())
        assertEquals(1L, count("chapters WHERE readProgress = 0.75"))
        assertTrue(waiting() > 0)

        assertTrue(runner.syncNow())
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)
        assertTrue(runner.live.value != null)
        assertTrue(remote.sent.any { (it.edit as? SyncEdit.PutChapterState)?.progress?.fraction == 0.75 })
    }

    @Test fun leavingWithNothingToSendAsksForNothing() = runTest {
        val runner = synced()
        advanceTimeBy(SyncRunner.SPACING * 2)
        leaving(runner).left()
        runCurrent()
        assertEquals(emptyList<String>(), remote.calls)
        assertEquals(0, enqueued)
    }

    @Test fun nothingIsSentFromIncognitoOrAfterSigningOut() = runTest {
        val runner = synced()
        scrollTo(0.4)
        incognito = true
        leaving(runner).left()
        runCurrent()
        assertEquals(SyncRunner.Sending.STOPPED, sendAfterLeaving(runner) { incognito })
        assertEquals(emptyList<String>(), remote.calls)
        assertEquals(0, enqueued)

        incognito = false
        runner.leave()
        leaving(runner).left()
        val before = testScheduler.currentTime
        assertEquals(SyncRunner.Sending.STOPPED, sendAfterLeaving(runner) { incognito })
        assertEquals(START_TIMEOUT, testScheduler.currentTime - before)
        assertEquals(emptyList<String>(), remote.calls)
        assertEquals(0, enqueued)
    }

    @Test fun signingOutForgetsTheWaitsOfAutomaticDownloadsAndNoDeletion() = runTest {
        val runner = synced()
        LockerMarks.deleted(install.database.sql, "nvl_deleted", here = "a".repeat(64), known = true)
        LockerMarks.setPause(install.database.sql, FetchPause(FetchPause.Reason.REFUSED, 1, 5, null))
        install.exec(
            "INSERT INTO sync_novels (id, sourceId, url, inLibrary, membershipRevision, overrides, seq, hlc, generation) VALUES ('nvl_bad', 7, '/bad', 1, 1, 0, 1, '1', 1)",
        )
        LockerMarks.rest(install.database.sql, "nvl_bad", "b".repeat(64), BookRest(BookRest.Reason.UNREADABLE, 1, 5, 1))
        assertEquals(3L, count("locker_marks"))
        runner.leave()
        assertEquals(listOf("nvl_deleted"), install.database.sql.query("SELECT novelId FROM locker_marks") { it.text(0) })
    }

    @Test fun leavingOfflineLeavesItToTheSystem() = runTest {
        val runner = synced()
        remote.failures += RemoteFailure.UNAVAILABLE
        scrollTo(0.4)
        leaving(runner).left()
        runCurrent()
        assertEquals(1, remote.calls.size)
        assertEquals(1, enqueued)
        assertTrue((runner.status.value as SyncStatus.Failed).next != null)

        // The network is back: the work does not sit out the runner's own wait.
        remote.calls.clear()
        assertEquals(SyncRunner.Sending.DONE, sendAfterLeaving(runner) { incognito })
        assertEquals(listOf("pull", "push 1", "pull"), remote.calls)
    }

    @Test fun theWorkWaitsForTheRunnerToStartAndNoLongerThanItsLimit() = runTest {
        val runner = synced()
        runner.stop()
        scrollTo(0.4)
        val sending = async { sendAfterLeaving(runner) { incognito } }
        advanceTimeBy(START_TIMEOUT / 2)
        runner.start(connection)
        runCurrent()
        assertEquals(SyncRunner.Sending.DONE, sending.await())

        // A service that never answers does not keep the device awake.
        scrollTo(0.5)
        remote.hold = CompletableDeferred()
        val before = testScheduler.currentTime
        assertEquals(SyncRunner.Sending.LATER, sendAfterLeaving(runner) { incognito })
        assertEquals(SEND_TIMEOUT, testScheduler.currentTime - before)
    }

    @Test fun theWorkStopsWhenOnlyAPersonCanHelp() = runTest {
        val runner = synced()
        scrollTo(0.4)
        remote.failures += RemoteFailure.SIGNED_OUT
        assertEquals(SyncRunner.Sending.STOPPED, sendAfterLeaving(runner) { incognito })
        remote.calls.clear()
        assertEquals(SyncRunner.Sending.STOPPED, sendAfterLeaving(runner) { incognito })
        assertEquals(emptyList<String>(), remote.calls)
        assertEquals(1L, waiting())
    }

    // Before a place is shown

    @Test fun whatOthersChangedIsBroughtBeforeAPlaceIsShown() = runTest {
        val runner = synced()
        assertTrue(runner.canFetch)
        advanceTimeBy(7_000)
        assertEquals(7_000L, runner.sinceFetch)
        scrollTo(0.4)
        assertTrue(runner.latest())
        // Only fetched: the place of this device goes at its own time.
        assertEquals(listOf("pull"), remote.calls)
        assertEquals(0L, runner.sinceFetch)
        assertEquals(1L, waiting())
    }

    @Test fun aSlowAnswerIsNotWaitedForButStillArrives() = runTest {
        val runner = synced()
        val hold = CompletableDeferred<Unit>()
        remote.hold = hold
        assertNull(withTimeoutOrNull(1_500) { runner.latest() })
        assertEquals(1_500L, testScheduler.currentTime)
        hold.complete(Unit)
        runCurrent()
        assertEquals(0L, runner.sinceFetch)
        assertEquals(listOf("pull"), remote.calls)
    }

    @Test fun nothingIsAskedWhileTheRunnerCannotAnswer() = runTest {
        val off = runner()
        assertFalse(off.canFetch)
        assertFalse(off.latest())
        assertNull(off.sinceFetch)

        val runner = synced()
        remote.failures += RemoteFailure.UNAVAILABLE
        runner.syncNow()
        runCurrent()
        remote.calls.clear()
        assertFalse(runner.canFetch)
        assertFalse(runner.latest())
        assertEquals(emptyList<String>(), remote.calls)
    }

    @Test fun someoneWhoWaitsIsNotLeftWaitingWhenSyncStops() = runTest {
        val runner = synced()
        remote.hold = CompletableDeferred()
        val latest = async { runner.latest() }
        runCurrent()
        runner.stop()
        assertFalse(latest.await())
    }

    // News

    @Test fun aNudgeFetchesAndSendsNothing() = runTest {
        val runner = synced()
        advanceTimeBy(1_000)
        scrollTo(0.4)
        runner.nudge()
        runCurrent()
        assertEquals(listOf("pull"), remote.calls)
        assertTrue(runner.status.value is SyncStatus.Synced)
        assertEquals(1_000L, (runner.status.value as SyncStatus.Synced).at)
        // The place still goes at its time.
        remote.calls.clear()
        advanceTimeBy(SyncRunner.READING)
        assertEquals(listOf("pull", "push 1", "pull"), remote.calls)
    }

    @Test fun aReadMarkIsNotHeldBackByAFetchThatCameFirst() = runTest {
        val runner = synced()
        advanceTimeBy(1_000)
        install.exec("UPDATE chapters SET read = 1")
        changes.emit(Unit)
        runner.nudge()
        runCurrent()
        assertEquals(listOf("pull"), remote.calls)
        advanceTimeBy(SyncRunner.SETTLE + 1)
        assertEquals(1, remote.calls.count { it == "push 1" })
    }

    @Test fun fetchingEachMinuteDoesNotPutOffTheSyncAtTheInterval() = runTest {
        val runner = synced()
        while (testScheduler.currentTime < INTERVAL - 60_000) {
            advanceTimeBy(60_000)
            runner.nudge()
        }
        runCurrent()
        val synced = runner.status.value as SyncStatus.Synced
        assertEquals(INTERVAL, synced.next)
    }

    // Marks that were asked for

    @Test fun anOlderMarkThatArrivesIsAnsweredAtOnce() = runTest {
        val runner = synced()
        advanceTimeBy(1_000)
        install.exec("INSERT INTO read_requests (chapterId, read, at) VALUES (1, 0, 900)")
        val novelId = SyncIds.novelId(17L, "/n/1")
        remote.changes += SyncRecord.ChapterState(SyncIds.chapterId(novelId, "/c/1"), novelId, "/c/1", read = true, seq = 1, hlc = Hlc(500, 0, "dev_desktop"))
        // The fetch promotes an older installation's request. It was absent from the
        // outbox before that fetch, so check for a reset before the one immediate push.
        runner.nudge()
        runCurrent()
        assertEquals(listOf("pull", "pull", "push 2", "pull"), remote.calls)
        // A missing label is a separate edit that must survive a reset even if the read is dropped.
        val (label, mark) = remote.sent.takeLast(2)
        val fill = label.edit as SyncEdit.PutChapterState
        assertEquals("Chapter 1", fill.chapterTitle)
        assertNull(fill.read)
        assertEquals(900L, mark.hlc.wallMillis)
        assertEquals(false, (mark.edit as SyncEdit.PutChapterState).read?.read)
        assertEquals(0L, count("chapters WHERE read = 1"))
    }

    @Test fun atTheDailyLimitAnOlderMarkWaitsWithoutAskingAgainAndAgain() = runTest {
        val runner = synced()
        scrollTo(0.4)
        remote.pushRefusals += limit(20 * 3_600)
        runner.syncNow()
        runCurrent()
        install.exec("INSERT INTO read_requests (chapterId, read, at) VALUES (1, 0, 900)")
        val novelId = SyncIds.novelId(17L, "/n/1")
        remote.changes += SyncRecord.ChapterState(SyncIds.chapterId(novelId, "/c/1"), novelId, "/c/1", read = true, seq = 1, hlc = Hlc(500, 0, "dev_desktop"))
        remote.calls.clear()
        runner.nudge()
        runCurrent()
        assertEquals(listOf("pull"), remote.calls)
        assertEquals(0L, count("chapters WHERE read = 1"))
    }

    @Test fun signingOutForgetsWhatThisDeviceKept() = runTest {
        val runner = synced()
        install.exec("INSERT INTO kept_places (chapterId, fraction, keptAt) VALUES (1, 0.8, 0)")
        install.exec("INSERT INTO read_requests (chapterId, read, at) VALUES (1, 0, 0)")
        runner.stop()
        assertEquals("A pause keeps them", 2L, count("kept_places") + count("read_requests"))
        runner.leave()
        assertEquals(0L, count("kept_places") + count("read_requests"))
    }

    // Coming back

    @Test fun comingBackCutsTheWaitAfterAFailureShortButEndsNoHalt() = runTest {
        val runner = synced()
        repeat(4) { remote.failures += RemoteFailure.UNAVAILABLE }
        runner.syncNow()
        // Three failures: the next wait is four times the first.
        advanceTimeBy(SyncRunner.RETRY_BASE * 3 + 1)
        assertEquals(3, remote.pulls())
        // At once after the last try there is nothing new to learn.
        runner.returned()
        runCurrent()
        assertEquals(3, remote.pulls())
        advanceTimeBy(SyncRunner.SPACING)
        runner.returned()
        runCurrent()
        assertEquals(4, remote.pulls())

        advanceTimeBy(SyncRunner.SPACING)
        runner.returned()
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)

        remote.failures += RemoteFailure.SIGNED_OUT
        runner.syncNow()
        runCurrent()
        remote.calls.clear()
        advanceTimeBy(INTERVAL)
        runner.returned()
        runCurrent()
        assertEquals(emptyList<String>(), remote.calls)
    }

    // The daily limit

    @Test fun atTheDailyLimitNothingIsLostAndNewsStillArrives() = runTest {
        val runner = synced()
        // The stand-in refused the novel's own edit.
        val refused = (runner.status.value as SyncStatus.Synced).rejected
        scrollTo(0.4)
        remote.pushRefusals += limit(20 * 3_600)
        runner.syncNow()
        runCurrent()
        assertEquals(listOf("pull", "push 1", "pull"), remote.calls)
        assertEquals(1L, waiting())
        val synced = runner.status.value as SyncStatus.Synced
        assertEquals(SyncRunner.MAX_HELD, synced.sendsAt)
        assertEquals(refused, synced.rejected)

        // News is fetched at every interval and nudge, and nothing is pushed.
        remote.calls.clear()
        runner.nudge()
        runCurrent()
        assertEquals(listOf("pull"), remote.calls)
        scrollTo(0.5)
        advanceTimeBy(SyncRunner.MAX_HELD - testScheduler.currentTime - 1)
        assertTrue("${remote.pulls()} pulls", remote.pulls() >= 4)
        assertFalse(remote.calls.any { it.startsWith("push") })
        assertEquals(SyncRunner.MAX_HELD, (runner.status.value as SyncStatus.Synced).sendsAt)
        assertTrue(runner.canFetch)

        // After an hour it is tried again, whatever the service said; the newest place goes.
        remote.calls.clear()
        advanceTimeBy(2)
        assertEquals(listOf("pull", "push 1", "pull"), remote.calls)
        assertEquals(0L, waiting())
        assertNull((runner.status.value as SyncStatus.Synced).sendsAt)
    }

    @Test fun aLimitThatHoldsIsAskedAboutOnceAnHour() = runTest {
        val runner = synced()
        repeat(100) { remote.pushRefusals += limit(20 * 3_600) }
        scrollTo(0.4)
        advanceTimeBy(8 * 3_600_000L)
        val pushes = remote.calls.count { it.startsWith("push") }
        assertTrue("$pushes pushes", pushes in 7..9)
        assertEquals(1L, waiting())
        assertTrue((runner.status.value as SyncStatus.Synced).sendsAt != null)
    }

    @Test fun aPersonIsAlwaysTriedForOnceAtTheLimit() = runTest {
        val runner = synced()
        scrollTo(0.4)
        repeat(2) { remote.pushRefusals += limit(20 * 3_600) }
        runner.syncNow()
        runCurrent()
        remote.calls.clear()
        runner.syncNow()
        runCurrent()
        assertEquals(1, remote.calls.count { it.startsWith("push") })
        runner.syncNow()
        runCurrent()
        assertEquals(0L, waiting())
    }

    @Test fun openingTheAppTriesAgainAfterAWhile() = runTest {
        val runner = synced()
        scrollTo(0.4)
        remote.pushRefusals += limit(20 * 3_600)
        runner.syncNow()
        runCurrent()
        remote.calls.clear()
        advanceTimeBy(SyncRunner.SPACING)
        runner.returned()
        runCurrent()
        assertFalse(remote.calls.any { it.startsWith("push") })
        advanceTimeBy(SyncRunner.RETRY_ON_RETURN)
        remote.calls.clear()
        runner.returned()
        runCurrent()
        assertEquals(1, remote.calls.count { it.startsWith("push") })
        assertEquals(0L, waiting())
    }

    @Test fun leavingAtTheLimitDoesNotPushAgainButIsNotForgotten() = runTest {
        val runner = synced()
        scrollTo(0.4)
        remote.pushRefusals += limit(20 * 3_600)
        runner.syncNow()
        runCurrent()
        remote.calls.clear()
        leaving(runner).left()
        runCurrent()
        assertEquals(1, enqueued)
        assertEquals(SyncRunner.Sending.LATER, sendAfterLeaving(runner) { incognito })
        assertEquals(emptyList<String>(), remote.calls)
        assertEquals(1L, waiting())
    }

    /** The service names the time a change more fits: that is the wait, and news comes meanwhile. */
    @Test fun aStatedWaitIsWaitedOutAndNoLonger() = runTest {
        val runner = synced()
        scrollTo(0.4)
        remote.pushRefusals += limit(144)
        runner.syncNow()
        runCurrent()
        assertEquals(144_000L, (runner.status.value as SyncStatus.Synced).sendsAt)
        remote.calls.clear()
        advanceTimeBy(60_000)
        scrollTo(0.5)
        runner.nudge()
        advanceTimeBy(83_999)
        assertEquals("Only fetches", setOf("pull"), remote.calls.toSet())
        remote.calls.clear()
        advanceTimeBy(2)
        assertEquals(listOf("pull", "push 1", "pull"), remote.calls)
        assertEquals(0.5, (remote.sent.last().edit as SyncEdit.PutChapterState).progress?.fraction)
        assertEquals(0L, waiting())
    }

    @Test fun readingAtTheLimitAsksTheServiceForNothing() = runTest {
        val runner = synced()
        scrollTo(0.4)
        remote.pushRefusals += limit(20 * 3_600)
        runner.syncNow()
        runCurrent()
        // Another chapter is marked too, so that more than a place waits.
        install.exec("UPDATE chapters SET read = 1")
        remote.calls.clear()
        repeat(60) { scrollTo(0.41 + it / 1_000.0); advanceTimeBy(6_000) }
        assertTrue("${remote.pulls()} pulls in six minutes", remote.pulls() <= 6 * 60_000 / INTERVAL + 1)
        assertFalse(remote.calls.any { it.startsWith("push") })
        assertTrue(waiting() > 0)
    }

    @Test fun aChangeMadeAtTheLimitSaysWhenItGoes() = runTest {
        val runner = synced()
        scrollTo(0.4)
        remote.pushRefusals += limit(20 * 3_600)
        runner.syncNow()
        runCurrent()
        install.exec("DELETE FROM sync_outbox")
        install.exec("DELETE FROM sync_changes")
        runner.nudge()
        runCurrent()
        assertNull((runner.status.value as SyncStatus.Synced).sendsAt)
        install.exec("UPDATE chapters SET read = 1")
        changes.emit(Unit)
        advanceTimeBy(SyncRunner.SETTLE + 1)
        assertEquals(SyncRunner.MAX_HELD, (runner.status.value as SyncStatus.Synced).sendsAt)
    }

    @Test fun whatTheSyncAtTheLimitBroughtIsReported() = runTest {
        val runner = synced()
        scrollTo(0.4)
        remote.pushRefusals += limit(20 * 3_600)
        remote.changes += SyncRecord.Category("cat_theirs", "Theirs", 1, false, seq = 900, hlc = Hlc(1, 0, "dev_theirs"))
        runner.syncNow()
        runCurrent()
        assertEquals(1, (runner.status.value as SyncStatus.Synced).report.pulled)
    }

    @Test fun aShortLimitIsWaitedOutAndNoMore() = runTest {
        val runner = synced()
        scrollTo(0.4)
        remote.pushRefusals += limit(null)
        runner.syncNow()
        runCurrent()
        assertEquals(SyncRunner.RETRY_BASE, (runner.status.value as SyncStatus.Synced).sendsAt)
        advanceTimeBy(SyncRunner.RETRY_BASE + 1)
        assertEquals(0L, waiting())
    }

    @Test fun atTheLimitWithNothingLeftToSendNobodyIsTold() = runTest {
        val runner = synced()
        scrollTo(0.4)
        remote.pushRefusals += limit(20 * 3_600)
        runner.syncNow()
        runCurrent()
        install.exec("DELETE FROM sync_outbox")
        install.exec("DELETE FROM sync_changes")
        runner.nudge()
        runCurrent()
        assertNull((runner.status.value as SyncStatus.Synced).sendsAt)
    }

    private companion object {
        const val INTERVAL = 15 * 60_000L
    }
}
