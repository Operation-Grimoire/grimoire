package io.grimoire.app.data.libraryupdate

import io.grimoire.api.model.novel.Chapter
import io.grimoire.app.data.libraryupdate.LongNovel.saved
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.local.entity.ChapterEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Lists in which every address changed, and more than the addresses. A saved chapter goes to the
 * chapter it is, or to none: never to another one, which would take its read mark.
 */
class ChapterListMatchTest {
    /** What each saved title became, or null when nothing took over its row. */
    private fun follow(old: List<Pair<Float, String>>, new: List<Pair<Float, String>>): Map<String, String?> {
        val saved = list("old", old).saved()
        val fetched = list("new", new)
        val priors = matchChapters(saved, fetched).priors
        return saved.associate { row -> row.name to priors.indexOfFirst { it?.id == row.id }.takeIf { it >= 0 }?.let { fetched[it].name } }
    }

    private fun list(site: String, chapters: List<Pair<Float, String>>) =
        chapters.mapIndexed { i, (number, name) -> Chapter(url = "/$site/$i", name = name, chapterNumber = number) }

    private fun numbered(numbers: IntRange, name: (Int) -> String) = numbers.map { it.toFloat() to name(it) }
    private fun plain(numbers: IntRange) = numbered(numbers) { "Chapter $it: ${LongNovel.title(it)}" }
    private fun older(numbers: IntRange) = numbered(numbers) { "C.$it ${LongNovel.title(it)}" }

    private fun assertEachFollows(old: List<Pair<Float, String>>, new: List<Pair<Float, String>>, matches: List<Pair<String, String?>>) =
        assertEquals(matches.toMap(), follow(old, new))

    // ---- Volumes that start again ----

    @Test fun `volumes that restart their numbers match by title only`() {
        fun volumes(prefix: String, title: (Int) -> String) =
            (1..2).flatMap { v -> (1..5).map { it.toFloat() to "$prefix$it ${title(v * 10 + it)}".trim() } }
        val old = volumes("C.") { LongNovel.title(it) }
        val new = volumes("Chapter ") { LongNovel.title(it) }
        assertEachFollows(old, new, old.zip(new) { a, b -> a.second to b.second })
        // Without titles of their own, chapter 1 can be that of either volume.
        val bare = follow(volumes("C.") { "" }.mapIndexed { i, c -> c.first to c.second + " ".repeat(i / 5) + "#".repeat(i / 5) }, new)
        assertTrue(bare.values.all { it == null })
    }

    @Test fun `a number that occurs once does not count where others start again`() {
        // Volume 1 has 5 chapters and volume 2 has 7: numbers 6 and 7 occur once in the old list. The
        // new list numbers 6 and 7 in volume 1, which got them later.
        val old = numbered(1..5) { "C.$it" } + numbered(1..7) { "C.$it." }
        val new = numbered(1..7) { "Chapter $it - A" } + numbered(1..5) { "Chapter $it - B" }
        assertTrue(follow(old, new).values.all { it == null })
    }

    @Test fun `the volume in the title is part of what a chapter is`() {
        val old = listOf(1f to "Vol. 1 Ch. 1 Dawn", 2f to "Vol. 1 Ch. 2 Dusk", 3f to "Vol. 2 Ch. 1 Dawn", 4f to "Vol. 2 Ch. 2 Dusk")
        val new = listOf(
            1f to "Volume 1 Chapter 1: Dawn", 2f to "Volume 1 Chapter 2: Dusk",
            3f to "Volume 3 Chapter 1: Dawn", 4f to "Volume 3 Chapter 2: Dusk",
        )
        val follow = follow(old, new)
        assertEquals(null, follow["Vol. 2 Ch. 1 Dawn"])
        assertEquals(null, follow["Vol. 2 Ch. 2 Dusk"])
    }

    // ---- Numbers between, missing, and extras ----

    @Test fun `a chapter 12,5 is not chapter 12 or 13`() {
        val old = plain(1..12) + (12.5f to "C.12.5 Side story") + plain(13..20)
        val new = older(1..12) + (12.5f to "Chapter 12.5: Side story") + older(13..20)
        assertEachFollows(old, new, old.zip(new) { a, b -> a.second to b.second })
        // Here before, and not there now.
        val gone = follow(old, older(1..20))
        assertEquals(null, gone["C.12.5 Side story"])
        assertEquals("C.13 ${LongNovel.title(13)}", gone["Chapter 13: ${LongNovel.title(13)}"])
    }

    @Test fun `chapters without a number match by title only`() {
        val old = plain(1..10) + listOf(-1f to "Extra Beach day", -1f to "Notice of a break")
        val new = older(1..10) + listOf(-1f to "Extra: Beach day!", -1f to "Notice: back on Monday")
        val follow = follow(old, new)
        assertEquals("Extra: Beach day!", follow["Extra Beach day"])
        assertEquals(null, follow["Notice of a break"])
        assertEquals("C.10 ${LongNovel.title(10)}", follow["Chapter 10: ${LongNovel.title(10)}"])
    }

    @Test fun `a gap in either list moves nothing`() {
        val old = plain(1..30).filterNot { it.first == 7f }
        val new = older(1..30).filterNot { it.first == 19f }
        val follow = follow(old, new)
        for ((number, name) in old) assertEquals(new.firstOrNull { it.first == number }?.second, follow[name])
    }

    // ---- Duplicates ----

    @Test fun `a number that occurs twice names nothing`() {
        val bare = numbered(1..10) { "C.$it" }
        val twice = numbered(1..10) { "Chapter $it" } + (5f to "Chapter 5 (2)")
        assertEquals(null, follow(bare, twice)["C.5"])
        assertEquals("Chapter 6", follow(bare, twice)["C.6"])
        val follow = follow(twice, bare)
        assertEquals(null, follow["Chapter 5"])
        assertEquals(null, follow["Chapter 5 (2)"])
    }

    @Test fun `a title that occurs twice names nothing`() {
        val old = plain(1..10) + listOf(11f to "C.11 Interlude", 12f to "C.12 Interlude")
        val new = older(1..10) + listOf(12f to "Chapter 12: Interlude", 13f to "Chapter 13: Interlude")
        val follow = follow(old, new)
        // Number 12 is in both, with the same title: that one is certain, and number 11 is gone.
        assertEquals(null, follow["C.11 Interlude"])
        assertEquals("Chapter 12: Interlude", follow["C.12 Interlude"])
    }

    // ---- Lists that were numbered again ----

    @Test fun `a prologue that takes number 1 moves no mark up by one`() {
        val old = plain(1..200)
        val new = listOf(1f to "C.1 Prologue") + numbered(2..201) { "C.$it ${LongNovel.title(it - 1)}" }
        assertNoneWrong(old, new) { it + 1 }
    }

    @Test fun `a chapter added or taken out in the middle stops the numbers after it`() {
        val old = plain(1..200)
        assertNoneWrong(old, older(1..99) + numbered(100..199) { "C.$it ${LongNovel.title(it + 1)}" }) { if (it < 100) it else it - 1 }
        assertNoneWrong(old, older(1..99) + (100f to "C.100 Something else") + numbered(101..201) { "C.$it ${LongNovel.title(it - 1)}" }) {
            if (it < 100) it else it + 1
        }
    }

    @Test fun `chapters with titles of their own follow when the list was numbered again`() {
        val old = plain(1..200)
        val prologue = listOf(1f to "C.1 Prologue") + numbered(2..201) { "C.$it ${LongNovel.title(it - 1)}" }
        val byPrologue = follow(old, prologue)
        for (n in 1..200) assertEquals("C.${n + 1} ${LongNovel.title(n)}", byPrologue["Chapter $n: ${LongNovel.title(n)}"])

        val removed = older(1..99) + numbered(100..199) { "C.$it ${LongNovel.title(it + 1)}" }
        val byRemoved = follow(old, removed)
        assertEquals(null, byRemoved["Chapter 100: ${LongNovel.title(100)}"])
        for (n in 101..200) assertEquals("C.${n - 1} ${LongNovel.title(n)}", byRemoved["Chapter $n: ${LongNovel.title(n)}"])

        // One title under another number is no list that was numbered again.
        val lone = older(1..199) + (250f to "C.250 ${LongNovel.title(200)}")
        assertEquals(null, follow(old, lone)["Chapter 200: ${LongNovel.title(200)}"])
    }

    @Test fun `chapters with titles alike stay apart when the numbers moved`() {
        // "The Trial (3)" is the third part under whatever number.
        val old = plain(1..50) + numbered(51..60) { "Chapter $it: The Trial (${it - 50})" } + plain(61..80)
        val new = older(1..50) + (51f to "C.51 A letter") + numbered(52..61) { "C.$it The Trial (${it - 51})" } +
            numbered(62..81) { "C.$it ${LongNovel.title(it - 1)}" }
        assertNoneWrong(old, new) { if (it <= 50) it else it + 1 }
    }

    @Test fun `parts that lost their part number do not shift`() {
        val old = plain(1..50) + numbered(51..53) { "Chapter $it: The Trial" } + plain(54..80)
        val new = older(1..50) + (51f to "C.51 A letter") + numbered(52..54) { "C.$it The Trial" } +
            numbered(55..81) { "C.$it ${LongNovel.title(it - 1)}" }
        assertNoneWrong(old, new) { if (it <= 50) it else it + 1 }
    }

    @Test fun `the last chapters with one title do not shift`() {
        val old = plain(1..50) + numbered(51..53) { "Chapter $it: Interlude" }
        val added = older(1..50) + (51f to "C.51 A letter") + numbered(52..54) { "C.$it Interlude" }
        assertNoneWrong(old, added) { if (it <= 50) it else it + 1 }
        val removed = older(1..49) + numbered(50..52) { "C.$it Interlude" }
        assertNoneWrong(old, removed) { if (it <= 49) it else it - 1 }
    }

    /** Every chapter that is matched is matched to the number [now] gives it. */
    private fun assertNoneWrong(old: List<Pair<Float, String>>, new: List<Pair<Float, String>>, now: (Int) -> Int) {
        val follow = follow(old, new)
        val names = new.associate { it.first.toInt() to it.second }
        for ((number, name) in old) follow[name]?.let { assertEquals("Chapter $number took another's place", names[now(number.toInt())], it) }
    }

    // ---- Titles ----

    @Test fun `another title counts only between two chapters that stayed`() {
        val old = plain(1..20)
        fun retitled(number: Int) = older(1..20).map { if (it.first == number.toFloat()) it.first to "C.$number Nothing alike" else it }
        assertEquals("C.10 Nothing alike", follow(old, retitled(10))["Chapter 10: ${LongNovel.title(10)}"])
        // At the end it can be a notice that gave way to the real chapter.
        assertEquals(null, follow(old, retitled(20))["Chapter 20: ${LongNovel.title(20)}"])
        assertEquals(null, follow(old, retitled(20) + older(21..22))["Chapter 20: ${LongNovel.title(20)}"])
        // Two in a row: it may be another chapter that came between.
        val two = older(1..20).map { if (it.first in 10f..11f) it.first to "C.${it.first.toInt()} Nothing alike ${it.first}" else it }
        assertEquals(null, follow(old, two)["Chapter 10: ${LongNovel.title(10)}"])
    }

    @Test fun `titles are the same but for a correction`() {
        assertTrue(alike("the grey wolf", "the gray wolf"))
        assertTrue(alike("return of the king", "the return of the king"))
        assertEquals(false, alike("the trial 1", "the trial 2"))
        assertEquals(false, alike("broken lighthouse", "silent harbor"))
        // Titles of one letter.
        assertTrue(alike("剑", "剑"))
        assertEquals(false, alike("剑", "梦"))
        assertEquals(false, alike("剑", "剑梦"))
    }

    @Test fun `a title of one letter is a title too`() {
        val old = plain(1..20) + (21f to "C.21 剑")
        assertEquals("Chapter 21: 剑", follow(old, older(1..20) + (21f to "Chapter 21: 剑"))["C.21 剑"])
        assertEquals(null, follow(old, older(1..20) + (21f to "Chapter 21: 梦"))["C.21 剑"])
    }

    @Test fun `the number and the words are read from how sites write them`() {
        fun read(name: String, number: Float = -1f) = readChapterTitle(name, number).let { Triple(it.volume, it.number, it.text) }
        assertEquals(Triple(null, 12f, "the storm"), read("C.12 The Storm"))
        assertEquals(Triple(null, 12f, "the storm"), read("Chapter 12: The Storm"))
        assertEquals(Triple(null, 12.5f, "side story"), read("Ch. 12.5 - Side story"))
        assertEquals(Triple(null, 1234f, "the end"), read("Chapter 1,234: The end"))
        assertEquals(Triple(2f, 5f, "dawn"), read("Vol.2 Ch.5: Dawn"))
        assertEquals(Triple(null, 5f, "dawn"), read("5. Dawn", 5f))
        assertEquals(Triple(null, 5f, "黎明"), read("第5章 黎明", 5f))
        // A number that is not the chapter's is a part of the title.
        assertEquals(Triple(null, null, "100 days later"), read("100 Days Later", 7f))
        assertEquals(Triple(null, null, "cat 9 lives"), read("Cat 9 Lives", 3f))
    }

    // ---- What is refused ----

    private fun plan(saved: List<ChapterEntity>, fetched: List<Chapter>) = planChapterRefresh(1L, saved, fetched)
    private val read: (ChapterEntity) -> ChapterEntity = { it.copy(read = it.id <= 50) }

    @Test fun `a list that was cut off is refused`() {
        val saved = LongNovel.august().saved(read)
        val list = LongNovel.august()
        assertEquals(ISSUE_NO_CHAPTERS, plan(saved, emptyList()).refusal)
        assertEquals(ISSUE_CHAPTER_LIST_CHANGED, plan(saved, list.take(1_000)).refusal)
        // The newest page only, and at new addresses.
        assertEquals(ISSUE_CHAPTER_LIST_CHANGED, plan(saved, LongNovel.december().takeLast(50)).refusal)
        assertEquals(ISSUE_CHAPTER_LIST_CHANGED, plan(saved, LongNovel.december().take(1_000)).refusal)
        // One page served again and again is not a long list.
        val pages = (1..40).flatMap { list.take(100) }
        assertEquals(ISSUE_CHAPTER_LIST_CHANGED, plan(saved, pages).refusal)
        assertEquals(null, plan(saved, list.dropLast(20)).refusal)
    }

    @Test fun `another novel at the same address is refused while the reader has something here`() {
        val other = (1..3_300).map { Chapter(url = "/other/$it", name = "Chapter $it: ${it * 7919 % 1009} tales of ${LongNovel.title(it + 900)}", chapterNumber = it.toFloat()) }
        val saved = LongNovel.august().saved(read)
        assertEquals(ISSUE_CHAPTERS_UNRECOGNISED, plan(saved, other).refusal)
        assertEquals(0, plan(saved, other).merge.matchedByNumber)
        // Downloads alone are worth keeping too, and so is what waits for its download.
        for (status in listOf(ChapterDownloadStatus.DOWNLOADED, ChapterDownloadStatus.QUEUED)) {
            val downloaded = LongNovel.august().saved { it.copy(downloadStatus = if (it.id <= 50) status.ordinal else 0) }
            assertEquals(ISSUE_CHAPTERS_UNRECOGNISED, plan(downloaded, other).refusal)
        }
        // With nothing read, begun or downloaded, there is nothing to protect.
        assertEquals(null, plan(LongNovel.august().saved(), other).refusal)
    }

    @Test fun `the list in another language is refused while the reader has something here`() {
        val words = listOf("faro", "puerto", "juramento", "jardín", "espejo", "corona", "puente")
        val spanish = (1..3_300).map {
            Chapter(url = "/es/$it", name = "Capítulo $it: El ${words[it % 7]} ${it.toString().map { d -> words[d.digitToInt() % 7] }.joinToString(" ")}", chapterNumber = it.toFloat())
        }
        val plan = plan(LongNovel.august().saved(read), spanish)
        assertEquals(0, plan.merge.matchedByNumber)
        assertEquals(ISSUE_CHAPTERS_UNRECOGNISED, plan.refusal)
    }

    @Test fun `a list that would take a good part of what the reader has is refused, however long it is`() {
        // 300 chapters are the same. The others have new addresses, and titles nobody can match.
        val saved = LongNovel.december(1_000)
        val fetched = saved.map { if (it.chapterNumber <= 300) it else it.copy(url = "/new" + it.url, name = "Part ${it.chapterNumber.toInt() * 37}") }
        fun refusal(read: Int) = plan(saved.saved { it.copy(read = it.id <= read) }, fetched).refusal
        assertEquals(null, refusal(300))
        assertEquals(null, refusal(320))
        assertEquals(ISSUE_CHAPTERS_UNRECOGNISED, refusal(400))
        assertEquals(ISSUE_CHAPTERS_UNRECOGNISED, refusal(1_000))
    }

    // ---- What moves with a chapter ----

    @Test fun `an address moves only when it names one chapter, and names none any more`() {
        val old = listOf("/a" to "Chapter 1: One", "/b" to "Chapter 2: Two", "#" to "Chapter 3: Three", "#" to "Chapter 4: Four")
            .mapIndexed { i, (url, name) -> Chapter(url = url, name = name, chapterNumber = i + 1f) }
        val new = old.mapIndexed { i, c -> c.copy(url = if (i == 0) "/a" else "/new/$i") }
        val saved = old.saved()
        assertEquals(mapOf("/b" to "/new/1"), plan(saved, new).reconcile.moves)
        // Locked chapters that all get one address.
        val hidden = new.map { if (it.url == "/a") it else it.copy(url = "/login") }
        assertEquals(emptyMap<String, String>(), plan(saved, hidden).reconcile.moves)
        // "/b" is another chapter's address now.
        val taken = new + Chapter(url = "/b", name = "Chapter 5: Five", chapterNumber = 5f)
        assertEquals(emptyMap<String, String>(), plan(saved, taken).reconcile.moves)
    }

    // ---- Speed ----

    @Test(timeout = 20_000) fun `a list of 5000 is matched at once`() {
        val saved = LongNovel.december(5_000).map { it.copy(url = "/old" + it.url, name = it.name.replace("Chapter ", "C.")) }.saved(read)
        val fetched = LongNovel.december(5_200)
        plan(saved, fetched)
        val start = System.nanoTime()
        val plan = plan(saved, fetched)
        val took = (System.nanoTime() - start) / 1_000_000
        assertEquals(0, plan.reconcile.deleteIds.size)
        assertTrue("Took $took ms", took < 2_000)
    }
}
