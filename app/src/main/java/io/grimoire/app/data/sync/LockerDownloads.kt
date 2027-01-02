package io.grimoire.app.data.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSync
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.data.book.BookFileStore
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.preferences.LibraryPreferences
import io.grimoire.app.di.SyncHold
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.reading.sync.BookFetchQueue
import io.grimoire.reading.sync.BookFetchState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Optional
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Brings the books of the Book Locker that are missing on this device, one after another by the rule in
 * [io.grimoire.reading.sync.BookFetchRule] (`docs/sync.md`). It looks after each sync and, while the app is closed,
 * about every [LOOK_HOURS] hours. The system runs it on an unmetered network with enough battery, and stops it when
 * that ends; what came stays, and the next run goes on. It shows nothing but what the library and the page of a book
 * say of any download, and one line in Account & sync while the device is almost full.
 */
@Singleton
class LockerDownloads @Inject constructor(
    @ApplicationContext private val context: Context,
    private val room: AppDatabase,
    private val books: BookLockerSync,
    files: BookFileStore,
    private val runner: SyncRunner,
    private val account: AccountSync,
    private val preferences: LibraryPreferences,
    private val hidden: HiddenCategoriesAuthManager,
    private val network: SyncNetwork,
    private val hold: Optional<SyncHold>,
) {
    private val database = RoomSyncDatabase(room)
    private val power get() = context.getSystemService(PowerManager::class.java)
    private val work get() = WorkManager.getInstance(context)

    @Volatile private var syncedAt = 0L

    /** Each sync that ended. One that failed may have been the first of this process, and the library is known from before. */
    private val syncs = MutableStateFlow(0)

    private val running = Mutex()

    /** Holds what a check and the end of a run tell each other, so that neither misses the other. */
    private val gate = Any()
    private var isRunning = false
    private var askedDuringRun = false
    private var ended = -SETTLE_MILLIS

    /** When the run began that the system counts. */
    @Volatile private var began = 0L
    private fun ranFor() = SystemClock.elapsedRealtime() - began

    private val shelf = LockerShelf(
        this.database, files::original, { books.transfers.value }, { books.fetchByItself(it, ::hasFreeNetwork) }, books::fetchFailed,
        free = { context.filesDir.usableSpace },
        hasNetwork = ::hasFreeNetwork,
        goesOn = { mayRun() && (!synchronized(gate) { isRunning } || ranFor() < RUN_MILLIS && hasFreeNetwork()) },
        syncedAt = { syncedAt },
        isOutOfTime = { ranFor() >= SYSTEM_LIMIT_MILLIS },
    )
    private val queue = BookFetchQueue(shelf)
    private val checking = Mutex()
    private val isFull = MutableStateFlow(false)

    private val isOn = preferences.autoDownloadLockerBooks.changes().distinctUntilChanged()

    /** Whether the switch has to say that the device is almost full. It tells nothing of hidden books while they are locked. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val isAlmostFull: Flow<Boolean> = hidden.isUnlocked.flatMapLatest { unlocked ->
        combine(isFull, isOn, room.invalidationTracker.createFlow("novels", "categories")) { full, on, _ -> full && on }
            .mapLatest { it && shelf.isAnyWaiting(unlocked) }
            .onStart { emit(false) }
    }.distinctUntilChanged()

    /** Whether there is a network now, and not a metered one. */
    private fun hasFreeNetwork() = network.current != NetworkState.OFFLINE &&
        context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == false

    /** Until the service has said so, the account may have a Book Locker. A paused one still gives its books. */
    private val hasLocker: Flow<Boolean> =
        books.accountStorage.map { it == null || it.enabled || it.paused }.distinctUntilChanged()

    private val AccountSyncState.blocked get() = libraryChoice || signOutPending || restoreFailed

    private suspend fun mayRun() = !account.state.value.blocked && !power.isPowerSaveMode &&
        runner.connection != null && isOn.first() && hasLocker.first()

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

    /** Follows the syncs, the switch, the account and the battery saver for as long as the app runs. */
    fun start(scope: CoroutineScope) {
        scope.launch {
            runner.synced.collect {
                syncedAt = System.currentTimeMillis()
                syncs.update { it + 1 }
            }
        }
        scope.launch { runner.status.filterIsInstance<SyncStatus.Failed>().collect { syncs.update { it + 1 } } }
        scope.launch {
            val accounts = account.state.map { if (it.blocked) null else it.account }.distinctUntilChanged()
            combine(accounts, isOn, hasLocker, powerSave, syncs) { account, on, locker, saving, _ ->
                Triple(account, on && locker, saving)
            }.collect { (account, on, saving) -> follow(account, on, saving) }
        }
    }

    private suspend fun follow(account: AccountState?, on: Boolean, saving: Boolean) {
        // A run in a new process began before the saved session was read.
        if (account == AccountState.Loading) return
        quietly {
            // A developer's connection of a debug build stands for an account.
            val held = hold.map { it.held() }.orElse(false)
            if (account == null || account !is AccountState.SignedIn && !held || !on) {
                isFull.value = false
                listOf(NAME, LATER_NAME, LOOK_NAME).forEach { work.cancelUniqueWork(it) }
                return@quietly
            }
            work.enqueueUniquePeriodicWork(
                LOOK_NAME, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<LockerLookWorker>(LOOK_HOURS, TimeUnit.HOURS)
                    .setInitialDelay(LOOK_HOURS, TimeUnit.HOURS).setConstraints(CONSTRAINTS).build(),
            )
            if (saving) work.cancelUniqueWork(NAME) else check()
        }
    }

    /** Looks whether something may come now, and asks the system for a run. */
    private suspend fun check() = checking.withLock {
        database.transaction { sql ->
            if (LockerMarks.isComplete(sql)) LockerMarks.begin(sql, now = System.currentTimeMillis(), random = Math.random())
        }
        val (isBusy, justEnded) = synchronized(gate) {
            if (isRunning) askedDuringRun = true
            isRunning to (SystemClock.elapsedRealtime() - ended < SETTLE_MILLIS)
        }
        when {
            // The end of the run asks for another look.
            isBusy -> Unit
            // The system may still hold the run that ended, and would not take another one.
            justEnded -> later(System.currentTimeMillis() + SETTLE_MILLIS)
            else -> settle(queue.look())
        }
    }

    private fun settle(state: BookFetchState) {
        if (state !is BookFetchState.Paused) isFull.value = state is BookFetchState.Full
        when (state) {
            is BookFetchState.Next -> enqueue(NAME, ExistingWorkPolicy.KEEP)
            is BookFetchState.Done -> state.again?.let(::later)
            is BookFetchState.Paused -> state.until?.let(::later)
            is BookFetchState.Full, BookFetchState.Stopped -> Unit
        }
    }

    private fun later(at: Long) =
        enqueue(LATER_NAME, ExistingWorkPolicy.REPLACE, (at - System.currentTimeMillis()).coerceAtLeast(0))

    private fun enqueue(name: String, policy: ExistingWorkPolicy, delayMillis: Long = 0) {
        if (account.state.value.blocked) return
        val request = if (name == NAME) OneTimeWorkRequestBuilder<LockerDownloadsWorker>() else OneTimeWorkRequestBuilder<LockerLaterWorker>()
        work.enqueueUniqueWork(name, policy, request.setInitialDelay(delayMillis, TimeUnit.MILLISECONDS).setConstraints(CONSTRAINTS).build())
    }

    /**
     * One run of the system: it ends by itself long before the system would end it, and another one follows.
     * This and the looks below are false when the saved session was not read in time.
     */
    internal suspend fun run(): Boolean = withConnection {
        running.withLock {
            began = SystemClock.elapsedRealtime()
            synchronized(gate) { isRunning = true }
            try {
                // The system ends a run on another network too, but only after a moment.
                val gone = network.snapshot.filter { !hasFreeNetwork() }.map { BookFetchState.Stopped }
                val state = merge<BookFetchState>(flow { emit(queue.run()) }, gone).first()
                when {
                    state != BookFetchState.Stopped -> settle(state)
                    !mayRun() -> Unit
                    // A run cannot start itself again under its own name: the next one follows it.
                    ranFor() >= RUN_MILLIS -> enqueue(NAME, ExistingWorkPolicy.APPEND_OR_REPLACE)
                    // The network went, and the system has not said so yet.
                    else -> later(System.currentTimeMillis() + OFFLINE_MILLIS)
                }
            } finally {
                val asked = synchronized(gate) {
                    isRunning = false
                    ended = SystemClock.elapsedRealtime()
                    askedDuringRun.also { askedDuringRun = false }
                }
                if (asked) later(System.currentTimeMillis() + SETTLE_MILLIS)
            }
        }
    }

    /** A wait has ended. */
    internal suspend fun lookNow(): Boolean = withConnection {
        if (mayRun()) check()
    }

    /** Nobody opened the app for a while: brings the news. A new process syncs on its own, and is waited for. */
    internal suspend fun lookForNews(): Boolean = withConnection {
        if (!mayRun()) return@withConnection
        withTimeoutOrNull(SEND_TIMEOUT) {
            while (!runner.canFetch && runner.status.value !is SyncStatus.Failed) delay(200)
            if (runner.sinceFetch?.let { it < FRESH_MILLIS } != true) runner.latest()
        }
        if (!account.state.value.blocked) check()
    }

    /** A slow restore can need a retry. A decision or failed restore needs the reader, who will restart scheduling. */
    private suspend fun withConnection(work: suspend () -> Unit): Boolean {
        val ready = withTimeoutOrNull(START_TIMEOUT) {
            while (runner.connection == null && !account.state.value.blocked) delay(100)
        } != null
        if (account.state.value.blocked) return true
        if (!ready || runner.connection == null) return false
        work()
        return true
    }

    private suspend fun quietly(block: suspend () -> Unit) = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        // The next sync looks again.
        Log.w(TAG, "Could not look for books: ${failure.javaClass.simpleName}")
    }

    internal companion object {
        const val TAG = "LockerDownloads"
        const val NAME = "grimoire-locker-downloads"
        const val LATER_NAME = "grimoire-locker-downloads-later"
        const val LOOK_NAME = "grimoire-locker-downloads-look"
        const val LOOK_HOURS = 12L

        /** After this nothing new begins in a run, so that each file has the rest of the ten minutes a run may take. */
        const val RUN_MILLIS = 4 * 60_000L
        const val OFFLINE_MILLIS = 30_000L

        /** What the system needs at most to see that a run has ended. */
        const val SETTLE_MILLIS = 1_000L
        const val FRESH_MILLIS = 60_000L
        const val SYSTEM_LIMIT_MILLIS = 9 * 60_000L + 30_000L

        val CONSTRAINTS = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).setRequiresBatteryNotLow(true).build()
    }
}

private suspend fun worked(run: suspend () -> Boolean): androidx.work.ListenableWorker.Result = try {
    if (run()) androidx.work.ListenableWorker.Result.success() else androidx.work.ListenableWorker.Result.retry()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    Log.w(LockerDownloads.TAG, "Run failed: ${failure.javaClass.simpleName}")
    androidx.work.ListenableWorker.Result.failure()
}

@HiltWorker
class LockerDownloadsWorker @AssistedInject constructor(
    @Assisted context: Context, @Assisted params: WorkerParameters, private val downloads: LockerDownloads,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = worked(downloads::run)
}

/** When a wait has ended. */
@HiltWorker
class LockerLaterWorker @AssistedInject constructor(
    @Assisted context: Context, @Assisted params: WorkerParameters, private val downloads: LockerDownloads,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = worked(downloads::lookNow)
}

/** While the app is closed. */
@HiltWorker
class LockerLookWorker @AssistedInject constructor(
    @Assisted context: Context, @Assisted params: WorkerParameters, private val downloads: LockerDownloads,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = worked(downloads::lookForNews)
}
