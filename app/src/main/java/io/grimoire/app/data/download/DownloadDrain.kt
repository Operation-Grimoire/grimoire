package io.grimoire.app.data.download

import android.database.sqlite.SQLiteFullException
import android.system.ErrnoException
import android.system.OsConstants
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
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

internal fun Throwable.storageFull(): Boolean = generateSequence(this) { it.cause }.take(32).any {
    it is SQLiteFullException || it is ErrnoException && it.errno == OsConstants.ENOSPC ||
        it is IOException && (it.message?.contains("ENOSPC") == true || it.message?.contains("No space left on device") == true)
}

internal suspend fun <T> withDownloadSpace(onFull: suspend () -> Unit, block: suspend () -> T): T? =
    try {
        block()
    } catch (failure: Exception) {
        if (failure is CancellationException || !failure.storageFull()) throw failure
        onFull()
        null
    }

/** Registers writes before returning, then does the work off the caller thread. */
internal class DownloadQueueWrites(
    private val scope: CoroutineScope,
    private val onFull: suspend () -> Unit = {},
) {
    private val mutex = Mutex()
    // A first write may fail before even one request is durable. Replay only on explicit Resume.
    private val deferred = ArrayDeque<suspend () -> Unit>()

    fun submit(retryAfterSpace: Boolean = false, block: suspend () -> Unit) =
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            mutex.withLock {
                withContext(Dispatchers.IO) {
                    withDownloadSpace({
                        if (retryAfterSpace) deferred.addLast(block)
                        onFull()
                    }, block)
                }
            }
        }

    fun resume(afterWrites: suspend () -> Unit) = submit {
        while (deferred.isNotEmpty()) {
            deferred.first().invoke()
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
