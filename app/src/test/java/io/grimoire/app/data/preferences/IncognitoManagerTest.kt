package io.grimoire.app.data.preferences

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

class IncognitoManagerTest {
    @get:Rule val folder = TemporaryFolder()
    private val file get() = File(folder.root, "incognito")

    /** What the next start of the process makes of the disk. */
    private fun start() = IncognitoManager(IncognitoFile(file))

    private fun IncognitoManager.save(value: Boolean) = runBlocking { set(value).join() }

    private fun assertOn(expected: Boolean, manager: IncognitoManager) {
        assertEquals(expected, manager.enabled.value)
        assertEquals(expected, manager.period.value.incognito)
    }

    @Test fun aFirstInstallAndAnUpdateStartWithItOff() = assertOn(false, start())

    @Test fun itStaysOnUntilTheReaderTurnsItOff() {
        start().save(true)
        repeat(3) { assertOn(true, start()) }
        runBlocking { start().toggle().join() }
        assertOn(false, start())
    }

    @Test fun quickSwitchesEndInWhatTheReaderSees() {
        val manager = start()
        listOf(true, false, true).map(manager::set).forEach { runBlocking { it.join() } }
        assertOn(true, manager)
        assertOn(true, start())
        runBlocking { manager.toggle().join() }
        assertOn(false, manager)
        assertOn(false, start())
    }

    @Test fun switchesFromSeveralThreadsLeaveTheSameOnTheDiskAndOnTheScreen() = repeat(20) {
        val manager = start()
        val before = manager.enabled.value
        (1..4).map { Thread { runBlocking { List(5) { manager.toggle() }.joinAll() } }.apply { start() } }.forEach(Thread::join)
        // An even number of taps.
        assertOn(before, manager)
        assertOn(before, start())
    }

    /** Saves only when told to. */
    private class Later : CoroutineDispatcher() {
        private val waiting = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) = waiting.addLast(block)
        fun run() { while (waiting.isNotEmpty()) waiting.removeFirst().run() }
    }

    @Test fun turningItOnCountsAtOnceAndTurningItOffOnceItIsSaved() {
        val later = Later()
        val manager = IncognitoManager(IncognitoFile(file), CoroutineScope(later))
        manager.set(true)
        assertOn(true, manager)
        assertFalse(file.exists())
        later.run()
        assertTrue(file.exists())
        val seen = mutableListOf<Pair<Boolean, Boolean>>()
        // Unconfined: this runs inside the switch, at the moment the value changes.
        val scope = CoroutineScope(Dispatchers.Unconfined)
        scope.launch { manager.period.drop(1).collect { seen += it.incognito to file.exists() } }
        scope.launch { manager.enabled.drop(1).collect { seen += it to file.exists() } }
        manager.set(false)
        assertOn(true, manager)
        later.run()
        scope.cancel()
        assertEquals(listOf(false to false, false to false), seen)
    }

    @Test fun tapsBeforeAnythingIsSavedEachCount() {
        val later = Later()
        val manager = IncognitoManager(IncognitoFile(file), CoroutineScope(later))
        val public = manager.period.value
        repeat(3) { manager.toggle() }
        later.run()
        assertOn(true, manager)
        assertOn(true, start())
        assertFalse(public.canRecordIn(manager.period.value))
        repeat(3) { manager.toggle() }
        later.run()
        assertOn(false, manager)
        assertOn(false, start())
        assertFalse(public.canRecordIn(manager.period.value))
    }

    @Test fun theSwitchDoesNotTouchTheFileOnTheCallingThread() {
        val threads = java.util.Collections.synchronizedList(mutableListOf<Thread>())
        val marker = object : File(folder.root, "incognito") {
            override fun toPath(): java.nio.file.Path {
                threads.add(Thread.currentThread())
                return super.toPath()
            }
        }
        val manager = IncognitoManager(IncognitoFile(marker))
        // The first look is before anything can be recorded, wherever that is.
        threads.clear()
        val jobs = listOf(manager.toggle(), manager.toggle(), manager.saveAgain())
        // Not with runBlocking, which could lend this thread to the work.
        while (jobs.any { !it.isCompleted }) Thread.sleep(1)
        assertFalse(Thread.currentThread() in threads)
        manager.save(true)
        assertTrue(threads.isNotEmpty())
    }

    @Test fun anEmptyOrDamagedFileStillMeansOn() {
        file.writeBytes(ByteArray(0))
        assertOn(true, start())
        file.writeText("false")
        assertOn(true, start())
    }

    @Test fun aSwitchThatCannotBeReadCountsAsOn() {
        // The directory of the file is a file itself: looking fails, and not with "there is no such file".
        val blocked = File(folder.newFile("blocked"), "incognito")
        assertOn(true, IncognitoManager(IncognitoFile(blocked)))
    }

    @Test fun turningItOnWorksForNowAndIsSavedOnALaterTry() {
        val directory = File(folder.root, "missing")
        val marker = File(directory, "incognito")
        var failures = 0
        val manager = IncognitoManager(IncognitoFile(marker)) { failures++ }
        assertOn(false, manager)
        manager.save(true)
        assertEquals(1, failures)
        assertOn(true, manager)
        // As on leaving the app.
        runBlocking { manager.saveAgain().join() }
        assertEquals(2, failures)
        assertOn(true, manager)
        assertTrue(directory.mkdir())
        runBlocking { manager.saveAgain().join() }
        assertEquals(2, failures)
        assertOn(true, IncognitoManager(IncognitoFile(marker)))
    }

    @Test fun turningOffWaitsForASlowFileDeleteBeforeReadingCanBeRecorded() {
        val deleting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val marker = object : File(folder.newFile("private").path) {
            var block = false
            override fun toPath(): java.nio.file.Path {
                if (block) {
                    deleting.countDown()
                    release.await()
                }
                return super.toPath()
            }
        }
        val manager = IncognitoManager(IncognitoFile(marker))
        marker.block = true
        val saving = manager.set(false)
        try {
            assertTrue(deleting.await(10, TimeUnit.SECONDS))
            assertFalse(saving.isCompleted)
            assertOn(true, manager)
        } finally {
            release.countDown()
        }
        runBlocking { saving.join() }
        assertOn(false, manager)
        assertFalse(marker.exists())
    }

    @Test fun itStaysOnWhenTurningItOffCannotBeSaved() {
        // A directory with something in it cannot be deleted as a file.
        file.mkdir()
        val inside = File(file, "x").apply { writeText("") }
        val manager = start()
        manager.save(false)
        assertOn(true, manager)
        assertOn(true, start())
        // The next try works.
        inside.delete()
        runBlocking { manager.toggle().join() }
        assertOn(false, manager)
        assertOn(false, start())
    }
}
