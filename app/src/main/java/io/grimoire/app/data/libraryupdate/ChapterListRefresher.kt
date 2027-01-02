package io.grimoire.app.data.libraryupdate

import android.util.Log
import androidx.room.withTransaction
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.app.data.download.ChapterImageStore
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.chapterBook
import io.grimoire.app.data.local.setAside
import io.grimoire.reading.Action
import io.grimoire.reading.Reason
import io.grimoire.app.data.reading.ActiveReaderTracker
import io.grimoire.app.data.tts.TtsPlaybackManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** What became of a fetched chapter list. */
internal sealed interface ChapterRefresh {
    /** The stored list is the fetched one now. [new] is what to tell the reader about. */
    data class Applied(val new: List<NewChapter>) : ChapterRefresh

    /** The stored list was kept: [issue] is one of the issue messages. */
    data class Refused(val issue: String) : ChapterRefresh

    /** The novel is being read, and its chapters have other addresses now. Nothing was changed. */
    data object Busy : ChapterRefresh

    /** A response to a later request has already been committed. */
    data object Superseded : ChapterRefresh
}

/**
 * Brings a novel's stored chapters in line with a fetched list, for every screen and for library
 * updates. A matched chapter keeps its row, and with it what the reader has on it: read state,
 * place, download. What names a chapter by its address follows here: History, Updates and the
 * illustrations. Sync follows by the notes of its own triggers (see `LibraryMirror`).
 */
@Singleton
class ChapterListRefresher @Inject constructor(
    private val database: AppDatabase,
    private val images: ChapterImageStore,
    private val activeReader: ActiveReaderTracker,
    private val tts: dagger.Lazy<TtsPlaybackManager>,
) {
    internal val requests = ChapterRequests()

    /** A detail response can arrive after a newer refresh, too. */
    internal suspend fun <T> saveDetails(request: ChapterRequests.Request, block: suspend () -> T): T? =
        request.ifCurrent { database.withTransaction { block() } }

    /**
     * An open reader and read-aloud go through the list they started with, so addresses do not
     * change under them: the refresh then is [ChapterRefresh.Busy], and the next one applies it.
     * With [userAsked], it waits for the reader to close, and reading aloud stops.
     */
    internal suspend fun refresh(
        request: ChapterRequests.Request,
        novelId: Long,
        sourcePackage: String,
        fetched: List<Chapter>,
        userAsked: Boolean = false,
        status: NovelStatus = NovelStatus.UNKNOWN,
        allowHidden: () -> Boolean = { true },
        onAccepted: suspend (List<NewChapter>) -> Unit = {},
    ): ChapterRefresh {
        while (true) {
            // Once written, the illustrations follow at once, also when the page is left.
            val result = withContext(NonCancellable) {
                request.apply { refreshOnce(novelId, sourcePackage, fetched, status, allowHidden, onAccepted) }
            }
            if (result != ChapterRefresh.Busy || !userAsked) return result
            if (isReadAloud(novelId)) withContext(Dispatchers.Main.immediate) { tts.get().stop() }
            val rows = database.chapterDao().getChapterMetadataOnce(novelId).map { it.id }
            do delay(BUSY_POLL_MS) while (rows.any(activeReader::isActive))
        }
    }

    private fun isReadAloud(novelId: Long) = tts.get().nowPlaying.value?.novelId == novelId

    private suspend fun refreshOnce(
        novelId: Long,
        sourcePackage: String,
        fetched: List<Chapter>,
        status: NovelStatus,
        allowHidden: () -> Boolean,
        onAccepted: suspend (List<NewChapter>) -> Unit,
    ): ChapterRefresh {
        var moved = false
        // One transaction from the read to the write: what is read meanwhile is not lost, and two
        // refreshes at the same time do not both add the new chapters.
        val result = database.withTransaction {
            // A page may have relocked while waiting for the source or the reader.
            if (!allowHidden() && database.novelDao().catalogBook(novelId)?.hidden != false) {
                return@withTransaction ChapterRefresh.Superseded
            }
            if (status == NovelStatus.COMPLETED && fetched.isEmpty()) {
                return@withTransaction ChapterRefresh.Refused(ISSUE_NO_CHAPTERS)
            }
            val chapterDao = database.chapterDao()
            finishMoves(novelId)
            // Metadata only: the downloaded text of a big library does not fit in memory.
            val existing = chapterDao.getChapterMetadataOnce(novelId)
            val book = database.novelDao().getById(novelId) ?: return@withTransaction ChapterRefresh.Superseded
            val dao = database.chapterProtectionDao()
            val ledger = dao.ledger(book.chapterBook)
            var evidence = emptyMap<Long, StoredEvidence>()
            val oldPlaces = chapterDao.oldPlaceIds(novelId).toSet()
            val checked = protectedChapterPlan(novelId, existing, fetched, ledger, oldPlaces) { ids ->
                ids.chunked(900).flatMap { dao.evidence(it) }.associateBy { it.id }.also { evidence = it }
            }
            val plan = checked.result
            val decision = checked.protection
            val kept = decision.action == Action.KEEP
            val changing = !kept && (plan.reconcile.moves.isNotEmpty() ||
                decision.ledger.protectedBook && plan.reconcile.deleteIds.isNotEmpty())
            val busy = changing && (isReadAloud(novelId) || existing.any { activeReader.isActive(it.id) })
            val outcome = if (kept || plan.refusal != null) "kept" else if (busy) "put off while being read" else "replaced"
            log(novelId, outcome, existing.size, fetched.size, plan)
            if (decision.action == Action.REFUSE) {
                dao.saveChanges(book.chapterBook, ledger, decision.ledger.copy(firstFiltered = ledger.firstFiltered))
                return@withTransaction ChapterRefresh.Refused(requireNotNull(plan.refusal))
            }
            if (busy) {
                dao.saveChanges(book.chapterBook, ledger, checked.observed)
                return@withTransaction ChapterRefresh.Busy
            }
            dao.saveChanges(book.chapterBook, ledger, decision.ledger)
            if (kept) {
                if (status != NovelStatus.UNKNOWN) database.novelDao().setSourceStatus(novelId, status.ordinal)
                onAccepted(emptyList())
                return@withTransaction ChapterRefresh.Applied(emptyList())
            }
            if (decision.ledger.protectedBook && (plan.reconcile.deleteIds.isNotEmpty() ||
                    plan.reconcile.inserts.isNotEmpty() || plan.reconcile.moves.isNotEmpty())) {
                val removed = plan.reconcile.deleteIds.toSet()
                io.grimoire.app.data.sync.checkReturningChapters(
                    io.grimoire.app.data.sync.SupportSyncSql(database.openHelper.writableDatabase),
                    book, decision.ledger, existing.filter { it.id in removed },
                    checked.listed,
                )
            }
            val occurrences = mutableMapOf<Triple<String, String, Float>, Int>()
            for (i in decision.archive) {
                val old = existing[i]
                val key = Triple(old.url, old.name, old.chapterNumber)
                val ordinal = (occurrences[key] ?: 0) + 1
                occurrences[key] = ordinal
                val fact = decision.ledger.urls[old.url]
                val reason = fact?.permanent ?: if (fact?.doubted == true) Reason.CONFLICT else decision.reason
                database.setAside(book, old, old.asStoredRow(evidence[old.id]), reason, ordinal)
            }
            val moves = plan.reconcile.moves
            val retained = if (moves.isEmpty()) emptySet() else dao.imageAddresses(novelId).toSet()
            val imagesToMove = moves.filter { (from, to) -> from !in retained && to !in retained }
            if (imagesToMove.isNotEmpty()) images.noteMoves(novelId, imagesToMove)
            val inserted = chapterDao.reconcileChapters(plan.reconcile.deleteIds, plan.reconcile.updates, plan.reconcile.inserts)
            moved = imagesToMove.isNotEmpty()
            if (plan.reconcile.updates.isNotEmpty()) {
                val oldUrls = existing.associate { it.id to it.url }
                for (change in plan.reconcile.updates) {
                    val from = oldUrls.getValue(change.id)
                    if (from == change.url) continue
                    database.readingHistoryDao().moveBound(novelId, change.id, from, change.url)
                    database.libraryUpdateDao().moveBound(novelId, change.id, from, change.url)
                }
            }
            // A different, earlier response may have completed the book since these details arrived.
            if (status != NovelStatus.UNKNOWN) database.novelDao().setSourceStatus(novelId, status.ordinal)
            val news = plan.newRows(inserted)
            onAccepted(news)
            ChapterRefresh.Applied(news)
        }
        // Once committed, a file failure cannot make this generation unaccepted.
        if (moved) try {
            database.withTransaction { finishMoves(novelId) }
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            Log.w(TAG, "Could not finish moving illustrations for novel $novelId", failure)
        }
        return result
    }

    /** For the start of the app, which may have been closed right after a refresh was saved. */
    suspend fun finishInterrupted() {
        for (novelId in images.novelsWithMoves()) database.withTransaction { finishMoves(novelId) }
    }

    /** In a transaction, so that it never meets a refresh that is noted but not saved yet. */
    private suspend fun finishMoves(novelId: Long) {
        if (novelId !in images.novelsWithMoves()) return
        images.finishMoves(novelId, database.chapterDao().getChapterMetadataOnce(novelId).mapTo(HashSet()) { it.url })
    }

    /** Novel id only: a title can belong to a hidden category. */
    private fun log(novelId: Long, outcome: String, existing: Int, fetched: Int, plan: ChapterRefreshPlan) {
        val merge = plan.merge
        if (plan.refusal == null && merge.matchedByName + merge.matchedByNumber + merge.droppedRead == 0) return
        Log.w(
            TAG,
            "Chapters of novel $novelId: $outcome existing=$existing fetched=$fetched" +
                " byUrl=${merge.matchedByUrl} byName=${merge.matchedByName} byNumber=${merge.matchedByNumber}" +
                " new=${plan.new.size} readStateDropped=${merge.droppedRead}",
        )
    }

    private companion object {
        const val TAG = "ChapterListRefresher"
        const val BUSY_POLL_MS = 500L
    }
}
