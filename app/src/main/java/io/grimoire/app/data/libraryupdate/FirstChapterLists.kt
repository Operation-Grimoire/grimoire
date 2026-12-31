package io.grimoire.app.data.libraryupdate

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.api.source.epub.EpubSource
import io.grimoire.app.data.download.storageFull
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.preferences.LibraryUpdatePreferences
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.extension.ExtensionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** A book of the library that has no chapter list on this device, as sync or a restore brings one. */
data class BookWithoutList(val id: Long, val sourceId: Long)

/**
 * Fetches the first chapter lists, gently: [SOURCES] sources at a time, one book at a time from
 * each with a pause between, and no more from a source that fails once. An error, a browser check
 * among them, ends its turn. The run ends once [mayGoOn] says no.
 */
internal suspend fun fetchListsGently(
    due: suspend () -> List<BookWithoutList>,
    fetch: suspend (BookWithoutList) -> Unit,
    failed: suspend (BookWithoutList, Exception) -> Unit,
    mayGoOn: suspend () -> Boolean = { true },
) {
    val tried = ConcurrentHashMap.newKeySet<Long>()
    val stopped = ConcurrentHashMap.newKeySet<Long>()
    val turns = Semaphore(SOURCES)
    // Books that arrive during a run are taken by it.
    while (true) {
        val books = due().filter { it.id !in tried && it.sourceId !in stopped }
        if (books.isEmpty()) return
        coroutineScope {
            for ((source, ofSource) in books.groupBy { it.sourceId }) {
                launch {
                    turns.withPermit {
                        for (book in ofSource) {
                            if (!mayGoOn()) break
                            tried += book.id
                            try {
                                fetch(book)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                failed(book, failure)
                                stopped += source
                                break
                            }
                            delay(PAUSE_MILLIS)
                        }
                    }
                }
            }
        }
        if (!mayGoOn()) return
    }
}

private const val SOURCES = 2
internal const val PAUSE_MILLIS = 3_000L

/**
 * Makes a new device ready: the books of the library that have no chapters yet get their list once,
 * as soon as their source is installed and there is a network that library updates may use. It
 * needs no automatic updates, tells of no new chapters and records no update problems. Hidden
 * books wait while their categories are locked, and all wait while the library is being updated
 * or the battery saver is on. What was fetched stays, so a run after a restart goes on with the rest.
 * A source that failed is left alone for [REST_MILLIS], over restarts too. An empty list counts as a
 * failure, as a broken page can look like one; after [EMPTY_TRIES] of them the book is left alone.
 */
@Singleton
class FirstChapterLists @Inject constructor(
    @ApplicationContext private val context: Context,
    private val novelDao: NovelDao,
    private val extensionManager: ExtensionManager,
    private val preferences: LibraryUpdatePreferences,
    private val hidden: HiddenCategoriesAuthManager,
    private val updater: LibraryUpdater,
    private val monitor: LibraryUpdateMonitor,
) {
    private val power get() = context.getSystemService(PowerManager::class.java)

    private suspend fun mayRun() = !power.isPowerSaveMode && monitor.progress.first() == null

    private val powerSave: Flow<Boolean> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                trySend(power.isPowerSaveMode)
            }
        }
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        send(power.isPowerSaveMode)
        awaitClose { context.unregisterReceiver(receiver) }
    }

    /**
     * Asks for a run when there may be something to fetch that there was not before. Only what can make
     * that so is watched: nothing that happens in a book, such as a saved place, leads to a request.
     */
    fun start(scope: CoroutineScope) {
        scope.launch {
            val books = novelDao.observeFavoritesWithoutChapters().map { list -> list.map { it.id }.toSet() }
            val sources = extensionManager.extensions.map { list -> list.filter { it.source != null }.map { it.id }.toSet() }
            // An update that ends and a battery saver that goes off let a stopped run go on.
            val held = combine(monitor.progress.map { it != null }, powerSave, ::Pair)
            val rules = combine(preferences.onlyOnWifi.changes(), preferences.requiresCharging.changes(), ::Pair)
            var before: Pair<Boolean, Boolean>? = null
            combine(books, sources, hidden.isUnlocked, held, rules) { book, source, open, hold, rule ->
                listOf(book, source, open, hold) to rule
            }.distinctUntilChanged().collect { (_, rule) ->
                // Another network or charging choice: what waits was queued under the old one.
                val changed = before != null && before != rule
                before = rule
                if (changed) {
                    WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
                    WorkManager.getInstance(context).cancelUniqueWork(LATER_NAME)
                }
                if (due().isNotEmpty()) enqueue(WORK_NAME, ExistingWorkPolicy.KEEP)
                if (changed) later()
            }
        }
    }

    private suspend fun enqueue(name: String, policy: ExistingWorkPolicy, delayMillis: Long = 0) {
        val network = if (preferences.onlyOnWifi.changes().first()) NetworkType.UNMETERED else NetworkType.CONNECTED
        WorkManager.getInstance(context).enqueueUniqueWork(
            name,
            policy,
            OneTimeWorkRequestBuilder<FirstChapterListsWorker>()
                .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(network).setRequiresBatteryNotLow(true)
                        .setRequiresCharging(preferences.requiresCharging.changes().first()).build(),
                )
                .build(),
        )
    }

    /** A run for when the first resting source with books may be asked again. */
    private suspend fun later() {
        val waiting = novelDao.observeFavoritesWithoutChapters().first().map { it.sourceId }.toSet()
        val next = resting().filterKeys { it in waiting }.values.minOrNull() ?: return
        enqueue(LATER_NAME, ExistingWorkPolicy.REPLACE, next - System.currentTimeMillis())
    }

    /** The sources left alone now, and until when. */
    private suspend fun resting(): Map<Long, Long> {
        val now = System.currentTimeMillis()
        return preferences.firstListsResting.changes().first().split(',').mapNotNull { entry ->
            val source = entry.substringBefore(':').toLongOrNull() ?: return@mapNotNull null
            val until = entry.substringAfter(':').toLongOrNull() ?: return@mapNotNull null
            // A time further off than a rest lasts was set by a clock that ran ahead.
            (source to until).takeIf { until - now in 1..REST_MILLIS }
        }.toMap()
    }

    /** Books whose list can be fetched now; those that failed before come last. */
    private suspend fun due(): List<BookWithoutList> {
        val books = novelDao.observeFavoritesWithoutChapters().first()
        if (books.isEmpty() || !mayRun()) return emptyList()
        extensionManager.awaitReady()
        // An EPUB source has no list: its chapters come with the book.
        val sources = extensionManager.extensions.value.filter { it.source != null && it.source !is EpubSource }
            .map { it.id }.toSet()
        val failed = ids(preferences.firstListsFailed.changes().first())
        val empty = emptyAnswers().groupingBy { it }.eachCount().filterValues { it >= EMPTY_TRIES }.keys
        val resting = resting()
        return books.filter { it.sourceId in sources && it.sourceId !in resting && it.id !in empty }
            .filter { novelDao.catalogBook(it.id)?.locked(hidden.isUnlocked.value) == false }
            .map { BookWithoutList(it.id, it.sourceId) }
            .sortedBy { it.id in failed }
    }

    private val running = Mutex()
    private val noting = Mutex()

    /** One run at a time, also when the later one falls due beside another. */
    suspend fun run() {
        running.withLock { fetch() }
        later()
    }

    private suspend fun fetch() = fetchListsGently(
        mayGoOn = ::mayRun,
        due = ::due,
        fetch = { book ->
            if (updater.fetchFirstList(book.id) == 0) {
                noting.withLock { preferences.firstListsEmpty.set((emptyAnswers() + book.id).joinToString(",")) }
                error("The source listed no chapters")
            }
        },
        failed = { book, failure ->
            if (failure.storageFull()) throw failure
            Log.w(TAG, "Could not fetch a first chapter list", failure)
            noting.withLock { note(book) }
        },
    )

    private suspend fun note(book: BookWithoutList) {
        preferences.firstListsFailed.set((ids(preferences.firstListsFailed.changes().first()) + book.id).joinToString(","))
        val rests = resting() + (book.sourceId to System.currentTimeMillis() + REST_MILLIS)
        preferences.firstListsResting.set(rests.entries.joinToString(",") { "${it.key}:${it.value}" })
    }

    /** A book once for each time its source listed nothing. */
    private suspend fun emptyAnswers(): List<Long> =
        preferences.firstListsEmpty.changes().first().split(',').mapNotNull { it.toLongOrNull() }

    private fun ids(text: String): Set<Long> = text.split(',').mapNotNull { it.toLongOrNull() }.toSet()

    private companion object {
        const val TAG = "FirstChapterLists"
        const val WORK_NAME = "grimoire-first-chapter-lists"
        const val LATER_NAME = "grimoire-first-chapter-lists-later"
        const val REST_MILLIS = 6 * 60 * 60 * 1000L
        const val EMPTY_TRIES = 3
    }
}

/** Runs [FirstChapterLists]. Android may stop it after a while; the next run goes on where it was. */
@HiltWorker
class FirstChapterListsWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val lists: FirstChapterLists,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        lists.run()
        Result.success()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Log.w("FirstChapterLists", "Run failed", failure)
        Result.failure()
    }
}
