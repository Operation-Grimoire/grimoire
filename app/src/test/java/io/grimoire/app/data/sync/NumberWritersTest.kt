package io.grimoire.app.data.sync

import io.grimoire.app.data.book.NumberedChapter
import io.grimoire.app.data.book.addressesOf
import io.grimoire.app.data.book.bookOf
import io.grimoire.app.data.book.story
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.sync.AccountRemote
import io.grimoire.reading.sync.DeviceListPage
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.RegisteredDevice
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.Random

/** What the runner asks the account when only the app that made a record says what its chapter number means. */
@OptIn(ExperimentalCoroutinesApi::class)
class NumberWritersTest {
    private val remote = StandInRemote()
    private val install = LibraryInstall(remote, Random(1), Random(2))
    private val novel = NovelEntity(sourceId = 7, url = "/tales", title = "Book", favorite = true).let { it.copy(id = install.save(it)) }

    // The computer left the second page out, and every page is called like the book.
    private val book = bookOf(*List(6) { story("Tales", "What page $it tells") }.toTypedArray())
    private val phone = book.chapters.indices.map { NumberedChapter("Tales", it) }
    private val file = addressesOf(book, phone, phone - phone[1])

    private val devices = ArrayDeque<() -> DeviceListPage>()
    private var asked = 0
    private val account = object : AccountRemote by (Proxy.newProxyInstance(javaClass.classLoader, arrayOf(AccountRemote::class.java)) { _, method, _ -> error(method.name) } as AccountRemote) {
        override suspend fun listDevices(nextToken: String?, maxResults: Int): DeviceListPage {
            asked++
            return devices.removeFirst()()
        }
    }
    private fun device(id: String, platform: SyncDevice.Platform?) = RegisteredDevice(id, platform, "0.4", createdAt = "2026-01-01T00:00:00Z")

    private suspend fun TestScope.runner(): SyncRunner {
        install.numbered(novel, book, phone)
        install.download(novel, book, file, move = true)
        val runner = SyncRunner(install.database, backgroundScope, SyncDevice(SyncDevice.Platform.ANDROID, "1"), { remote },
            clock = SyncClock.wallOnly { START + testScheduler.currentTime }, random = Random(1), accountFor = { account })
        brings(4, "pc", 1)
        runner.start(SyncConnection(SyncSession("owner", "http://127.0.0.1:1") { "token" }))
        runCurrent()
        return runner
    }
    private fun brings(number: Int, device: String, seq: Long) {
        val id = SyncIds.novelId(7, novel.url)
        val url = "${novel.url}/$number"
        remote.changes += SyncRecord.ChapterState(SyncIds.chapterId(id, url), id, url, read = true, firstReadAt = START - 5000,
            seq = seq, hlc = Hlc(START - 5000, 0, device), chapterTitle = "Tales")
    }
    private fun read() = install.database.sql.query("SELECT url FROM chapters WHERE read = 1") { file.addresses.indexOf(it.text(0)!!) }

    @Test fun theAccountSaysWhichAppCounted() = runTest {
        devices += { DeviceListPage(listOf(device("phone", SyncDevice.Platform.ANDROID)), "more") }
        devices += { DeviceListPage(listOf(device("pc", SyncDevice.Platform.DESKTOP_MACOS))) }
        val runner = runner()
        assertEquals("Its fourth number after the page it left out", listOf(5), read())
        assertEquals(2, asked)
        brings(2, "pc", 2)
        runner.syncNow(); runCurrent()
        assertEquals(listOf(3, 5), read())
        assertEquals("Nobody asks again", 2, asked)
    }

    @Test fun withoutAnAnswerNothingIsMarkedAndTheNextSyncAsksAgain() = runTest {
        devices += { throw SyncRemoteException(RemoteFailure.UNAVAILABLE) }
        devices += { DeviceListPage(listOf(device("pc", SyncDevice.Platform.ANDROID))) }
        val runner = runner()
        assertEquals(emptyList<Int>(), read())
        assertTrue(runner.status.value is SyncStatus.Synced)
        runner.syncNow(); runCurrent()
        assertEquals(listOf(4), read())
        assertEquals(2, asked)
    }

    @Test fun aDeviceTheAccountDoesNotListStaysInDoubt() = runTest {
        devices += { DeviceListPage(listOf(device("new", null))) }
        val runner = runner()
        advanceTimeBy(60 * 60_000L)
        runner.syncNow(); runCurrent()
        assertEquals(emptyList<Int>(), read())
        assertEquals(1, asked)
    }

    private companion object { const val START = 1_790_000_000_000L }
}
