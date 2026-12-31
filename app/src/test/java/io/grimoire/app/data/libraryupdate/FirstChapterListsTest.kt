package io.grimoire.app.data.libraryupdate

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FirstChapterListsTest {
    @Test fun eachSourceIsAskedSlowlyAndTwoAtATimeAndLeftAloneAfterAnError() = runTest {
        // Three sources with three books each; the second book of source 1 fails.
        val books = (1L..9L).map { BookWithoutList(it, (it - 1) / 3 + 1) }
        val starts = ArrayList<Pair<Long, Long>>()
        val failed = ArrayList<Long>()
        var running = 0
        var most = 0
        fetchListsGently(
            due = { books },
            fetch = { book ->
                starts += book.id to currentTime
                most = maxOf(most, ++running)
                delay(1_000)
                running--
                if (book.id == 2L) error("a check page")
            },
            failed = { book, _ -> failed += book.id },
        )
        assertEquals(2, most)
        assertEquals(listOf(2L), failed)
        assertEquals(listOf(1L, 2L, 4L, 5L, 6L, 7L, 8L, 9L), starts.map { it.first }.sorted())
        for (source in listOf(books.take(2), books.subList(3, 6), books.subList(6, 9))) {
            val times = starts.filter { (id, _) -> source.any { it.id == id } }.map { it.second }
            assertTrue(times.zipWithNext().all { (first, next) -> next - first >= 4_000 })
        }
    }

    @Test fun aRunStopsWhileItMayNotGoOn() = runTest {
        val books = (1L..3L).map { BookWithoutList(it, 1) }
        val asked = ArrayList<Long>()
        fetchListsGently(
            due = { books },
            fetch = { asked += it.id },
            failed = { _, _ -> },
            mayGoOn = { asked.isEmpty() },
        )
        assertEquals(listOf(1L), asked)
    }

    @Test fun booksThatArriveDuringARunAreTakenByItAndNoneTwice() = runTest {
        val due = ArrayList<BookWithoutList>(listOf(BookWithoutList(1, 1)))
        val asked = ArrayList<Long>()
        fetchListsGently(
            due = { due.toList() },
            fetch = { book ->
                asked += book.id
                if (book.id == 1L) due += BookWithoutList(2, 1)
            },
            failed = { _, _ -> },
        )
        assertEquals(listOf(1L, 2L), asked)
    }
}
