package io.grimoire.app.data.download

import android.database.sqlite.SQLiteFullException
import android.system.ErrnoException
import android.system.OsConstants
import io.grimoire.app.data.local.entity.ChapterEntity
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Mutex

/** Serializes service and inline-worker drains, including initialization. */
internal class DownloadDrain {
    private val mutex = Mutex()

    suspend fun <T : Any> run(
        waitForTurn: Boolean,
        onExit: suspend () -> Unit = {},
        block: suspend () -> T,
    ): T? {
        if (waitForTurn) mutex.lock() else if (!mutex.tryLock()) return null
        try {
            return block()
        } finally {
            try {
                withContext(NonCancellable) { onExit() }
            } finally {
                mutex.unlock()
            }
        }
    }
}

internal class DownloadProgressThrottle(private val now: () -> Long = System::nanoTime) {
    private var lastReport: Long? = null

    @Synchronized
    fun shouldReport(): Boolean {
        val current = now()
        if (lastReport?.let { current - it < 1_000_000_000L } == true) return false
        lastReport = current
        return true
    }
}

internal fun Throwable.storageFull(): Boolean = storageFailure() != null

private fun Throwable.storageFailure(): Throwable? = generateSequence(this) { it.cause }.take(32).firstOrNull {
    it is SQLiteFullException || it is ErrnoException && it.errno == OsConstants.ENOSPC ||
        it is IOException && (it.message?.contains("ENOSPC") == true || it.message?.contains("No space left on device") == true)
}

internal suspend fun <T> withDownloadSpace(onFull: suspend () -> Unit, block: suspend () -> T): T? =
    try {
        block()
    } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
        val full = failure.storageFailure() ?: throw failure
        // Source messages and nested causes can contain complete chapter addresses.
        val diagnostic = Throwable(full.javaClass.name).apply { stackTrace = full.stackTrace }
        Logger.getLogger("DownloadQueue").log(Level.WARNING, "Storage full, pausing downloads", diagnostic)
        onFull()
        null
    }

/** Registers writes before returning, then does the work off the caller thread. */
internal class DownloadQueueWrites(
    private val scope: CoroutineScope,
    private val onFull: suspend () -> Unit = {},
) {
    private val mutex = Mutex()

    // These requests never reached Room. Change them under the same lock as the
    // corresponding database cancellation, before a later Resume can replay them.
    private sealed interface Pending {
        suspend fun write()

        class Chapters(var rows: List<ChapterEntity>, val save: suspend (List<ChapterEntity>) -> Unit) : Pending {
            override suspend fun write() = save(rows)

            fun remove(matches: (ChapterEntity) -> Boolean): Boolean {
                rows = rows.filterNot(matches)
                return rows.isEmpty()
            }
        }

        class RetryBook(val id: Long, val save: suspend (Set<Long>) -> Unit) : Pending {
            val excluded = mutableSetOf<Long>()
            override suspend fun write() = save(excluded)
        }
    }

    private val deferred = ArrayDeque<Pending>()
    private val cancellations = ArrayDeque<suspend (Set<Long>) -> Unit>()

    fun submit(block: suspend () -> Unit) = submit(null, block)

    private fun submit(request: Pending?, block: suspend () -> Unit) =
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            mutex.withLock {
                withContext(Dispatchers.IO) {
                    if (request != null && cancellations.isNotEmpty()) return@withContext deferred.addLast(request)
                    withDownloadSpace({
                        if (request != null) deferred.addLast(request)
                        onFull()
                    }, block)
                }
            }
        }

    fun request(chapters: List<ChapterEntity>, write: suspend (List<ChapterEntity>) -> Unit) =
        request(Pending.Chapters(chapters, write))

    fun retryBook(novelId: Long, write: suspend (Set<Long>) -> Unit) =
        request(Pending.RetryBook(novelId, write))

    private fun request(pending: Pending) = submit(pending, pending::write)

    fun cancel(
        editable: suspend () -> List<ChapterEntity>,
        retryOnFull: Boolean = true,
        persist: suspend (List<ChapterEntity>) -> Unit,
    ) = submit {
        val chapters = editable()
        if (deferred.isNotEmpty()) {
            val ids = chapters.mapTo(mutableSetOf()) { it.id }
            val books = chapters.groupBy { it.novelId }
            deferred.removeAll { request ->
                when (request) {
                    is Pending.Chapters -> request.remove { it.id in ids }
                    is Pending.RetryBook -> {
                        books[request.id]?.mapTo(request.excluded) { it.id }
                        false
                    }
                }
            }
        }
        withDownloadSpace({
            val ids = chapters.mapTo(mutableSetOf()) { it.id }
            if (retryOnFull) cancellations.addLast { newer ->
                if (!newer.containsAll(ids)) persist(editable().filter { it.id in ids && it.id !in newer })
            }
            onFull()
        }) { persist(chapters) }
    }

    fun cancelAll(
        novelId: Long? = null,
        failedOnly: Boolean = false,
        visible: suspend (Long) -> Boolean = { true },
        persist: suspend () -> Unit,
    ) = submit {
        if (novelId != null && !visible(novelId)) return@submit
        if (novelId == null) deferred.clear() else deferred.removeAll { request ->
            when (request) {
                is Pending.Chapters -> request.remove {
                    it.novelId == novelId && (!failedOnly || it.downloadStatus in ChapterDownloadStatus.ERROR_ORDINALS)
                }
                is Pending.RetryBook -> request.id == novelId
            }
        }
        withDownloadSpace({
            cancellations.addLast { if (novelId == null || visible(novelId)) persist() }
            onFull()
        }, persist)
    }

    fun resume(afterWrites: suspend () -> Unit) = submit {
        val newer = deferred.filterIsInstance<Pending.Chapters>().flatMap { it.rows }.mapTo(mutableSetOf()) { it.id }
        while (cancellations.isNotEmpty()) {
            cancellations.first().invoke(newer)
            cancellations.removeFirst()
        }
        while (deferred.isNotEmpty()) {
            deferred.first().write()
            deferred.removeFirst()
        }
        afterWrites()
    }

    suspend fun await() {
        mutex.withLock { }
    }
}

/** Coalesces accepted user requests without letting rejected batches start a drain. */
internal class DownloadServiceRequests {
    private val pending = AtomicBoolean(false)

    fun allow() { pending.set(true) }

    fun allowAutomatic(queued: Boolean, paused: Boolean): Boolean {
        if (!queued || paused) return false
        allow()
        return true
    }

    fun clear() { pending.set(false) }

    suspend fun <T : Any> run(awaitWrites: suspend () -> Unit, drain: suspend () -> T): T? {
        awaitWrites()
        if (!pending.getAndSet(false)) return null
        return drain()
    }
}
