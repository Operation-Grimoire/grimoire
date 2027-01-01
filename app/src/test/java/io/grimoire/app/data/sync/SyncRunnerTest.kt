package io.grimoire.app.data.sync

import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.reading.ActiveReaderTracker
import io.grimoire.reading.sync.ChapterProgress
import io.grimoire.reading.sync.ExtensionPlatform
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.PullResponse
import io.grimoire.reading.sync.SyncPause
import io.grimoire.reading.sync.BookStorageExceededException
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncAccountException
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncFeatures
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncReport
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import io.grimoire.reading.sync.queueRepoAdd
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Random

@OptIn(ExperimentalCoroutinesApi::class)
class SyncRunnerTest {
    private val remote = StandInRemote()

    /** The app's database with the sync tables. Its own engine is not used: the runner makes its own. */
    private val install = LibraryInstall(remote, Random(1), Random(2))
    private val database = install.database
    private val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
    private val connection = connection()

    private fun connection(account: String = "owner", endpoint: String = "http://127.0.0.1:1", interval: Long = INTERVAL) =
        SyncConnection(SyncSession(account, endpoint, email = "reader@example.test") { "token" }, interval)

    private fun TestScope.runner(
        clock: SyncClock = SyncClock.wallOnly { testScheduler.currentTime },
        remoteFor: (SyncSession) -> SyncRemote = { remote },
        books: SyncedBookFiles? = null,
        extensions: Boolean = false,
    ) = SyncRunner(
        database = database,
        scope = backgroundScope,
        device = SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
        remoteFor = remoteFor,
        changes = changes,
        clock = clock,
        random = Random(1),
        settleMillis = SETTLE,
        books = books,
        extensionsEnabled = { extensions },
    )

    /** Book Locker files as the runner moves them: [upload] says what each sync does. */
    private class Books(val upload: suspend (queue: suspend (SyncEdit) -> Unit) -> Boolean) : SyncedBookFiles {
        val reports = ArrayList<SyncReport>()
        var resets = 0
        override suspend fun synced(report: SyncReport) { reports += report }
        override suspend fun upload(session: SyncSession, queue: suspend (SyncEdit) -> Unit): Boolean = upload.invoke(queue)
        override fun reset() { resets++ }
    }

    @Test fun aZeroLockerLimitPausesOnceAndRetriesWithTheSameSession() = runTest {
        var attempts = 0
        val books = Books {
            if (++attempts == 1) throw BookStorageExceededException(100, 0, "Paused")
            false
        }
        val runner = runner(books = books)
        runner.start(connection)
        runCurrent()
        assertEquals(SyncPause.PLAN_ENDED, (runner.status.value as SyncStatus.Failed).pause)
        assertNull(runner.live.value)
        runner.changed()
        advanceTimeBy(INTERVAL * 3)
        assertEquals(1, attempts)
        runner.syncNow()
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)
        assertEquals(2, attempts)
        assertEquals(0, books.resets)
        assertEquals(connection, runner.connection)
    }

    @Test fun aBookFileThatFailsNeverFailsTheSync() = runTest {
        val books = Books { throw IllegalStateException("The locker is gone") }
        val runner = runner(books = books)
        runner.start(connection)
        runCurrent()
        assertEquals(SyncStatus.Synced(SyncReport(fullResync = true, completedPull = true), 0, INTERVAL), runner.status.value)
        assertEquals(listOf("register", "pull"), remote.calls)
        assertEquals(listOf(SyncReport(fullResync = true, completedPull = true)), books.reports)
    }

    @Test fun aFileQueuedAfterASyncIsSentInOneMoreAtOnce() = runTest {
        var once = true
        val books = Books { queue ->
            if (once) queue(SyncEdit.PutCategory("cat_book", "Books"))
            once.also { once = false }
        }
        val runner = runner(books = books)
        runner.start(connection)
        runCurrent()
        assertEquals(listOf("register", "pull", "push 1", "pull"), remote.calls)
        val synced = runner.status.value as SyncStatus.Synced
        assertEquals(SyncReport(pushed = 1, rejected = 1, fullResync = true, completedPull = true), synced.report)
        assertEquals(2, books.reports.size)
    }

    @Test fun leavingSyncResetsBookLockerState() = runTest {
        val books = Books { false }
        val runner = runner(books = books)
        runner.start(connection)
        runCurrent()
        assertEquals(0, books.resets)
        runner.leave()
        assertEquals(1, books.resets)
    }

    private fun triggers(): Int = database.sql.query("SELECT COUNT(*) FROM sqlite_master WHERE type = 'trigger' AND name LIKE 'sync_capture_%'") {
        it.long(0)!!.toInt()
    }.single()

    private fun count(table: String): Long = database.sql.query("SELECT COUNT(*) FROM $table") { it.long(0)!! }.single()

    private fun exec(sql: String, vararg args: Any?) = database.sql.execute(sql, args.toList())

    private fun addNovel(n: Int, favorite: Boolean = true) =
        install.save(NovelEntity(sourceId = 17, url = "/n/$n", title = "Novel $n", favorite = favorite))

    @Test fun nothingRunsBeforeStart() = runTest {
        val runner = runner()
        assertFalse(runner.syncNow())
        changes.emit(Unit)
        advanceTimeBy(INTERVAL * 3)
        assertEquals(SyncStatus.Off, runner.status.value)
        assertEquals(emptyList<String>(), remote.calls)
        assertEquals(0, triggers())
        assertEquals(0L, count("sync_state"))
    }

    @Test fun startSyncsAtOnceAndThenEveryInterval() = runTest {
        val runner = runner()
        runner.start(connection)
        runCurrent()
        assertTrue(triggers() > 0)
        assertEquals(listOf("register", "pull"), remote.calls)
        assertEquals(SyncStatus.Synced(SyncReport(fullResync = true, completedPull = true), 0, INTERVAL), runner.status.value)
        assertEquals(connection, runner.connection)

        advanceTimeBy(INTERVAL - 1)
        assertEquals(1, remote.pulls())
        advanceTimeBy(2)
        assertEquals(2, remote.pulls())
        advanceTimeBy(INTERVAL)
        assertEquals(3, remote.pulls())
    }

    @Test fun quietFetchWithPausedExtensionPullsOnlyOnceAndStillSendsNewLibraryWork() = runTest {
        val enabledRemote = object : SyncRemote by remote {
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse =
                remote.pull(deviceId, cursor, limit).copy(features = SyncFeatures(extensions = true))
        }
        val runner = runner(remoteFor = { enabledRemote }, extensions = true)
        runner.start(connection)
        runCurrent()
        install.sync {
            val current = checkNotNull(state())
            saveState(current.copy(extensionsAccepted = Hlc(600_000L, 64_512, current.deviceId)))
            queueRepoAdd("https://repo.example.org/index.json", ExtensionPlatform.ANDROID)
        }
        remote.calls.clear()
        runner.nudge()
        runCurrent()
        assertEquals(listOf("pull"), remote.calls)
        assertTrue((runner.status.value as SyncStatus.Synced).report.unsent)
        remote.calls.clear()
        assertTrue(runner.latest())
        runCurrent()
        assertEquals(listOf("pull"), remote.calls)
        assertTrue((runner.status.value as SyncStatus.Synced).report.unsent)

        // A real library change discovered by a quiet fetch must still be sent immediately.
        remote.calls.clear()
        addNovel(777)
        runner.nudge()
        runCurrent()
        assertTrue(remote.calls.any { it.startsWith("push ") })
        assertEquals(1L, count("sync_extension_outbox"))
        runner.stop()
    }

    @Test fun theFirstStartSendsTheLibrary() = runTest {
        addNovel(1)
        addNovel(2)
        val runner = runner()
        runner.start(connection)
        runCurrent()
        assertEquals(listOf("register", "push 2", "pull"), remote.calls)
        assertEquals(SyncReport(pushed = 2, rejected = 2, fullResync = true, completedPull = true), (runner.status.value as SyncStatus.Synced).report)
        runner.syncNow()
        runCurrent()
        val next = runner.status.value as SyncStatus.Synced
        assertEquals(0, next.report.rejected)
        assertEquals(2, next.rejected)
    }

    @Test fun aChangeSyncsOnceItSettles() = runTest {
        val runner = runner()
        runner.start(connection)
        runCurrent()
        remote.calls.clear()

        addNovel(1)
        changes.emit(Unit)
        advanceTimeBy(SETTLE - 1_000)
        // More changes push the sync back until they stop.
        addNovel(2)
        changes.emit(Unit)
        advanceTimeBy(SETTLE - 1)
        assertEquals(emptyList<String>(), remote.calls)
        advanceTimeBy(2)
        assertEquals(listOf("push 2", "pull"), remote.calls)
    }

    @Test fun aChangeTheMirrorDidNotNoteSyncsNothing() = runTest {
        val runner = runner()
        runner.start(connection)
        runCurrent()
        remote.calls.clear()

        // A table changed, but nothing sync keeps: a novel outside the library.
        addNovel(9, favorite = false)
        changes.emit(Unit)
        advanceTimeBy(SETTLE * 2)
        assertEquals(emptyList<String>(), remote.calls)
    }

    private suspend fun scrollTo(progress: Double) {
        exec("UPDATE chapters SET readProgress = ?", progress)
        changes.emit(Unit)
    }

    @Test fun progressIsSentWhenTheReaderRests() = runTest {
        install.save(ChapterEntity(novelId = addNovel(1), url = "/c/1", name = "Chapter 1"))
        val runner = runner()
        runner.start(connection)
        advanceTimeBy(SyncRunner.READING)
        remote.calls.clear()

        // Reading on: each stop puts the sync off.
        for (n in 1..10) {
            scrollTo(n / 20.0)
            advanceTimeBy(SETTLE - 1)
        }
        assertEquals(emptyList<String>(), remote.calls)
        assertEquals(1L, count("sync_changes"))
        advanceTimeBy(2)
        // Another device may have gone further: that comes first.
        assertEquals(listOf("pull", "push 1", "pull"), remote.calls)
        assertEquals(ChapterProgress(0.5), (remote.sent.last().edit as SyncEdit.PutChapterState).progress)
        // The reader rests on: nothing more to send.
        advanceTimeBy(SyncRunner.READING * 2)
        assertEquals(2, remote.pulls())
    }

    @Test fun aReaderWhoNeverRestsIsSentOnceAMinute() = runTest {
        install.save(ChapterEntity(novelId = addNovel(1), url = "/c/1", name = "Chapter 1"))
        val runner = runner()
        runner.start(connection)
        advanceTimeBy(SyncRunner.READING)
        remote.calls.clear()

        // Scrolling on every second, for five minutes.
        for (n in 1..300) {
            scrollTo(n / 400.0)
            advanceTimeBy(1_000)
        }
        val pushes = remote.calls.count { it.startsWith("push") }
        assertTrue("$pushes pushes", pushes in 4..5)
        assertEquals(List(pushes) { listOf("pull", "push 1", "pull") }.flatten(), remote.calls)
    }

    @Test fun progressAloneKeepsItsDistanceFromTheLastSync() = runTest {
        install.save(ChapterEntity(novelId = addNovel(1), url = "/c/1", name = "Chapter 1"))
        val runner = runner()
        runner.start(connection)
        runCurrent()
        remote.calls.clear()

        // A reader who stops every few seconds.
        for (n in 1..4) {
            scrollTo(n / 10.0)
            advanceTimeBy(SETTLE + 1)
        }
        assertEquals(emptyList<String>(), remote.calls)
        advanceTimeBy(SyncRunner.READING - testScheduler.currentTime + 1)
        assertEquals(listOf("pull", "push 1", "pull"), remote.calls)

        // Anything else goes as soon as it settles, and the progress with it.
        remote.calls.clear()
        scrollTo(1.0)
        advanceTimeBy(1_000)
        exec("UPDATE chapters SET read = 1")
        changes.emit(Unit)
        advanceTimeBy(SETTLE + 1)
        assertEquals(listOf("pull", "push 1", "pull"), remote.calls)
    }

    @Test fun firstPlaceAfterOpeningAChapterGoesOutAfterSettleThenWaitsAMinute() = runTest {
        val novel = addNovel(1)
        install.save(ChapterEntity(novelId = novel, url = "/c/1", name = "Chapter 1"))
        install.save(ChapterEntity(novelId = novel, url = "/c/2", name = "Chapter 2"))
        val runner = runner()
        runner.start(connection)
        runCurrent()
        remote.calls.clear()

        // Opening a chapter sends the resume after settle.
        install.open(novel, "/c/1", at = 1_000L)
        changes.emit(Unit)
        advanceTimeBy(SETTLE + 1)
        assertEquals(listOf("pull", "push 1", "pull"), remote.calls)
        assertTrue(remote.sent.last().edit is SyncEdit.PutResume)

        // The first reading place after opening goes out after 5 s, not 60 s.
        remote.calls.clear()
        advanceTimeBy(10_000)
        exec("UPDATE chapters SET readProgress = ? WHERE url = '/c/1'", 0.25)
        changes.emit(Unit)
        advanceTimeBy(SETTLE + 1)
        assertEquals(listOf("pull", "push 1", "pull"), remote.calls)
        assertEquals(ChapterProgress(0.25), (remote.sent.last().edit as SyncEdit.PutChapterState).progress)

        // Further places in the same chapter wait the full minute as before.
        remote.calls.clear()
        advanceTimeBy(10_000)
        exec("UPDATE chapters SET readProgress = ? WHERE url = '/c/1'", 0.45)
        changes.emit(Unit)
        advanceTimeBy(SETTLE + 1)
        assertEquals(emptyList<String>(), remote.calls)
        advanceTimeBy(SyncRunner.READING)
        assertEquals(listOf("pull", "push 1", "pull"), remote.calls)
        assertEquals(ChapterProgress(0.45), (remote.sent.last().edit as SyncEdit.PutChapterState).progress)

        // Opening another chapter lets its first place go out after 5 s again.
        remote.calls.clear()
        install.open(novel, "/c/2", at = testScheduler.currentTime)
        changes.emit(Unit)
        advanceTimeBy(SETTLE + 1)
        assertTrue(remote.sent.last().edit is SyncEdit.PutResume)
        remote.calls.clear()
        advanceTimeBy(5_000)
        exec("UPDATE chapters SET readProgress = ? WHERE url = '/c/2'", 0.2)
        changes.emit(Unit)
        advanceTimeBy(SETTLE + 1)
        assertEquals(listOf("pull", "push 1", "pull"), remote.calls)
        assertEquals(ChapterProgress(0.2), (remote.sent.last().edit as SyncEdit.PutChapterState).progress)
    }

    @Test fun mixedBatchWithOldChapterProgressAndNewChapterOpeningStillSendsNewChaptersFirstPlaceAfterSettle() = runTest {
        val novel = addNovel(1)
        install.save(ChapterEntity(novelId = novel, url = "/c/1", name = "Chapter 1"))
        install.save(ChapterEntity(novelId = novel, url = "/c/2", name = "Chapter 2"))
        val runner = runner()
        runner.start(connection)
        runCurrent()

        // Establish chapter 1 as already synced, then scroll ch1 AND immediately open ch2 in one batch.
        install.open(novel, "/c/1", at = 1_000L)
        changes.emit(Unit)
        advanceTimeBy(SETTLE + 1)
        remote.calls.clear()

        advanceTimeBy(5_000)
        exec("UPDATE chapters SET readProgress = ? WHERE url = '/c/1'", 0.8)
        install.open(novel, "/c/2", at = testScheduler.currentTime)
        changes.emit(Unit)
        advanceTimeBy(SETTLE + 1)
        assertEquals(listOf("pull", "push 2", "pull"), remote.calls)

        // Chapter 2's first reading place must still go out after 5 s (not blocked by ch1's progress in the batch).
        remote.calls.clear()
        advanceTimeBy(5_000)
        exec("UPDATE chapters SET readProgress = ? WHERE url = '/c/2'", 0.3)
        changes.emit(Unit)
        advanceTimeBy(SETTLE + 1)
        assertEquals(listOf("pull", "push 1", "pull"), remote.calls)
        assertEquals(ChapterProgress(0.3), (remote.sent.last().edit as SyncEdit.PutChapterState).progress)

        // A second place in chapter 2 then waits the full minute.
        remote.calls.clear()
        advanceTimeBy(5_000)
        exec("UPDATE chapters SET readProgress = ? WHERE url = '/c/2'", 0.6)
        changes.emit(Unit)
        advanceTimeBy(SETTLE + 1)
        assertEquals(emptyList<String>(), remote.calls)
        advanceTimeBy(SyncRunner.READING)
        assertEquals(listOf("pull", "push 1", "pull"), remote.calls)
        assertEquals(ChapterProgress(0.6), (remote.sent.last().edit as SyncEdit.PutChapterState).progress)
    }

    @Test fun aRefreshSyncsOnceAndNotSoonAgain() = runTest {
        val runner = runner()
        runner.refresh()
        runCurrent()
        assertEquals(emptyList<String>(), remote.calls)

        val hold = CompletableDeferred<Unit>()
        remote.hold = hold
        runner.start(connection)
        // Before the first sync began, and while it runs.
        runner.refresh()
        runCurrent()
        runner.refresh()
        remote.hold = null
        hold.complete(Unit)
        runCurrent()
        assertEquals(1, remote.pulls())

        advanceTimeBy(SyncRunner.SPACING - 1)
        runner.refresh()
        runCurrent()
        assertEquals(1, remote.pulls())

        // The app comes back and opens a novel at once.
        advanceTimeBy(1)
        repeat(3) { runner.refresh() }
        runCurrent()
        assertEquals(2, remote.pulls())
        repeat(3) { runner.refresh(); runCurrent() }
        assertEquals(2, remote.pulls())

        // The interval counts from that sync.
        assertEquals(SyncRunner.SPACING + INTERVAL, (runner.status.value as SyncStatus.Synced).next)

        runner.stop()
        advanceTimeBy(SyncRunner.SPACING)
        runner.refresh()
        advanceTimeBy(INTERVAL)
        assertEquals(2, remote.pulls())
    }

    @Test fun aClockSetBackIsNoReasonToWait() = runTest {
        install.save(ChapterEntity(novelId = addNovel(1), url = "/c/1", name = "Chapter 1"))
        var off = 0L
        val runner = runner(clock = SyncClock.wallOnly { testScheduler.currentTime + off })
        runner.start(connection)
        runCurrent()
        advanceTimeBy(1_000)
        off = -3_600_000
        runner.refresh()
        runCurrent()
        assertEquals(2, remote.pulls())

        // Progress by itself goes once it settles, not an hour later.
        off -= 3_600_000
        scrollTo(0.5)
        advanceTimeBy(SETTLE + 1)
        // The novel's own edit was the first push.
        assertEquals(2, remote.calls.count { it == "push 1" })
    }

    @Test fun whatWaitedForAFullPullGoesInTheSyncAfterIt() = runTest {
        val novel = addNovel(1)
        install.save(ChapterEntity(novelId = novel, url = "/c/1", name = "Chapter 1", readProgress = 0.5f))
        install.exec("INSERT INTO sync_changes (kind, localId, field, at) VALUES ('chapter', 1, '${LibraryMirror.BACKFILL}', 0)")
        val runner = runner()
        runner.start(connection)
        runCurrent()
        // The novel went first and was refused; the progress the pull left no gap for goes next.
        assertEquals(listOf("register", "push 1", "pull", "pull", "push 1", "pull"), remote.calls)
        assertTrue((remote.sent.last().edit as SyncEdit.PutChapterState).progress != null)
        assertEquals(0L, count("sync_changes"))
        advanceTimeBy(INTERVAL - 1)
        assertEquals(3, remote.pulls())
    }

    @Test fun aRefreshDoesNotCutABackoffShortOrEndAHalt() = runTest {
        val runner = runner()
        remote.failures.addAll(listOf(RemoteFailure.UNAVAILABLE, RemoteFailure.UNAVAILABLE, RemoteFailure.SIGNED_OUT))
        runner.start(connection)
        advanceTimeBy(SyncRunner.RETRY_BASE + 1)
        assertEquals(2, remote.pulls())
        // The second wait is longer than the spacing.
        advanceTimeBy(SyncRunner.SPACING + 1_000)
        runner.refresh()
        runCurrent()
        assertEquals(2, remote.pulls())

        advanceTimeBy(SyncRunner.RETRY_BASE)
        assertEquals(RemoteFailure.SIGNED_OUT, (runner.status.value as SyncStatus.Failed).failure)
        advanceTimeBy(INTERVAL)
        runner.refresh()
        advanceTimeBy(INTERVAL)
        assertEquals(3, remote.pulls())
    }

    @Test fun aRequestDuringASyncRunsOneMoreAfterIt() = runTest {
        val runner = runner()
        val hold = CompletableDeferred<Unit>()
        remote.hold = hold
        runner.start(connection)
        runCurrent()
        assertEquals(SyncStatus.Syncing, runner.status.value)

        // Several requests while it syncs make one sync after it.
        assertTrue(runner.syncNow())
        assertTrue(runner.syncNow())
        remote.hold = null
        hold.complete(Unit)
        runCurrent()
        assertEquals(2, remote.pulls())
        assertTrue(runner.status.value is SyncStatus.Synced)
    }

    @Test fun aFailingServiceIsAskedAgainLaterAndLater() = runTest {
        val runner = runner()
        repeat(3) { remote.failures.add(RemoteFailure.UNAVAILABLE) }
        runner.start(connection)
        runCurrent()
        assertEquals(SyncStatus.Failed(RemoteFailure.UNAVAILABLE, "UNAVAILABLE", 0, SyncRunner.RETRY_BASE), runner.status.value)

        advanceTimeBy(SyncRunner.RETRY_BASE + 1)
        assertEquals(2, remote.pulls())
        assertEquals(SyncRunner.RETRY_BASE * 3, (runner.status.value as SyncStatus.Failed).next)

        advanceTimeBy(SyncRunner.RETRY_BASE * 2)
        assertEquals(3, remote.pulls())
        assertEquals(SyncRunner.RETRY_BASE * 7, (runner.status.value as SyncStatus.Failed).next)

        // It answers again: the schedule is back to the interval.
        advanceTimeBy(SyncRunner.RETRY_BASE * 4)
        assertEquals(4, remote.pulls())
        val synced = runner.status.value as SyncStatus.Synced
        assertEquals(synced.at + INTERVAL, synced.next)
    }

    @Test fun anotherKindOfFailureStartsTheBackoffOver() = runTest {
        val runner = runner()
        remote.failures.addAll(
            listOf(RemoteFailure.UNAVAILABLE, RemoteFailure.UNAVAILABLE, RemoteFailure.INVALID, RemoteFailure.UNAVAILABLE),
        )
        runner.start(connection)
        advanceTimeBy(SyncRunner.RETRY_BASE * 3 + 1)
        val refused = runner.status.value as SyncStatus.Failed
        assertEquals(RemoteFailure.INVALID, refused.failure)

        advanceTimeBy(INTERVAL)
        val failed = runner.status.value as SyncStatus.Failed
        assertEquals(RemoteFailure.UNAVAILABLE, failed.failure)
        assertEquals(refused.next!! + SyncRunner.RETRY_BASE, failed.next)
    }

    @Test fun aChangeDoesNotCutTheWaitForAFailingServiceShort() = runTest {
        val runner = runner()
        repeat(2) { remote.failures.add(RemoteFailure.UNAVAILABLE) }
        runner.start(connection)
        runCurrent()
        val failed = runner.status.value
        assertEquals(SyncRunner.RETRY_BASE, (failed as SyncStatus.Failed).next)
        remote.calls.clear()

        // Changes settle several times over before the next try.
        repeat(3) { n ->
            addNovel(n)
            changes.emit(Unit)
            advanceTimeBy(SETTLE + 1)
        }
        assertEquals(emptyList<String>(), remote.calls)
        assertEquals(failed, runner.status.value)

        // The next try comes when it was due, sends them, and is the second failure and no later one.
        advanceTimeBy(SyncRunner.RETRY_BASE - testScheduler.currentTime + 1)
        assertEquals(listOf("push 3"), remote.calls)
        assertEquals(SyncRunner.RETRY_BASE * 3, (runner.status.value as SyncStatus.Failed).next)

        // A person is heard at once.
        assertTrue(runner.syncNow())
        runCurrent()
        assertEquals(listOf("push 3", "push 3", "pull"), remote.calls)
        assertTrue(runner.status.value is SyncStatus.Synced)

        // With the service back, a change syncs once it settles again.
        remote.calls.clear()
        addNovel(4)
        changes.emit(Unit)
        advanceTimeBy(SETTLE + 1)
        assertEquals(listOf("push 1", "pull"), remote.calls)
    }

    @Test fun theWaitAfterAFailureIsNeverLongerThanTheInterval() {
        assertEquals(SyncRunner.RETRY_BASE, SyncRunner.retryAfter(0, INTERVAL))
        assertEquals(SyncRunner.RETRY_BASE * 4, SyncRunner.retryAfter(2, INTERVAL))
        assertEquals(INTERVAL, SyncRunner.retryAfter(10, INTERVAL))
        assertEquals(INTERVAL, SyncRunner.retryAfter(Int.MAX_VALUE, INTERVAL))
    }

    @Test fun aRefusedSignInStopsTheSyncsUntilSomeoneAsks() = runTest {
        val runner = runner()
        remote.failures.add(RemoteFailure.SIGNED_OUT)
        runner.start(connection)
        runCurrent()
        assertEquals(SyncStatus.Failed(RemoteFailure.SIGNED_OUT, "SIGNED_OUT", 0, null), runner.status.value)

        val device = checkNotNull(install.text("SELECT deviceId FROM sync_state"))
        assertEquals(null, runner.live.value)
        // Neither time nor a change of the library tries again.
        addNovel(1)
        changes.emit(Unit)
        advanceTimeBy(INTERVAL * 3)
        assertEquals(1, remote.pulls())

        assertTrue(runner.syncNow())
        runCurrent()
        // Reauthentication uses a fresh engine. Its registration must retain this installation's
        // identity, and the change made while halted must be sent exactly once.
        assertEquals(listOf("register", "pull", "register", "push 1", "pull"), remote.calls)
        assertEquals(device, runner.live.value?.deviceId)
        assertEquals(1, remote.sent.size)
        assertTrue(runner.status.value is SyncStatus.Synced)
        advanceTimeBy(INTERVAL + 1)
        assertEquals(3, remote.pulls())
    }

    @Test fun aRefusalOfTheRequestWaitsForTheInterval() = runTest {
        val runner = runner()
        remote.failures.add(RemoteFailure.INVALID)
        runner.start(connection)
        runCurrent()
        assertEquals(INTERVAL, (runner.status.value as SyncStatus.Failed).next)
        advanceTimeBy(INTERVAL - 1)
        assertEquals(1, remote.pulls())
        advanceTimeBy(2)
        assertEquals(2, remote.pulls())
    }

    @Test fun quotaExceededHaltsSyncAndClearsLiveUntilSyncNow() = runTest {
        val runner = runner()
        runner.start(connection)
        runCurrent()
        assertTrue(runner.live.value != null)

        remote.failures.add(RemoteFailure.QUOTA_EXCEEDED)
        assertTrue(runner.syncNow())
        runCurrent()
        val failed = runner.status.value as SyncStatus.Failed
        assertEquals(RemoteFailure.QUOTA_EXCEEDED, failed.failure)
        assertNull(failed.next)
        assertNull(runner.live.value)

        // Neither time, foreground refreshes, nor local edits retry while halted.
        val pullsBefore = remote.pulls()
        addNovel(1)
        changes.emit(Unit)
        runner.refresh()
        advanceTimeBy(INTERVAL * 3)
        assertEquals(pullsBefore, remote.pulls())

        // Manual "Sync now" resumes and restores live once the limit is resolved.
        assertTrue(runner.syncNow())
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)
        assertTrue(runner.live.value != null)
    }

    @Test fun aFailureOnTheDeviceIsReportedAndTriedAgain() = runTest {
        var broken = true
        val failing = object : SyncRemote by remote {
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
                if (broken) throw IllegalStateException("disk full")
                return remote.pull(deviceId, cursor, limit)
            }
        }
        val runner = runner(remoteFor = { failing })
        runner.start(connection)
        runCurrent()
        assertEquals(SyncStatus.Failed(null, "disk full", 0, INTERVAL), runner.status.value)
        broken = false
        advanceTimeBy(INTERVAL + 1)
        assertTrue(runner.status.value is SyncStatus.Synced)
    }

    @Test fun aTimeoutInsideTheRemoteIsAFailureAndDoesNotEndTheSyncs() = runTest {
        var slow = true
        val timing = object : SyncRemote by remote {
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
                if (slow) withTimeout(1_000) { awaitCancellation() }
                return remote.pull(deviceId, cursor, limit)
            }
        }
        val runner = runner(remoteFor = { timing })
        runner.start(connection)
        advanceTimeBy(1_001)
        val failed = runner.status.value as SyncStatus.Failed
        assertEquals(null, failed.failure)
        assertEquals(1_000 + INTERVAL, failed.next)
        slow = false
        advanceTimeBy(INTERVAL)
        assertTrue(runner.status.value is SyncStatus.Synced)
    }

    @Test fun anAddressTheRemoteRefusesStartsNothing() = runTest {
        val runner = runner(remoteFor = { throw IllegalArgumentException("not this address") })
        try {
            runner.start(connection)
            fail("Started")
        } catch (refused: IllegalArgumentException) {
            assertEquals("not this address", refused.message)
        }
        assertEquals(SyncStatus.Off, runner.status.value)
        assertEquals(0, triggers())
        assertFalse(runner.syncNow())
    }

    @Test fun anotherAccountIsRefusedUntilTheDeviceLeaves() = runTest {
        val runner = runner()
        runner.start(connection)
        runCurrent()
        runner.stop()
        // A start installs every trigger again. One missing shows that nothing was installed.
        val dropped = database.sql.query("SELECT name FROM sqlite_master WHERE type = 'trigger' AND name LIKE 'sync_capture_%'") { it.text(0)!! }.first()
        exec("DROP TRIGGER $dropped")
        val triggersBefore = triggers()

        try {
            runner.start(connection(account = "someone else"))
            fail("Started for another account")
        } catch (_: SyncAccountException) {
        }
        assertEquals(SyncStatus.Off, runner.status.value)
        // Nothing was installed for the other account.
        assertEquals(triggersBefore, triggers())

        runner.leave()
        runner.start(connection(account = "someone else"), takeLibrary = true)
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)
    }

    @Test fun liveClearsWhenTheStoreTurnsOutToBeAnotherAccounts() = runTest {
        val runner = runner()
        runner.start(connection)
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)
        val live = runner.live.value!!
        assertEquals("owner", live.session.accountId)
        // Another account's sync state appears under the running session: the engine refuses it.
        exec("UPDATE sync_state SET account = 'someone else'")
        runner.syncNow()
        runCurrent()
        assertTrue((runner.status.value as SyncStatus.Failed).failure == null)
        assertEquals(null, runner.live.value)
        // A halted runner does not bring it back by itself.
        advanceTimeBy(INTERVAL * 3)
        assertEquals(null, runner.live.value)
    }

    @Test fun stopCancelsAndTheNextStartSendsWhatChangedMeanwhile() = runTest {
        val runner = runner()
        val hold = CompletableDeferred<Unit>()
        remote.hold = hold
        runner.start(connection)
        runCurrent()
        assertEquals(SyncStatus.Syncing, runner.status.value)

        runner.stop()
        assertEquals(SyncStatus.Off, runner.status.value)
        assertEquals(null, runner.connection)
        assertFalse(runner.syncNow())
        remote.hold = null
        remote.calls.clear()

        // Changes while sync is off are noted, and nothing is sent.
        addNovel(1)
        changes.emit(Unit)
        advanceTimeBy(INTERVAL * 2)
        assertEquals(emptyList<String>(), remote.calls)

        runner.start(connection)
        runCurrent()
        assertEquals(listOf("register", "push 1", "pull"), remote.calls)
    }

    @Test fun aStopWhoseCallerIsCancelledStillTurnsSyncOff() = runTest {
        val runner = runner()
        runner.start(connection)
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)

        // The stop waits for the session to end when its caller goes away.
        val caller = launch(start = CoroutineStart.UNDISPATCHED) { runner.stop() }
        assertTrue(caller.isActive)
        caller.cancel()
        runCurrent()
        assertTrue(caller.isCancelled)
        assertEquals(SyncStatus.Off, runner.status.value)
        assertEquals(null, runner.connection)
        advanceTimeBy(INTERVAL * 2)
        assertEquals(1, remote.pulls())

        runner.start(connection)
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)
    }

    @Test fun aSecondStartReplacesTheFirst() = runTest {
        val other = StandInRemote()
        val runner = runner(remoteFor = { if (it.endpoint.endsWith(":2")) other else remote })
        runner.start(connection)
        runCurrent()
        runner.start(connection(endpoint = "http://127.0.0.1:2"))
        runCurrent()
        advanceTimeBy(INTERVAL + 1)
        assertEquals(1, remote.pulls())
        assertEquals(2, other.pulls())
    }

    @Test fun leaveForgetsSyncAndKeepsTheLibrary() = runTest {
        addNovel(1)
        val runner = runner()
        runner.start(connection)
        runCurrent()
        assertEquals(1L, count("sync_outbox"))
        assertEquals(1L, count("sync_state"))

        runner.leave()
        assertEquals(SyncStatus.Off, runner.status.value)
        assertEquals(0, triggers())
        for (table in listOf("sync_state", "sync_outbox", "sync_novels", "sync_categories", "sync_chapter_states", "sync_resumes", "sync_changes", "sync_category_rows")) {
            assertEquals(table, 0L, count(table))
        }
        assertEquals(1L, count("novels"))

        // This installation returns to the same account. Look before sending the library again.
        remote.calls.clear()
        runner.start(connection)
        runCurrent()
        assertEquals(listOf("register", "pull", "push 1", "pull"), remote.calls)
    }

    @Test fun theConnectionKeepsWhoItIsOutOfText() {
        val text = connection.toString()
        assertFalse(text, "reader@example.test" in text)
        assertTrue(text, "127.0.0.1" in text)
    }

    @Test fun incomingProgressAndResumeTriggerNoEchoPushAndExposeResumeForNovel() = runTest {
        val novel = addNovel(1)
        install.save(ChapterEntity(novelId = novel, url = "/c/1", name = "Chapter 1", chapterNumber = 1f))
        val novelId = SyncIds.novelId(17L, "/n/1")
        val chapterId = SyncIds.chapterId(novelId, "/c/1")
        val resumeRecord = SyncRecord.Resume(novelId, chapterId, seq = 2, hlc = Hlc(5_000L, 0, "dev_desktop"))
        val chapterRecord = SyncRecord.ChapterState(
            chapterId = chapterId,
            novelId = novelId,
            chapterUrl = "/c/1",
            read = false,
            progress = ChapterProgress(0.75),
            seq = 1,
            hlc = Hlc(5_000L, 0, "dev_desktop"),
        )
        var pulled = false
        val pullRemote = object : SyncRemote by remote {
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
                remote.calls += "pull"
                if (!pulled) {
                    pulled = true
                    return PullResponse(listOf(chapterRecord, resumeRecord), "2", true, 5_000L)
                }
                return PullResponse(emptyList(), "2", true, 5_000L)
            }
        }
        val runner = SyncRunner(
            database = database,
            scope = backgroundScope,
            device = SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
            remoteFor = { pullRemote },
            changes = changes,
            clock = SyncClock.wallOnly { testScheduler.currentTime },
            random = Random(1),
            settleMillis = SETTLE,
            sourcePackageFor = { "io.grimoire.ext.test" },
        )
        assertNull(runner.resumeFor(17L, "/n/1"))
        runner.start(connection)
        runCurrent()
        assertEquals(resumeRecord, runner.resumeFor(17L, "/n/1"))
        assertEquals(0.75, database.sql.query("SELECT readProgress FROM chapters WHERE id = 1") { it.double(0)!! }.single(), 1e-6)
        assertEquals("/c/1", database.sql.query("SELECT chapterUrl FROM reading_history WHERE novelId = ?", listOf(novel)) { it.text(0)!! }.single())
        assertEquals(5_000L, database.sql.query("SELECT lastReadAt FROM novels WHERE id = ?", listOf(novel)) { it.long(0)!! }.single())

        // Room invalidation after mirror writes must NOT trigger an echo sync or push.
        remote.calls.clear()
        changes.emit(Unit)
        advanceTimeBy(SyncRunner.SPACING * 2)
        assertEquals(emptyList<String>(), remote.calls)
        assertEquals(0L, count("sync_changes"))
    }

    @Test fun deferredRemoteProgressIsReconciledWhenActiveReaderClosesWithoutEcho() = runTest {
        val novel = addNovel(1)
        install.save(ChapterEntity(novelId = novel, url = "/c/1", name = "Chapter 1", chapterNumber = 1f, readProgress = 0.2f, readAnchorItemIndex = 3, readAnchorItemOffset = 9))
        exec("INSERT INTO reading_checkpoints (chapterId, state) VALUES (1, 'cp1')")
        val novelId = SyncIds.novelId(17L, "/n/1")
        val chapterId = SyncIds.chapterId(novelId, "/c/1")
        val remoteState = SyncRecord.ChapterState(
            chapterId = chapterId,
            novelId = novelId,
            chapterUrl = "/c/1",
            read = false,
            progress = ChapterProgress(0.85),
            seq = 1,
            hlc = Hlc(5_000L, 0, "dev_desktop"),
        )
        var pulled = false
        val pullRemote = object : SyncRemote by remote {
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
                remote.calls += "pull"
                if (!pulled) {
                    pulled = true
                    return PullResponse(listOf(remoteState), "1", true, 5_000L)
                }
                return PullResponse(emptyList(), "1", true, 5_000L)
            }
        }
        val tracker = ActiveReaderTracker()
        tracker.enter(1L)
        val runner = SyncRunner(
            database = database,
            scope = backgroundScope,
            device = SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
            remoteFor = { pullRemote },
            changes = changes,
            clock = SyncClock.wallOnly { testScheduler.currentTime },
            random = Random(1),
            settleMillis = SETTLE,
            sourcePackageFor = { "io.grimoire.ext.test" },
            deferIfChapterActive = tracker::deferIfActive,
            deferredReleases = tracker.releasedDeferred,
        )
        runner.start(connection)
        runCurrent()
        // While active, local chapter stays untouched at 0.2 with its checkpoint intact.
        assertEquals(0.2, database.sql.query("SELECT readProgress FROM chapters WHERE id = 1") { it.double(0)!! }.single(), 1e-6)
        assertEquals(1L, count("reading_checkpoints"))

        // Closing the active reader without local writes reconciles the deferred 0.85 with no echo.
        remote.calls.clear()
        tracker.leave(1L)
        runCurrent()
        assertEquals(0.85, database.sql.query("SELECT readProgress FROM chapters WHERE id = 1") { it.double(0)!! }.single(), 1e-6)
        assertEquals(0L, count("reading_checkpoints"))
        assertEquals(0L, count("sync_changes"))
        changes.emit(Unit)
        advanceTimeBy(SyncRunner.SPACING * 2)
        assertEquals(emptyList<String>(), remote.calls)
    }

    @Test fun deferredReconcileFailureIsReportedAndRetriedOnNextSync() = runTest {
        val novel = addNovel(1)
        install.save(ChapterEntity(novelId = novel, url = "/c/1", name = "Chapter 1", chapterNumber = 1f, readProgress = 0.2f, readAnchorItemIndex = 3, readAnchorItemOffset = 9))
        exec("INSERT INTO reading_checkpoints (chapterId, state) VALUES (1, 'cp1')")
        val novelId = SyncIds.novelId(17L, "/n/1")
        val chapterId = SyncIds.chapterId(novelId, "/c/1")
        val remoteState = SyncRecord.ChapterState(
            chapterId = chapterId,
            novelId = novelId,
            chapterUrl = "/c/1",
            read = false,
            progress = ChapterProgress(0.85),
            seq = 1,
            hlc = Hlc(5_000L, 0, "dev_desktop"),
        )
        var pulled = false
        val pullRemote = object : SyncRemote by remote {
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
                remote.calls += "pull"
                if (!pulled) {
                    pulled = true
                    return PullResponse(listOf(remoteState), "1", true, 5_000L)
                }
                return PullResponse(emptyList(), "1", true, 5_000L)
            }
        }
        var failNextTransaction = false
        val flakyDatabase = object : SyncSqlDatabase {
            override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T {
                if (failNextTransaction) {
                    failNextTransaction = false
                    throw IllegalStateException("database busy")
                }
                return database.transaction(block)
            }
        }
        val tracker = ActiveReaderTracker()
        tracker.enter(1L)
        val reportedFailures = ArrayList<Exception>()
        val runner = SyncRunner(
            database = flakyDatabase,
            scope = backgroundScope,
            device = SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
            remoteFor = { pullRemote },
            changes = changes,
            clock = SyncClock.wallOnly { testScheduler.currentTime },
            random = Random(1),
            settleMillis = SETTLE,
            sourcePackageFor = { "io.grimoire.ext.test" },
            deferIfChapterActive = tracker::deferIfActive,
            deferredReleases = tracker.releasedDeferred,
            onDeferredReconcileFailure = { reportedFailures += it },
        )
        runner.start(connection)
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)

        // Closing the active reader while DB is busy reports failure and retains the pending reconcile.
        failNextTransaction = true
        tracker.leave(1L)
        runCurrent()
        assertEquals(1, reportedFailures.size)
        assertEquals("database busy", reportedFailures.single().message)
        val failed = runner.status.value as SyncStatus.Failed
        assertNull(failed.failure)
        assertEquals("database busy", failed.message)
        assertEquals(0.2, database.sql.query("SELECT readProgress FROM chapters WHERE id = 1") { it.double(0)!! }.single(), 1e-6)
        assertEquals(1L, count("reading_checkpoints"))

        // Next sync retries the retained deferred chapter and recovers to Synced.
        runner.syncNow()
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)
        assertEquals(0.85, database.sql.query("SELECT readProgress FROM chapters WHERE id = 1") { it.double(0)!! }.single(), 1e-6)
        assertEquals(0L, count("reading_checkpoints"))
        assertEquals(0L, count("sync_changes"))
    }

    @Test fun resumeForSuppressesStoredRemoteResumeWhileLocalPutResumeIsQueued() = runTest {
        val novel = addNovel(1)
        install.save(ChapterEntity(novelId = novel, url = "/c/1", name = "Chapter 1", chapterNumber = 1f))
        install.save(ChapterEntity(novelId = novel, url = "/c/3", name = "Chapter 3", chapterNumber = 3f))
        val novelId = SyncIds.novelId(17L, "/n/1")
        val remoteResume = SyncRecord.Resume(novelId, SyncIds.chapterId(novelId, "/c/3"), seq = 2, hlc = Hlc(50_000L, 0, "dev_desktop"))
        var failPush = false
        val gatedRemote = object : SyncRemote by remote {
            override suspend fun push(deviceId: String, clientToken: String, edits: List<io.grimoire.reading.sync.StampedEdit>): io.grimoire.reading.sync.PushResponse {
                if (failPush) throw io.grimoire.reading.sync.SyncRemoteException(RemoteFailure.UNAVAILABLE, "offline")
                val results = edits.map { stamped ->
                    val edit = stamped.edit as? SyncEdit.PutResume
                    if (edit != null) {
                        io.grimoire.reading.sync.EditResult.Accepted(
                            io.grimoire.reading.sync.EditResult.Outcome.APPLIED,
                            SyncRecord.Resume(edit.novelId, edit.chapterId, edit.anchor, seq = 3, hlc = stamped.hlc),
                        )
                    } else {
                        io.grimoire.reading.sync.EditResult.Rejected(io.grimoire.reading.sync.Rejection.INVALID)
                    }
                }
                return io.grimoire.reading.sync.PushResponse(results, 60_000L)
            }
        }
        val runner = SyncRunner(
            database = database,
            scope = backgroundScope,
            device = SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
            remoteFor = { gatedRemote },
            changes = changes,
            clock = SyncClock.wallOnly { testScheduler.currentTime },
            random = Random(1),
            settleMillis = SETTLE,
            sourcePackageFor = { "io.grimoire.ext.test" },
        )
        runner.start(connection)
        runCurrent()

        // Store a remote resume for /c/3 with a higher HLC, and open /c/1 locally while push is offline.
        exec(
            "INSERT OR REPLACE INTO sync_resumes (id, chapterId, anchor, seq, hlc, generation) VALUES (?, ?, NULL, 2, '50000:0:dev_desktop', 1)",
            novelId,
            remoteResume.chapterId,
        )
        assertEquals(remoteResume, runner.resumeFor(17L, "/n/1"))

        failPush = true
        install.open(novel, "/c/1", 1_000L)
        // Before collect runs (uncollected opened note), resumeFor suppresses the stored remote resume.
        assertNull(runner.resumeFor(17L, "/n/1"))

        // After collect moves PutResume into sync_outbox and push fails, resumeFor still suppresses it.
        runner.syncNow()
        runCurrent()
        assertEquals(1L, database.sql.query("SELECT COUNT(*) FROM sync_outbox WHERE kind = 'RESUME'") { it.long(0)!! }.single())
        assertNull(runner.resumeFor(17L, "/n/1"))

        // Once the local PutResume is delivered, resumeFor exposes the synced resume again.
        failPush = false
        runner.syncNow()
        runCurrent()
        assertEquals(0L, database.sql.query("SELECT COUNT(*) FROM sync_outbox WHERE kind = 'RESUME'") { it.long(0)!! }.single())
        assertEquals(SyncIds.chapterId(novelId, "/c/1"), runner.resumeFor(17L, "/n/1")?.chapterId)
    }

    @Test fun aConnectionHasAnAccountAndASaneInterval() {
        for (bad in listOf({ connection(account = " ") }, { connection(interval = 1) })) {
            try {
                bad()
                fail("Accepted")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    private companion object {
        const val INTERVAL = 600_000L
        const val SETTLE = 5_000L
    }
}
