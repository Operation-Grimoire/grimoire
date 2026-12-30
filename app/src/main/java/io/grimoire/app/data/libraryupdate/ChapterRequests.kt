package io.grimoire.app.data.libraryupdate

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Only overlapping requests need ordering. No lock is held while the source answers. */
internal class ChapterRequests {
    private val active = mutableMapOf<Pair<Long, String>, Book>()

    internal class Book {
        var users = 0
        var next = 0L
        val writes = Mutex()
        var accepted = 0L
    }

    suspend fun <T> fetch(sourceId: Long, url: String, block: suspend (Request) -> T): T {
        val key = sourceId to url
        val request = synchronized(active) {
            val book = active.getOrPut(key) { Book() }
            book.users++
            Request(book, ++book.next)
        }
        return try {
            block(request)
        } finally {
            synchronized(active) {
                if (--active.getValue(key).users == 0) active.remove(key)
            }
        }
    }

    class Request(private val book: Book, private val generation: Long) {
        suspend fun <T> ifCurrent(write: suspend () -> T): T? = book.writes.withLock {
            if (generation < book.accepted) null else write()
        }

        suspend fun apply(write: suspend () -> ChapterRefresh): ChapterRefresh = ifCurrent {
            write().also { if (it is ChapterRefresh.Applied) book.accepted = generation }
        } ?: ChapterRefresh.Superseded
    }
}
