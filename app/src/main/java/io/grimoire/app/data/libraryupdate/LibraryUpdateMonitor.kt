package io.grimoire.app.data.libraryupdate

import android.content.Context
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import javax.inject.Inject
import javax.inject.Singleton

/** A library update that is running now. */
data class LibraryUpdateProgress(
    val done: Int,
    /** 0 until the update knows how many novels it checks. */
    val total: Int,
    /** The novel being checked, or null while there is none to name. */
    val novelTitle: String?,
) {
    /** 0..1, or null while [total] is unknown. */
    val fraction: Float? get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null
}

/** What the library update is doing, whether the user or the schedule started it. */
@Singleton
class LibraryUpdateMonitor @Inject constructor(
    @ApplicationContext context: Context,
    private val scheduler: LibraryUpdateScheduler,
) {
    /** Null while no update runs. */
    val progress: Flow<LibraryUpdateProgress?> = with(WorkManager.getInstance(context)) {
        combine(
            getWorkInfosForUniqueWorkFlow(LibraryUpdateWorker.ONE_OFF_NAME),
            getWorkInfosForUniqueWorkFlow(LibraryUpdateWorker.UNIQUE_PERIODIC_NAME),
        ) { oneOff, periodic ->
            shownProgress(
                (oneOff + periodic).filter { it.state == WorkInfo.State.RUNNING }.map { work ->
                    libraryUpdateProgress(
                        done = work.progress.getInt(LibraryUpdateWorker.KEY_DONE, 0),
                        total = work.progress.getInt(LibraryUpdateWorker.KEY_TOTAL, 0),
                        title = work.progress.getString(LibraryUpdateWorker.KEY_TITLE),
                    )
                },
            )
        }.distinctUntilChanged()
    }

    /** Stops the running update and keeps the schedule. */
    fun cancel() = scheduler.cancelRunning()
}

/**
 * The one of the [running] updates to show. An update started while another runs waits for it, and
 * has no total until it is its turn.
 */
internal fun shownProgress(running: List<LibraryUpdateProgress>): LibraryUpdateProgress? =
    running.firstOrNull { it.total > 0 } ?: running.firstOrNull()

internal fun libraryUpdateProgress(done: Int, total: Int, title: String?) = LibraryUpdateProgress(
    done = done.coerceIn(0, total.coerceAtLeast(0)),
    total = total.coerceAtLeast(0),
    novelTitle = title?.takeIf { it.isNotBlank() },
)
