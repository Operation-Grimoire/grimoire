package io.grimoire.app.data.libraryupdate

import io.grimoire.api.model.novel.Chapter
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.source.FetchedChapterList
import io.grimoire.reading.Action
import io.grimoire.reading.Label
import io.grimoire.reading.Ledger
import io.grimoire.reading.Merge
import io.grimoire.reading.Plan
import io.grimoire.reading.Reason
import io.grimoire.reading.Row
import io.grimoire.reading.checkLinks
import io.grimoire.reading.planProtectedRefresh

data class StoredEvidence(val id: Long, val saved: Boolean, val place: Boolean, val marked: Boolean)

internal fun ChapterEntity.asStoredRow(extra: StoredEvidence? = null) = Row(
    url, Label(name, chapterNumber.toDouble()), locked, uploadDate, translator, id,
    body = extra?.saved ?: (downloadStatus in ChapterDownloadStatus.HAS_CONTENT_ORDINALS),
    place = readProgress > 0f || readAnchorItemIndex != 0 || readAnchorItemOffset != 0 || extra?.place == true,
    mark = read || firstReadAt != null || extra?.marked == true,
)

private fun Chapter.row(index: Int, page: Int = 0) =
    Row(url, Label(name, chapterNumber.toDouble()), locked, uploadDate, translator, index.toLong(), page = page)

internal class ProtectedChapterPlan(
    val result: ChapterRefreshPlan, val protection: Plan, val observed: Ledger, val listed: List<Row>,
)

/** Keep the ordinary matcher and its cut-off guard. A rejected pair gets no second chance. */
internal suspend fun protectedChapterPlan(
    novelId: Long,
    existing: List<ChapterEntity>,
    fetched: List<Chapter>,
    past: Ledger,
    oldPlaces: Set<Long> = emptySet(),
    evidence: suspend (List<Long>) -> Map<Long, StoredEvidence> = { emptyMap() },
): ProtectedChapterPlan {
    val ordinary = planChapterRefresh(novelId, existing, fetched, oldPlaces)
    val before = existing.map { it.asStoredRow() }
    val listed = fetched.mapIndexed { index, chapter -> chapter.row(index) }
    val pages = (fetched as? FetchedChapterList)?.pages
    val raw = if (pages.isNullOrEmpty()) listed else buildList {
        pages.forEachIndexed { page, rows -> rows.forEach { add(it.row(size, page + 1)) } }
    }
    val ledger = if (pages?.isEmpty() == true) past.copy(firstFiltered = false) else past
    val links = checkLinks(before, raw, ledger)
    val indices = HashMap<Long, Int>(existing.size * 2)
    existing.forEachIndexed { i, row -> indices[row.id] = i }
    val prior = Merge(
        ordinary.merge.priors.map { it?.let { row -> indices.getValue(row.id) } },
        ordinary.reconcile.moves, ordinary.new,
        when (ordinary.refusal) {
            null -> null
            ISSUE_NO_CHAPTERS -> Reason.EMPTY
            ISSUE_CHAPTER_LIST_CHANGED -> Reason.TRUNCATED
            else -> Reason.UNRECOGNISED
        },
    )
    val initial = planProtectedRefresh(before, listed, links, prior)
    // Only displaced rows can need the extra receipt, body and checkpoint queries.
    val plan = if (initial.ledger.protectedBook &&
        (initial.action == Action.APPLY || initial.reason == Reason.DISPLACED)
    ) {
        val claimed = BooleanArray(before.size)
        initial.result.priors.forEach { if (it != null) claimed[it] = true }
        val displaced = existing.indices.filterNot { claimed[it] }
        if (displaced.isEmpty()) initial else {
            val extra = evidence(displaced.map { existing[it].id })
            val enriched = before.toMutableList()
            for (i in displaced) enriched[i] = existing[i].asStoredRow(extra[existing[i].id])
            planProtectedRefresh(enriched, listed, links, prior)
        }
    } else initial
    val result = when {
        plan.action == Action.REFUSE -> ChapterRefreshPlan(ordinary.merge, ordinary.reconcile,
            ordinary.refusal ?: ISSUE_CHAPTERS_UNRECOGNISED, emptyList(), fetched)
        plan.action == Action.KEEP || plan.result == prior -> ordinary
        else -> {
            val priors = plan.result.priors.map { at -> at?.let { existing[it] } }
            val merge = ChapterMergeResult(priors, ordinary.merge.matchedByUrl, ordinary.merge.matchedByName,
                ordinary.merge.matchedByNumber, ordinary.merge.droppedRead)
            ChapterRefreshPlan(merge, buildReconcilePlan(novelId, existing, fetched, merge), null, plan.result.news, fetched, ordinary.merge.priors)
        }
    }
    return ProtectedChapterPlan(result, plan, links.onRefusal.copy(firstFiltered = past.firstFiltered), listed)
}
