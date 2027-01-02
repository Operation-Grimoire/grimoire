package io.grimoire.reading.sync

import kotlinx.coroutines.delay

/**
 * A book of the library that an automatic download may bring to this device: the Book Locker holds its file, and
 * nothing of the book is here, neither a file nor a chapter's text nor the mark of a deletion. A book that is here in
 * any way is never touched: it is for the reader to repair or to replace.
 */
data class WantedBook(
    /** The book's sync id. */
    val novelId: String,
    /** The file that its record in the account names. */
    val sha256: String,
    val size: Long,
    /** When it was last read on any device, in epoch milliseconds. 0 when never. */
    val lastReadAt: Long,
    /** The wall time of the stamp of its record, which stands for "added". */
    val recordedAt: Long,
    /** The `seq` of its record: another one means that the record changed. */
    val recordSeq: Long,
    /** Why it waits after a failure of this very file. */
    val rest: BookRest? = null,
)

/** One file of one book is left alone for a while. Kept over a restart, and gone with a sign-out or a download by hand. */
data class BookRest(
    val reason: Reason,
    val tries: Int,
    val since: Long,
    val recordSeq: Long,
    /** More about the reason, in the app's own terms: kept with the rest, and nothing here looks at it. */
    val detail: String? = null,
) {
    enum class Reason {
        /** The bytes were not the file in the record. */
        WRONG_FILE,

        /** The system stopped the app in the middle of it, or it could not be stored. */
        CUT_SHORT,

        /** The right file, but no book that can be read. */
        UNREADABLE,

        /** The Book Locker has no such file, or does not give it. */
        GONE,
    }
}

/** All automatic downloads wait. Kept over a restart, and gone with a sign-out. */
data class FetchPause(val reason: Reason, val tries: Int, val since: Long, /** Null for until the next sync. */ val until: Long?) {
    enum class Reason {
        /** Too many requests, a failure of the service, or no answer. */
        BUSY,

        /** The service has no Book Locker storage now. */
        UNAVAILABLE,

        /** The sign-in, the account or the device was refused. */
        REFUSED,

        /** The first download of this device, or of this version, does not begin at once. */
        BEGINNING,
    }
}

/** How the download of one book ended. */
sealed interface BookFetchResult {
    data object Fetched : BookFetchResult

    /** This book rests; the next one goes on. */
    data class Rests(val reason: BookRest.Reason, val detail: String? = null) : BookFetchResult

    /** Everything waits. */
    data class Pauses(val reason: FetchPause.Reason, val retryAfterSeconds: Long? = null) : BookFetchResult

    /** The device is full. Nothing of the book was kept. */
    data object Full : BookFetchResult

    /** The book may not come any more: it left, another file took the place of this one, or it came by hand. This file is not looked at again in this run. */
    data object Skipped : BookFetchResult

    /** The run has to end: the network went, or the account or the switch changed. No failed try. */
    data object Stopped : BookFetchResult

    companion object {
        /** What a failure of [BookLockerRemote.download] means. A failure to store the book is for the app to tell. */
        fun of(failure: Throwable): BookFetchResult = when (failure) {
            is BookFileMismatchException -> Rests(BookRest.Reason.WRONG_FILE)
            is BookNotFoundException, is BookFileBlockedException, is BookFileTooLargeException -> Rests(BookRest.Reason.GONE)
            is BookNotWrittenException -> Full
            is BookLockerUnavailableException -> Pauses(FetchPause.Reason.UNAVAILABLE)
            is BookStorageExceededException -> Pauses(FetchPause.Reason.REFUSED)
            is BookTransferException -> if (failure.status == 404) Rests(BookRest.Reason.GONE) else Pauses(FetchPause.Reason.BUSY)
            is SyncRemoteException -> when (failure.failure) {
                RemoteFailure.SIGNED_OUT, RemoteFailure.DEVICE_NOT_REGISTERED, RemoteFailure.ACCOUNT_NOT_PROVISIONED,
                RemoteFailure.ACCOUNT_DELETING, RemoteFailure.ACCOUNT_UNAVAILABLE, RemoteFailure.QUOTA_EXCEEDED,
                -> Pauses(FetchPause.Reason.REFUSED)
                else -> Pauses(FetchPause.Reason.BUSY, failure.retryAfterSeconds)
            }
            else -> Pauses(FetchPause.Reason.BUSY)
        }
    }
}

/**
 * The one rule of Android and Desktop for books that download by themselves from the Book Locker: which is next, when
 * there is room, and how long something waits after a failure. Both apps check it against `book-fetch-cases.json`
 * in this jar. Times are epoch milliseconds. [syncedAt] is when a sync last succeeded, 0 when none did.
 */
object BookFetchRule {
    /** The least time between two downloads. */
    const val SPACING_MILLIS = 250L

    /** What stays free on the device, whatever comes. */
    const val KEPT_FREE_BYTES = 1_000_000_000L

    /** The file, its text and its pictures. */
    private const val COPIES = 3L

    private const val MINUTE = 60_000L
    private const val HOUR = 60 * MINUTE
    private const val DAY = 24 * HOUR
    private val RESTS = listOf(HOUR, DAY, 7 * DAY)
    private const val LONGEST_BACKOFF = 5 * MINUTE
    private const val UNAVAILABLE = 15 * MINUTE

    /** Newest first, by the later of read and added. Equal times go by the sync id, so that all devices agree. */
    val ORDER: Comparator<WantedBook> = compareByDescending<WantedBook> { maxOf(it.lastReadAt, it.recordedAt) }.thenBy { it.novelId }

    /** The book that comes next, or null when none may come now. */
    fun next(books: List<WantedBook>, now: Long, syncedAt: Long): WantedBook? = books.filter { isDue(it, now, syncedAt) }.minWithOrNull(ORDER)

    /** When the first resting book may be tried again, or null when none waits for a time. */
    fun nextTime(books: List<WantedBook>, now: Long): Long? = books.mapNotNull { book -> book.rest?.let(::restsUntil)?.takeIf { it > now } }.minOrNull()

    fun isDue(book: WantedBook, now: Long, syncedAt: Long): Boolean {
        val rest = book.rest ?: return true
        return when (rest.reason) {
            BookRest.Reason.GONE -> rest.recordSeq != book.recordSeq
            BookRest.Reason.UNREADABLE -> false
            // The record may have been old. What it says after a sync gets one try at once.
            BookRest.Reason.WRONG_FILE if rest.tries == 1 -> syncedAt > rest.since
            // A rest from the future was set by a clock that ran ahead.
            else -> restsUntil(rest)?.let { now >= it || now < rest.since } == true
        }
    }

    /** Null when no time ends the rest. */
    private fun restsUntil(rest: BookRest): Long? = when (rest.reason) {
        BookRest.Reason.WRONG_FILE -> RESTS.getOrNull(rest.tries - 2)
        BookRest.Reason.CUT_SHORT -> RESTS.getOrNull(rest.tries - 1)
        BookRest.Reason.UNREADABLE, BookRest.Reason.GONE -> null
    }?.let { rest.since + it }

    /** The rest of [book] after it failed for [reason]. */
    fun rest(book: WantedBook, reason: BookRest.Reason, now: Long, detail: String? = null): BookRest =
        BookRest(reason, (book.rest?.takeIf { it.reason == reason }?.tries ?: 0) + 1, now, book.recordSeq, detail)

    /** Whether a book of [size] bytes may come while [free] bytes are free. */
    fun fits(size: Long, free: Long): Boolean = free >= KEPT_FREE_BYTES + COPIES * size

    fun isPaused(pause: FetchPause, now: Long, syncedAt: Long): Boolean {
        val until = pause.until ?: return syncedAt <= pause.since
        return now >= pause.since && now < until
    }

    /** The wait of all books after [reason] came once more, [before] being the one that had ended. [random] is from 0 to 1. */
    fun pause(before: FetchPause?, reason: FetchPause.Reason, retryAfterSeconds: Long?, now: Long, random: Double): FetchPause {
        val tries = (before?.takeIf { it.reason == reason }?.tries ?: 0) + 1
        val asked = retryAfterSeconds?.coerceIn(0, DAY / 1000)?.times(1000)
        val wait = when (reason) {
            FetchPause.Reason.REFUSED -> null
            FetchPause.Reason.UNAVAILABLE -> maxOf(UNAVAILABLE, asked ?: 0) + (random * MINUTE).toLong()
            FetchPause.Reason.BUSY, FetchPause.Reason.BEGINNING ->
                if (asked != null) asked + (random * 1000).toLong()
                // Devices that failed together do not come back together.
                else minOf(LONGEST_BACKOFF, 1000L shl tries.coerceAtMost(20)).let { it / 2 + (random * (it / 2)).toLong() }
        }
        return FetchPause(reason, tries, now, wait?.let { now + it })
    }

    /** Before the first download: a minute at most on a new device, an hour at most after the [update] that brought this. */
    fun beginning(update: Boolean, now: Long, random: Double): FetchPause =
        FetchPause(FetchPause.Reason.BEGINNING, 1, now, now + (random * if (update) HOUR else MINUTE).toLong())
}

/** What [BookFetchQueue] needs of an app. */
interface BookFetchShelf {
    /** What is missing now. Asked before each book, so that one read in between moves up. */
    suspend fun books(): List<WantedBook>

    /** When a sync last succeeded. */
    fun syncedAt(): Long

    /** Free bytes on the disk that holds the books. */
    suspend fun freeBytes(): Long

    /** False once the switch is off, nobody is signed in, or this run has to end for another reason. */
    suspend fun mayGoOn(): Boolean

    /**
     * Downloads and stores this very file of [book]. The transaction that stores it asks once more whether the book is
     * still one that may come; if not, nothing is kept and it is [BookFetchResult.Skipped].
     */
    suspend fun fetch(book: WantedBook): BookFetchResult

    suspend fun rest(book: WantedBook, rest: BookRest)

    suspend fun pause(): FetchPause?

    suspend fun setPause(pause: FetchPause?)
}

/** What automatic downloads can do now. */
sealed interface BookFetchState {
    data class Next(val book: WantedBook) : BookFetchState

    /** Nothing may come now. At [again] a book that rests may be tried once more. */
    data class Done(val again: Long?) : BookFetchState

    /** The next book does not fit. All of the [waiting] ones wait until there is room. */
    data class Full(val waiting: List<WantedBook>) : BookFetchState

    /** Everything waits until [until], or for the next sync when it is null. */
    data class Paused(val until: Long?) : BookFetchState

    data object Stopped : BookFetchState
}

/** Brings the books of [shelf] one after another by [BookFetchRule]. One run at a time is for the caller to see to. */
class BookFetchQueue(
    private val shelf: BookFetchShelf,
    private val now: () -> Long = System::currentTimeMillis,
    private val random: () -> Double = Math::random,
) {
    /** What a run would begin with. It asks nobody and changes nothing. */
    suspend fun look(): BookFetchState = look(emptySet())

    private suspend fun look(skipped: Set<Pair<String, String>>): BookFetchState {
        if (!shelf.mayGoOn()) return BookFetchState.Stopped
        val time = now()
        val synced = shelf.syncedAt()
        shelf.pause()?.takeIf { BookFetchRule.isPaused(it, time, synced) }?.let { return BookFetchState.Paused(it.until) }
        val books = shelf.books().filter { it.novelId to it.sha256 !in skipped }
        val next = BookFetchRule.next(books, time, synced) ?: return BookFetchState.Done(BookFetchRule.nextTime(books, time))
        if (!BookFetchRule.fits(next.size, shelf.freeBytes())) return full(books, time, synced)
        return BookFetchState.Next(next)
    }

    private fun full(books: List<WantedBook>, time: Long, synced: Long) =
        BookFetchState.Full(books.filter { BookFetchRule.isDue(it, time, synced) })

    /** Returns when nothing more may come now, and why. Never [BookFetchState.Next]. */
    suspend fun run(): BookFetchState {
        val skipped = HashSet<Pair<String, String>>()
        while (true) {
            val book = when (val state = look(skipped)) {
                is BookFetchState.Next -> state.book
                else -> return state
            }
            when (val result = shelf.fetch(book)) {
                BookFetchResult.Fetched -> if (shelf.pause() != null) shelf.setPause(null)
                is BookFetchResult.Rests -> shelf.rest(book, BookFetchRule.rest(book, result.reason, now(), result.detail))
                is BookFetchResult.Pauses ->
                    shelf.setPause(BookFetchRule.pause(shelf.pause(), result.reason, result.retryAfterSeconds, now(), random()))
                BookFetchResult.Full -> return full(shelf.books(), now(), shelf.syncedAt())
                BookFetchResult.Skipped -> skipped += book.novelId to book.sha256
                BookFetchResult.Stopped -> return BookFetchState.Stopped
            }
            delay(BookFetchRule.SPACING_MILLIS)
        }
    }
}
