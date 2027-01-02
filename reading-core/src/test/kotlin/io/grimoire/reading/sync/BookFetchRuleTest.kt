package io.grimoire.reading.sync

import io.grimoire.reading.sync.BookFetchResult.Pauses
import io.grimoire.reading.sync.BookFetchResult.Rests
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The cases that Android and Desktop share, and the run over a shelf. */
@OptIn(ExperimentalCoroutinesApi::class)
class BookFetchRuleTest {
    private val cases = checkNotNull(BookFetchRule::class.java.getResourceAsStream("book-fetch-cases.json")).use {
        Json.parseToJsonElement(it.reader().readText()).jsonObject
    }

    private fun each(list: String, check: (String, JsonObject) -> Unit) =
        cases.getValue(list).jsonArray.map { it.jsonObject }.also { assertTrue(it.isNotEmpty()) }.forEach { check(it.text("name"), it) }

    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content
    private fun JsonObject.long(name: String) = getValue(name).jsonPrimitive.long
    private fun JsonObject.flag(name: String) = getValue(name).jsonPrimitive.boolean
    private fun JsonObject.part(name: String) = get(name)?.jsonObject
    private fun JsonObject.longOrNull(name: String) = get(name)?.takeIf { it != JsonNull }?.jsonPrimitive?.long
    private fun JsonObject.rest() = BookRest(BookRest.Reason.valueOf(text("reason")), long("tries").toInt(), long("since"), long("seq"))

    private fun book(id: String, read: Long = 0, added: Long = 0, rest: BookRest? = null, size: Long = 10, seq: Long = 1) =
        WantedBook(id, "sha of $id", size, read, added, seq, rest)

    @Test fun order() = each("order") { name, case ->
        var books = case.getValue("books").jsonArray.map { it.jsonObject }.map { book(it.text("id"), it.long("read"), it.long("added"), it.part("rest")?.rest()) }
        val order = ArrayList<String>()
        while (true) {
            val next = BookFetchRule.next(books, case.long("now"), case.long("synced")) ?: break
            order += next.novelId
            books = books - next
        }
        assertEquals(name, case.getValue("order").jsonArray.map { it.jsonPrimitive.content }, order)
    }

    @Test fun due() = each("due") { name, case ->
        val book = book("a", rest = case.part("rest")?.rest(), seq = case.longOrNull("seq") ?: 1)
        assertEquals(name, case.flag("due"), BookFetchRule.isDue(book, case.long("now"), case.long("synced")))
    }

    @Test fun rest() = each("rest") { name, case ->
        val rest = BookFetchRule.rest(book("a", rest = case.part("before")?.rest(), seq = 4), BookRest.Reason.valueOf(case.text("reason")), 99)
        assertEquals(name, BookRest(BookRest.Reason.valueOf(case.text("reason")), case.long("tries").toInt(), 99, 4), rest)
    }

    @Test fun space() = each("space") { name, case ->
        assertEquals(name, case.flag("fits"), BookFetchRule.fits(case.long("size"), case.long("free")))
    }

    @Test fun pause() = each("pause") { name, case ->
        val before = case.part("before")?.let { FetchPause(FetchPause.Reason.valueOf(it.text("reason")), it.long("tries").toInt(), 0, 1) }
        val reason = FetchPause.Reason.valueOf(case.text("reason"))
        val pause = BookFetchRule.pause(before, reason, case.longOrNull("retryAfter"), 1000, case.getValue("random").jsonPrimitive.double)
        assertEquals(name, FetchPause(reason, case.long("tries").toInt(), 1000, case.longOrNull("wait")?.plus(1000)), pause)
    }

    @Test fun paused() = each("paused") { name, case ->
        val pause = FetchPause(FetchPause.Reason.BUSY, 1, case.long("since"), case.longOrNull("until"))
        assertEquals(name, case.flag("paused"), BookFetchRule.isPaused(pause, case.long("now"), case.long("synced")))
    }

    @Test fun beginning() = each("beginning") { name, case ->
        assertEquals(name, 5 + case.long("wait"), BookFetchRule.beginning(case.flag("update"), 5, case.getValue("random").jsonPrimitive.double).until)
    }

    @Test fun whatAFailureMeans() {
        fun remote(failure: RemoteFailure, retry: Long? = null) = SyncRemoteException(failure, retryAfterSeconds = retry)
        assertEquals(Rests(BookRest.Reason.WRONG_FILE), BookFetchResult.of(BookFileMismatchException("hash")))
        assertEquals(Rests(BookRest.Reason.GONE), BookFetchResult.of(BookNotFoundException(null, "404")))
        assertEquals(Rests(BookRest.Reason.GONE), BookFetchResult.of(BookFileBlockedException(null, "blocked")))
        assertEquals(Rests(BookRest.Reason.GONE), BookFetchResult.of(BookTransferException(404, "store")))
        assertEquals(Pauses(FetchPause.Reason.UNAVAILABLE), BookFetchResult.of(BookLockerUnavailableException("503")))
        assertEquals(Pauses(FetchPause.Reason.REFUSED), BookFetchResult.of(remote(RemoteFailure.SIGNED_OUT)))
        assertEquals(Pauses(FetchPause.Reason.REFUSED), BookFetchResult.of(remote(RemoteFailure.ACCOUNT_DELETING)))
        assertEquals(Pauses(FetchPause.Reason.BUSY, 30), BookFetchResult.of(remote(RemoteFailure.UNAVAILABLE, 30)))
        for (status in listOf(null, 403, 500)) assertEquals(Pauses(FetchPause.Reason.BUSY), BookFetchResult.of(BookTransferException(status, "store")))
    }

    private inner class Shelf(private val test: TestScope, vararg books: WantedBook) : BookFetchShelf {
        val here = books.toMutableList()
        val asked = ArrayList<Pair<String, Long>>()
        var answer: suspend (WantedBook) -> BookFetchResult = { BookFetchResult.Fetched }
        var free = 10_000_000_000L
        var synced = 1L
        var open = true
        var waits: FetchPause? = null
        val queue = BookFetchQueue(this, now = { test.currentTime + 1000 }, random = { 1.0 })

        override suspend fun books() = here.toList()
        override fun syncedAt() = synced
        override suspend fun freeBytes() = free
        override suspend fun mayGoOn() = open
        override suspend fun fetch(book: WantedBook): BookFetchResult {
            asked += book.novelId to test.currentTime
            return answer(book).also { if (it == BookFetchResult.Fetched) here.removeAll { old -> old.novelId == book.novelId } }
        }
        override suspend fun rest(book: WantedBook, rest: BookRest) {
            here.replaceAll { if (it.novelId == book.novelId) it.copy(rest = rest) else it }
        }
        override suspend fun pause() = waits
        override suspend fun setPause(pause: FetchPause?) { waits = pause }
    }

    @Test fun oneAfterAnotherWithARestBetween() = runTest {
        val shelf = Shelf(this, *Array(500) { book("%03d".format(it), read = it.toLong()) })
        var running = 0
        shelf.answer = { assertEquals(1, ++running); delay(40); running--; BookFetchResult.Fetched }
        assertEquals(BookFetchState.Done(null), shelf.queue.run())
        assertEquals(List(500) { "%03d".format(499 - it) }, shelf.asked.map { it.first })
        assertTrue(shelf.asked.zipWithNext().all { (a, b) -> b.second - a.second >= 250 })
    }

    @Test fun aBookReadDuringTheRunMovesUp() = runTest {
        val shelf = Shelf(this, book("a", read = 3), book("b", read = 2), book("c", read = 1))
        shelf.answer = { shelf.here.replaceAll { if (it.novelId == "c") it.copy(lastReadAt = 9) else it }; BookFetchResult.Fetched }
        shelf.queue.run()
        assertEquals(listOf("a", "c", "b"), shelf.asked.map { it.first })
    }

    @Test fun aFailedBookRestsAndTheNextGoesOn() = runTest {
        val shelf = Shelf(this, book("a", read = 3), book("b", read = 2), book("c", read = 1))
        shelf.answer = { if (it.novelId == "a") Rests(BookRest.Reason.CUT_SHORT) else if (it.novelId == "b") BookFetchResult.Skipped else BookFetchResult.Fetched }
        assertEquals(BookFetchState.Done(1000 + 3_600_000), shelf.queue.run())
        assertEquals(listOf("a", "b", "c"), shelf.asked.map { it.first })
    }

    @Test fun aBusyServicePausesAllAndTheWaitGrows() = runTest {
        val shelf = Shelf(this, book("a"), book("b"))
        shelf.answer = { Pauses(FetchPause.Reason.BUSY) }
        assertEquals(BookFetchState.Paused(3000), shelf.queue.run())
        assertEquals(1, shelf.asked.size)
        assertEquals(BookFetchState.Paused(3000), shelf.queue.run())
        assertEquals("Nobody is asked during the wait", 1, shelf.asked.size)
        delay(2000)
        val again = currentTime
        assertEquals(BookFetchState.Paused(again + 1000 + 4000), shelf.queue.run())
        delay(4000)
        shelf.answer = { BookFetchResult.Fetched }
        assertEquals(BookFetchState.Done(null), shelf.queue.run())
        assertEquals(null, shelf.waits)
    }

    @Test fun aRefusalWaitsForASync() = runTest {
        val shelf = Shelf(this, book("a"))
        shelf.answer = { Pauses(FetchPause.Reason.REFUSED) }
        assertEquals(BookFetchState.Paused(null), shelf.queue.run())
        delay(90L * 24 * 3_600_000)
        assertEquals(BookFetchState.Paused(null), shelf.queue.look())
        shelf.synced = currentTime
        assertTrue(shelf.queue.look() is BookFetchState.Next)
    }

    @Test fun aBookThatDoesNotFitStopsAll() = runTest {
        val shelf = Shelf(this, book("large", read = 9, size = 90_000_000), book("small", size = 1))
        shelf.free = 1_200_000_000
        assertEquals(listOf("large", "small"), (shelf.queue.run() as BookFetchState.Full).waiting.map { it.novelId })
        assertTrue(shelf.asked.isEmpty())
        shelf.free = 1_270_000_000
        assertEquals(BookFetchState.Done(null), shelf.queue.run())
        shelf.here += book("late")
        shelf.answer = { BookFetchResult.Full }
        assertEquals(listOf("late"), (shelf.queue.run() as BookFetchState.Full).waiting.map { it.novelId })
    }

    @Test fun switchedOffInBetweenNothingMoreBegins() = runTest {
        val shelf = Shelf(this, book("a", read = 2), book("b", read = 1))
        shelf.answer = { shelf.open = false; BookFetchResult.Fetched }
        assertEquals(BookFetchState.Stopped, shelf.queue.run())
        assertEquals(listOf("a"), shelf.asked.map { it.first })
    }

    @Test fun aFileThatWasReplacedMeanwhileMakesRoomForTheNewOne() = runTest {
        val shelf = Shelf(this, book("a"))
        shelf.answer = { asked ->
            if (asked.sha256 == "new") BookFetchResult.Fetched
            else BookFetchResult.Skipped.also { shelf.here[0] = asked.copy(sha256 = "new") }
        }
        assertEquals(BookFetchState.Done(null), shelf.queue.run())
        assertEquals(listOf("a", "a"), shelf.asked.map { it.first })
        assertTrue(shelf.here.isEmpty())
    }
}
