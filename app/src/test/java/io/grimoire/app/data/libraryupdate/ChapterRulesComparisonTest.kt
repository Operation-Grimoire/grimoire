package io.grimoire.app.data.libraryupdate

import io.grimoire.api.model.novel.Chapter
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.reading.Action
import io.grimoire.reading.ChapterRuleVectors
import io.grimoire.reading.Direction
import io.grimoire.reading.Evidence
import io.grimoire.reading.Fact
import io.grimoire.reading.Label
import io.grimoire.reading.Ledger
import io.grimoire.reading.Merge
import io.grimoire.reading.Outcome
import io.grimoire.reading.Reason
import io.grimoire.reading.Row
import io.grimoire.reading.checkLinks
import io.grimoire.reading.decideBackup
import io.grimoire.reading.planProtectedRefresh
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterRulesComparisonTest {
    private val vectors = ChapterRuleVectors(::merge)

    @Test fun gates() = vectors.gates()
    @Test fun correctedListings() = vectors.correctedListings()
    @Test fun ordinary() = vectors.ordinary()
    @Test fun doubts() = vectors.doubts()
    @Test fun protectedRefresh() = vectors.protectedRefresh()

    @Test fun ordinaryBooksKeepTheWholeMerge() {
        val random = Random(423)
        for (locks in listOf(false, true)) {
            repeat(300) { example ->
                val size = random.nextInt(8, 61)
                val firstLock = if (locks) size - random.nextInt(1, 8) else size + 1
                val unlock = locks && random.nextBoolean()
                val mode = example % 10
                val at = if (mode == 5) size else random.nextInt(1, size + 1)
                val insert = mode in 4..6
                val remove = mode == 7
                val numbered = random.nextInt(8) != 0
                fun chapter(i: Int, fresh: Boolean): Row {
                    val number = when {
                        !fresh -> i
                        insert && i >= at -> i + 1
                        remove && i > at -> i - 1
                        else -> i
                    }
                    val title = when {
                        mode == 0 && fresh && i == at -> "Forest at dwan near the village $i"
                        mode == 1 && fresh -> "La última noche $i"
                        mode == 2 && i >= firstLock -> if (fresh) "Autumn rose $i" else ""
                        else -> "Forest at dawn near the village $i"
                    }
                    val volume = if (mode == 3) (if (fresh) "Volume One " else "Vol 1 ") else ""
                    val prefix = if (mode == 6) "Part ${'A' + number % 26}" else "Chapter $number"
                    val url = if (mode == 8 && fresh) "/moved/$i" else "/c/$i"
                    return Row(
                        url, Label("$volume$prefix: $title", number.toDouble().takeIf { numbered }),
                        locked = i >= firstLock && !(fresh && unlock),
                        body = !fresh && random.nextInt(8) == 0,
                        mark = !fresh && random.nextBoolean(),
                    )
                }
                val old = (1..size).map { chapter(it, false) }
                val next = buildList {
                    for (i in 1..size) {
                        if (insert && i == at) add(Row("/new", Label("New", i.toDouble()), locked = locks))
                        if (!remove || i != at) add(chapter(i, true))
                    }
                    if (mode == 5) add(Row("/tail", Label("Tail", size + 2.0), locked = locks))
                }
                val expected = merge(old, next)
                val plan = planProtectedRefresh(old, next, checkLinks(old, next, Ledger()), expected)
                val where = "locked=$locks, list=$example"
                assertEquals(where, Action.APPLY, plan.action)
                assertEquals(where, expected, plan.result)
                assertTrue(where, plan.ledger.urls.values.none { it.permanent != null || it.doubted })
                if (!locks) assertTrue(where, plan.archive.isEmpty())
            }
        }
    }

    @Test fun labelVetoUsesTheMatchersWords() {
        val titles = listOf(
            "Chapter 12", "Vol 2 Ch. 12: The storm", "Episode 12 The Storm", "第12章 The Storm",
            "Capítulo 12: The storm!", "Chapter 13: The stоrm", "The storms", "Storm 1", "Storm 2",
            "Chapter 1: The Storm", "Chapter 211: The Storm", "Chapter 211: The Storm 2", "Chapter 12.5: Dawn",
            "C. 1,200: It's Dawn", "Ｄａｗｎ", "Dawn", "Tide", "X", "Y", "12.5 — The Storm",
        )
        for (a in titles) for (b in titles) {
            val left = readChapterTitle(a, 12f).text
            val right = readChapterTitle(b, -1f).text
            val row = Row("/offer", Label(a, 12.0), locked = true)
            val field = Evidence(true, true, row.url, Fact(everLocked = true), 1, false, row, Label(b, null), false)
            assertEquals("$a / $b", left.isEmpty() || right.isEmpty() || alike(left, right),
                decideBackup(Direction.IN, field).outcome == Outcome.ALLOW)
        }
    }

    private fun merge(old: List<Row>, next: List<Row>): Merge {
        val stored = old.mapIndexed { i, row ->
            ChapterEntity(
                id = i + 1L, novelId = 1, url = row.url, name = row.label.title.orEmpty(),
                chapterNumber = row.label.number?.toFloat() ?: -1f, locked = row.locked,
                read = row.mark, readAnchorItemOffset = if (row.place) 71 else 0,
                downloadStatus = if (row.body) 3 else 0,
            )
        }
        val listed = next.map { row ->
            Chapter(url = row.url, name = row.label.title.orEmpty(),
                chapterNumber = row.label.number?.toFloat() ?: -1f, locked = row.locked)
        }
        val plan = planChapterRefresh(1, stored, listed)
        val reason = when (plan.refusal) {
            null -> null
            ISSUE_NO_CHAPTERS -> Reason.EMPTY
            ISSUE_CHAPTER_LIST_CHANGED -> Reason.TRUNCATED
            ISSUE_CHAPTERS_UNRECOGNISED -> Reason.UNRECOGNISED
            else -> error(plan.refusal)
        }
        return Merge(plan.merge.priors.map { it?.id?.toInt()?.minus(1) }, plan.reconcile.moves, plan.new, reason)
    }
}
