package io.grimoire.app.data.libraryupdate

import io.grimoire.api.model.novel.Chapter
import io.grimoire.app.data.local.dao.ChapterMetaUpdate
import io.grimoire.app.data.local.entity.ChapterEntity

/**
 * Outcome of matching a freshly fetched chapter list against the rows already
 * stored for a novel. [priors] is aligned index-for-index with the fetched
 * list: the existing row whose state (read / progress / download) the fetched
 * chapter inherits, or null when the chapter has no prior identity and starts
 * fresh.
 */
internal class ChapterMergeResult(
    val priors: List<ChapterEntity?>,
    val matchedByUrl: Int,
    val matchedByName: Int,
    val matchedByNumber: Int,
    /** Existing rows with read state that matched nothing and will be dropped by the replace. */
    val droppedRead: Int,
)

/**
 * Matches [fetched] chapters to [existing] rows so per-chapter state survives a
 * refresh.
 *
 * URL is the primary identity. Some sources, however, rewrite chapter URLs
 * between fetches (volatile tokens, slug changes, site migrations); with a
 * URL-only join the old row is deleted by the replace and its read state
 * silently vanishes — or appears to "migrate" to whatever chapter now sorts in
 * its place. The fallback pass rescues that case by matching leftover rows on
 * chapter name, but only when the name is unique on both sides, so two
 * same-named chapters can never swap state. A site that spells its titles
 * differently as well leaves [matchByNumber], which matches only what is
 * certain. Chapters matched by no pass inherit nothing.
 */
internal fun matchChapters(
    existing: List<ChapterEntity>,
    fetched: List<Chapter>,
): ChapterMergeResult {
    // Index of the existing row each fetched chapter takes over, or -1.
    val matched = IntArray(fetched.size) { -1 }
    val claimed = BooleanArray(existing.size)
    val indexByUrl = HashMap<String, Int>(existing.size)
    existing.forEachIndexed { i, e -> indexByUrl.putIfAbsent(e.url, i) }

    var byUrl = 0
    fetched.forEachIndexed { i, ch ->
        val at = indexByUrl[ch.url] ?: return@forEachIndexed
        if (!claimed[at]) {
            matched[i] = at
            claimed[at] = true
            byUrl++
        }
    }

    var byName = 0
    var byNumber = 0
    if (byUrl < fetched.size && existing.size > byUrl) {
        // Unclaimed existing rows keyed by name; ambiguous (repeated) names are
        // unmatchable and stay out of the map.
        val unclaimedIndexByName = existing.indices.asSequence()
            .filterNot { claimed[it] }
            .filter { existing[it].name.isNotBlank() }
            .groupBy { existing[it].name.trim() }
            .filterValues { it.size == 1 }
            .mapValues { it.value.single() }
        // The fetched side must be unambiguous too.
        val fetchedNameCounts = fetched.groupingBy { it.name.trim() }.eachCount()
        fetched.forEachIndexed { i, ch ->
            if (matched[i] >= 0) return@forEachIndexed
            val name = ch.name.trim()
            if (name.isEmpty() || fetchedNameCounts[name] != 1) return@forEachIndexed
            val at = unclaimedIndexByName[name] ?: return@forEachIndexed
            matched[i] = at
            byName++
        }
        if (byUrl + byName < minOf(fetched.size, existing.size)) {
            byNumber = matchByNumber(
                existing.map { NumberedChapter(it.name, it.chapterNumber) },
                fetched.map { NumberedChapter(it.name, it.chapterNumber) },
                matched,
            )
        }
    }

    matched.forEach { if (it >= 0) claimed[it] = true }
    val droppedRead = existing.indices.count { !claimed[it] && existing[it].read }
    return ChapterMergeResult(matched.map { existing.getOrNull(it) }, byUrl, byName, byNumber, droppedRead)
}

/**
 * The [fetched] chapters to tell the reader about, by index: those nobody could read here before.
 * That is a chapter that was locked and no longer is, and one no saved chapter became, unless it
 * took the place of a saved chapter that is gone. Such a chapter was here under another address and
 * title, too different to be sure it is the same one, so it starts unread, but it is not news.
 *
 * Both lists are read in reading order. Between two chapters that stayed, as many unmatched
 * chapters as are gone took their places, the earliest first. One lone chapter gone from the end
 * takes none: that was a notice or a teaser, and the real chapter is news.
 */
internal fun newChapters(existing: List<ChapterEntity>, fetched: List<Chapter>, merge: ChapterMergeResult): List<Int> {
    if (existing.isEmpty()) return emptyList()
    val stayed = merge.priors.mapNotNullTo(HashSet()) { it?.id }
    // How many are gone right after each chapter that stayed, by the row id of that chapter.
    val gone = HashMap<Long?, Int>()
    var after: Long? = null
    for (row in existing.sortedWith(compareBy({ it.chapterNumber }, { it.id }))) {
        if (row.id in stayed) after = row.id else gone.merge(after, 1, Int::plus)
    }
    if (gone[after] == 1) gone.remove(after)

    val new = ArrayList<Int>()
    after = null
    for (i in fetched.indices.sortedBy { fetched[it].chapterNumber }) {
        val prior = merge.priors[i]
        if (prior != null) {
            after = prior.id
            if (prior.locked && !fetched[i].locked) new += i
            continue
        }
        val places = gone[after] ?: 0
        if (places > 0) gone[after] = places - 1 else new += i
    }
    return new.sorted()
}

/**
 * The in-place reconciliation [ChapterDao.reconcileChapters][io.grimoire.app.data.local.dao.ChapterDao.reconcileChapters]
 * applies to bring a novel's stored chapters in line with a freshly fetched list
 * without round-tripping any chapter's downloaded text through memory.
 */
internal class ChapterReconcilePlan(
    /** Ids of existing rows the source no longer lists. */
    val deleteIds: List<Long>,
    /** Metadata-only rewrites of rows whose state (read flag, download) is kept. */
    val updates: List<ChapterMetaUpdate>,
    /** Genuinely new chapters, inserted with fresh (unread, undownloaded) state. */
    val inserts: List<ChapterEntity>,
    /**
     * Old address to new, of each updated row whose address changed. What names a chapter by its
     * address, and not by its row, has to follow.
     */
    val moves: Map<String, String>,
)

/**
 * True when a reconcile would delete a suspicious fraction of an established chapter list and the
 * fetched one is shorter — the signature of a silently truncated fetch (a throttled site serving a
 * partial list) rather than a real mass removal. Callers keep the existing list and warn instead of
 * deleting. A list that is not shorter was not cut off, however little of it is recognized. Short
 * lists are exempt: sources legitimately restructure small catalogs, and the blast radius is tiny.
 */
internal fun isSuspectTruncation(existingCount: Int, fetchedCount: Int, deleteCount: Int): Boolean =
    existingCount >= SUSPECT_TRUNCATION_MIN_LIST && fetchedCount < existingCount && deleteCount * 2 > existingCount

internal const val SUSPECT_TRUNCATION_MIN_LIST = 20

/**
 * True when most of an established list was not found in the fetched one, by address, title or
 * number, and more than a tenth of the [ofReader] chapters the reader has something on would go
 * with it: [readerLoses] of them. That is another novel, this one in another language, or a list so
 * changed that nobody can say which chapter is which.
 */
internal fun losesTooMuch(existingCount: Int, deleteCount: Int, ofReader: Int, readerLoses: Int): Boolean =
    existingCount >= SUSPECT_TRUNCATION_MIN_LIST && deleteCount * 2 > existingCount && readerLoses * 10 > ofReader

/**
 * True when a fetched list shouldn't replace the stored one: it came back empty, it looks truncated
 * ([isSuspectTruncation]), or it would take too much of the reader's with it ([losesTooMuch]).
 * Applying it would delete read state and downloaded text.
 */
internal fun shouldKeepExistingList(
    existingCount: Int,
    fetchedCount: Int,
    deleteCount: Int,
    ofReader: Int = 0,
    readerLoses: Int = 0,
): Boolean = (fetchedCount == 0 && existingCount > 0) ||
    isSuspectTruncation(existingCount, fetchedCount, deleteCount) ||
    losesTooMuch(existingCount, deleteCount, ofReader, readerLoses)

/** The reader read this chapter, began it, or has it downloaded or in the download queue. */
internal fun ChapterEntity.hasReaderState(oldPlaces: Set<Long>): Boolean =
    read || firstReadAt != null || readProgress > 0f || id in oldPlaces || downloadStatus != 0

// Stored as update issues, and translated by exact match in UpdateIssuesScreen.
internal const val ISSUE_NO_CHAPTERS = "Source returned no chapters — kept the existing list"
internal const val ISSUE_CHAPTER_LIST_CHANGED = "Source's chapter list changed too much — kept the existing list"

/** Stored for a list that is not shorter, but holds too few of the reader's chapters. */
internal const val ISSUE_CHAPTERS_UNRECOGNISED = "Source's chapters could not be matched — kept the existing list"

/**
 * Ceiling on how many "new" chapters one sync may log to the updates feed for a
 * single novel. A count above it is almost always chapters being *re-detected*
 * after an earlier truncated sync deleted them (no translator drops 150+
 * chapters of one novel in the hours between syncs), so the feed entries are
 * suppressed and a warning is recorded instead. The chapters themselves are
 * still reconciled into the database either way.
 */
internal const val MAX_LOGGED_NEW_CHAPTERS = 150

/**
 * Turns a [matchChapters] result into the delete / update / insert sets a refresh
 * applies. Each fetched chapter with changed metadata becomes an in-place [update]
 * of that row (its read state and downloaded content stay put); each fetched
 * chapter with no prior is a fresh [insert]; every existing row that matched
 * nothing is [delete]d. Pure — no downloaded text is touched.
 */
internal fun buildReconcilePlan(
    novelId: Long,
    existing: List<ChapterEntity>,
    fetched: List<Chapter>,
    merge: ChapterMergeResult,
): ChapterReconcilePlan {
    val claimedIds = merge.priors.mapNotNullTo(HashSet()) { it?.id }
    val deleteIds = existing.asSequence()
        .filterNot { it.id in claimedIds }
        .map { it.id }
        .toList()
    val updates = ArrayList<ChapterMetaUpdate>(fetched.size)
    val inserts = ArrayList<ChapterEntity>()
    fetched.forEachIndexed { i, ch ->
        val prev = merge.priors[i]
        if (prev != null) {
            if (prev.url != ch.url || prev.name != ch.name ||
                prev.uploadDate != ch.uploadDate || prev.chapterNumber != ch.chapterNumber ||
                prev.translator != ch.translator || prev.locked != ch.locked
            ) updates += ChapterMetaUpdate(
                id = prev.id,
                url = ch.url,
                name = ch.name,
                uploadDate = ch.uploadDate,
                chapterNumber = ch.chapterNumber,
                translator = ch.translator,
                locked = ch.locked,
            )
        } else {
            inserts += ChapterEntity(
                novelId = novelId,
                url = ch.url,
                name = ch.name,
                uploadDate = ch.uploadDate,
                chapterNumber = ch.chapterNumber,
                translator = ch.translator,
                locked = ch.locked,
            )
        }
    }
    // An address the source still lists, or that two chapters share, does not say which one it means.
    val listed = fetched.groupingBy { it.url }.eachCount()
    val shared = existing.groupingBy { it.url }.eachCount()
    val moves = LinkedHashMap<String, String>()
    fetched.forEachIndexed { i, ch ->
        val from = merge.priors[i]?.url ?: return@forEachIndexed
        if (from != ch.url && from !in listed && shared[from] == 1 && listed[ch.url] == 1) moves[from] = ch.url
    }
    return ChapterReconcilePlan(deleteIds, updates, inserts, moves)
}

/** What a refresh does with a fetched list. */
internal class ChapterRefreshPlan(
    val merge: ChapterMergeResult,
    val reconcile: ChapterReconcilePlan,
    /** The stored list is kept as it is, for this reason: one of the issue messages above. */
    val refusal: String?,
    /** What to tell the reader about, as [newChapters] has it: indexes of fetched chapters. */
    val new: List<Int>,
    private val fetched: List<Chapter>,
    // A restricted old address can lose its row while the unlock notice still belongs to this listing.
    private val unlocks: List<ChapterEntity?> = merge.priors,
) {
    /** The rows of [new] once the plan is carried out. [insertedIds] has the row id of each insert, in their order. */
    fun newRows(insertedIds: List<Long>): List<NewChapter> {
        val inserted = HashMap<Int, ChapterEntity>()
        var next = 0
        merge.priors.forEachIndexed { i, prior ->
            if (prior == null) inserted[i] = reconcile.inserts[next].copy(id = insertedIds[next]).also { next++ }
        }
        return new.map { i ->
            val chapter = fetched[i]
            val prior = merge.priors[i] ?: return@map NewChapter(inserted.getValue(i), unlocked = unlocks[i] != null)
            NewChapter(
                prior.copy(
                    url = chapter.url, name = chapter.name, uploadDate = chapter.uploadDate,
                    chapterNumber = chapter.chapterNumber, translator = chapter.translator, locked = chapter.locked,
                ),
                unlocked = true,
            )
        }
    }
}

/** A chapter to tell the reader about. [unlocked]: it was here, and can be read only now. */
internal class NewChapter(val row: ChapterEntity, val unlocked: Boolean)

/** Decides what [fetched] changes for a novel with the rows [existing]. Pure. */
internal fun planChapterRefresh(
    novelId: Long, existing: List<ChapterEntity>, fetched: List<Chapter>, oldPlaces: Set<Long> = emptySet(),
): ChapterRefreshPlan {
    val merge = matchChapters(existing, fetched)
    val plan = buildReconcilePlan(novelId, existing, fetched, merge)
    val deleted = plan.deleteIds.toHashSet()
    // Pages that repeat do not make a cut-off list longer.
    val listed = fetched.distinctBy { it.url to it.name }.size
    val refused = shouldKeepExistingList(
        existing.size, listed, deleted.size,
        ofReader = existing.count { it.hasReaderState(oldPlaces) },
        readerLoses = existing.count { it.id in deleted && it.hasReaderState(oldPlaces) },
    )
    val refusal = when {
        !refused -> null
        fetched.isEmpty() -> ISSUE_NO_CHAPTERS
        listed < existing.size -> ISSUE_CHAPTER_LIST_CHANGED
        else -> ISSUE_CHAPTERS_UNRECOGNISED
    }
    val new = if (refused) emptyList() else newChapters(existing, fetched, merge)
    return ChapterRefreshPlan(merge, plan, refusal, new, fetched)
}
