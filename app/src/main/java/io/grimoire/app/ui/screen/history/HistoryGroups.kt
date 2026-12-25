package io.grimoire.app.ui.screen.history

import io.grimoire.app.data.local.entity.BrowsingHistoryEntity
import io.grimoire.app.data.local.entity.ReadingHistoryEntity
import io.grimoire.app.ui.component.LogLine
import io.grimoire.app.ui.component.LogList
import io.grimoire.app.ui.component.LogRow
import io.grimoire.app.ui.component.daySections
import java.time.LocalDate
import java.time.ZoneId

/** A chapter in History. */
internal data class OpenedChapter(val entry: ReadingHistoryEntity) : LogLine {
    override val ids: List<Long> = listOf(entry.id)
    override val name: String get() = entry.chapterName
    override val number: Float get() = entry.chapterNumber
    override val time: Long get() = entry.openedAt
}

internal typealias ReadingList = LogList<LocalDate, OpenedChapter>

/** A page of novels. Its rows have no chapters; [novels] has what a row's id stands for. */
internal data class BrowsingList(val log: LogList<LocalDate, Nothing>, val novels: Map<Long, BrowsingHistoryEntity>)

/** One row per novel per day, with its chapters in the order they were opened, newest first. */
internal fun readingByDay(entries: List<ReadingHistoryEntity>, zone: ZoneId): ReadingList = LogList(
    daySections(entries, zone, { it.openedAt }, { "${it.sourcePackage}/${it.novelUrl}" }) { key, opened ->
        val latest = opened.first()
        LogRow(
            key = key,
            title = latest.novelTitle,
            coverUrl = latest.novelThumbnailUrl,
            ids = opened.map { it.id },
            lines = opened.map(::OpenedChapter),
            time = latest.openedAt,
        )
    },
)

/** The log keeps each novel once, with the last time it was opened. */
internal fun browsingByDay(entries: List<BrowsingHistoryEntity>, zone: ZoneId) = BrowsingList(
    log = LogList(
        daySections(entries, zone, { it.openedAt }, { it.id.toString() }) { key, opened ->
            val novel = opened.first()
            LogRow(key, novel.novelTitle, novel.novelThumbnailUrl, listOf(novel.id), emptyList(), novel.openedAt)
        },
    ),
    novels = entries.associateBy { it.id },
)
