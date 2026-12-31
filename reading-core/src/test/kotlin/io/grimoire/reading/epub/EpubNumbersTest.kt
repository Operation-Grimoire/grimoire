package io.grimoire.reading.epub

import io.grimoire.reading.epub.NumberingApp.COMPUTER
import io.grimoire.reading.epub.NumberingApp.PHONE
import io.grimoire.reading.sync.SyncIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EpubNumbersTest {
    @get:Rule val folder = TemporaryFolder()

    /** The phone numbered cover, title, part, a, b, plate; the computer only title, a, b. */
    private val parts by lazy { numbers("cover, title page and part pages") }

    private fun numbers(name: String, start: String = "epub:sha256:${"0".repeat(64)}/"): EpubNumbers {
        val file = EpubTestBook.all().single { it.name == name }.write(folder.newFile())
        val chapters = HashMap<String, String>()
        EpubArchive(file).use { EpubBook(it).chapters { chapter -> chapters[chapter.file] = start + chapter.href } }
        return EpubNumbers.of(file, chapters)
    }

    /** Lists made by hand: each number is its title and its chapter. */
    private fun numbers(phone: List<Pair<String, String?>>?, computer: List<Pair<String, String?>>?): EpubNumbers {
        fun list(app: String, numbers: List<Pair<String, String?>>?, chapters: List<String>) = """{"app":"$app","numbers":""" +
            (numbers?.joinToString(",", "[", "]") { (title, chapter) ->
                """{"titles":["$title"]${chapter?.let { ""","chapter":${chapters.indexOf(it)}""" }.orEmpty()}}"""
            } ?: "null") + "}"
        val chapters = (phone.orEmpty() + computer.orEmpty()).mapNotNull { it.second }.distinct()
        return EpubNumbers.decode(
            """{"version":1,"start":"","chapters":${chapters.joinToString(",", "[", "]") { "\"$it\"" }},"lists":[${list("phone", phone, chapters)},${list("computer", computer, chapters)}]}""",
        )!!
    }

    private fun EpubNumbers.place(number: Int, title: String?, writer: NumberingApp? = null) = chapterAt(number, title, writer)?.substringAfterLast('/')

    @Test fun `a title tells which app numbered it`() {
        assertEquals("a.xhtml", parts.place(3, "Chapter 1"))
        assertEquals("a.xhtml", parts.place(1, "Chapter 1"))
        assertEquals("b.xhtml", parts.place(2, "Chapter 2"))
        assertEquals("part.xhtml", parts.place(2, " Volume I "))
        assertNull(parts.place(5, "Chapter 2"))
        assertNull(parts.place(-1, "Cover"))
    }

    @Test fun `without a title both lists have to agree`() {
        assertNull(parts.chapterAt(1, null))
        assertEquals("title.xhtml", parts.place(1, null, PHONE))
        assertEquals("a.xhtml", parts.place(1, null, COMPUTER))
        assertNull(parts.chapterAt(4, null))
        assertEquals("a", numbers(listOf("x" to "a"), listOf("y" to "a")).chapterAt(0, " "))
    }

    @Test fun `chapters with one title need to know who wrote the record`() {
        val same = numbers(listOf("Emma" to "a", "Emma" to "b", "Emma" to "c"), listOf("Emma" to "b", "Emma" to "c"))
        assertNull(same.chapterAt(1, "Emma"))
        assertEquals("b", same.chapterAt(1, "Emma", PHONE))
        assertEquals("c", same.chapterAt(1, "Emma", COMPUTER))
        assertEquals("c", same.chapterAt(2, "Emma"))
        assertNull(same.chapterAt(2, "Emma", COMPUTER))
        assertNull("a title of another edition", same.chapterAt(1, "Harriet", PHONE))
        assertTrue(same.isDoubtful(PHONE, 1))
        assertFalse(same.isDoubtful(PHONE, 2))
        assertTrue("not one of this list", same.isDoubtful(COMPUTER, 2))
        assertFalse(parts.isDoubtful(PHONE, 1))
    }

    @Test fun `an app that did not take the file may have numbered another one`() {
        val alone = numbers(listOf("Emma" to "a", "Emma" to "b", "The End" to "c"), null)
        assertNull(alone.chapterAt(1, "Emma"))
        assertEquals("b", alone.chapterAt(1, "Emma", PHONE))
        assertEquals("c", alone.chapterAt(2, "The End"))
        assertNull(alone.chapterAt(1, "The End"))
        assertNull(alone.chapterAt(7, "The End"))
        assertNull(alone.chapterAt(2, null))
        assertNull(alone.chapterAt(2, "The End", COMPUTER))
        assertTrue(alone.isDoubtful(PHONE, 1))
        assertFalse(alone.isDoubtful(PHONE, 2))
    }

    @Test fun `a page that is no chapter now has no address`() {
        val book = numbers("empty and missing items")
        assertNull(book.chapterAt(1, "Chapter 3"))
        assertEquals("a.xhtml", book.place(2, "Dawn"))
        assertEquals("the same document twice", book.chapterAt(0, "Dawn"), book.chapterAt(2, "Dawn"))
    }

    @Test fun `the saved form gives the same back`() {
        for (book in EpubTestBook.all().filter { it.chapters != null }) {
            val numbers = numbers(book.name)
            val again = checkNotNull(EpubNumbers.decode(numbers.encode()))
            for (app in NumberingApp.entries) assertEquals(book.name, numbers.of(app), again.of(app))
            assertEquals(numbers.encode(), again.encode())
        }
        assertEquals("epub:sha256:${"0".repeat(64)}/OEBPS/plate.xhtml", EpubNumbers.decode(parts.encode())!!.chapterAt(5, "Plate"))
        for (text in listOf("", "[]", "{}", """{"version":2}""", parts.encode().replace("\"chapter\":5", "\"chapter\":50"), parts.encode().replace("phone", "watch")))
            assertNull(text, EpubNumbers.decode(text))
    }

    @Test fun `after another edition a number means a chapter only when both editions agree`() {
        val first = numbers(listOf("One" to "a1", "Two" to "a2", "Gone" to "a3"), listOf("One" to "a1", "Two" to "a2", "Gone" to "a3"))
        val second = numbers(listOf("One" to "b1", "Two" to "b1.5", "Three" to "b2"), listOf("One" to "b1", "Two" to "b1.5", "Three" to "b2"))
        val both = EpubNumbers.decode(first.followedBy(second) { mapOf("a1" to "b1", "a2" to "b2")[it] }.encode())!!
        assertEquals("b1", both.chapterAt(0, "One"))
        assertNull("another chapter in each edition", both.chapterAt(1, "Two", PHONE))
        assertEquals("b2", both.chapterAt(2, "Three"))
        assertNull(both.chapterAt(2, "Gone"))
        assertEquals("b1.5", both.of(PHONE)!![1].address)
    }

    @Test fun `an edition that comes back is not kept twice`() {
        val first = numbers(listOf("One" to "a1", "Gone" to "a2"), listOf("One" to "a1", "Gone" to "a2"))
        val second = numbers(listOf("One" to "b1"), null)
        val there = first.followedBy(second) { mapOf("a1" to "b1")[it] }
        val back = there.followedBy(first) { mapOf("b1" to "a1")[it] }
        assertEquals("a2", back.chapterAt(1, "Gone"))
        assertEquals(back.encode(), back.followedBy(second) { mapOf("a1" to "b1")[it] }.followedBy(first) { mapOf("b1" to "a1")[it] }.encode())
        val changed = numbers(listOf("One" to "c1", "Gone" to "c2"), null)
        assertNull("the same titles for other chapters", first.followedBy(changed) { mapOf("a1" to "c2")[it] }.chapterAt(0, "One", PHONE))
    }

    @Test fun `a sync id leads back to its number`() {
        val novel = "nvl_x"
        assertEquals(4, parts.numberOf(SyncIds.chapterId(novel, "https://b/1/4"), novel, "https://b/1"))
        assertNull(parts.numberOf(SyncIds.chapterId(novel, "https://b/1/6"), novel, "https://b/1"))
    }

    @Test fun `a backup says which app made it`() {
        assertEquals(COMPUTER, NumberingApp.ofBackup("desktop-1.0.0-alpha.31"))
        assertEquals(PHONE, NumberingApp.ofBackup("1.0.6-beta.425"))
        assertNull(NumberingApp.ofBackup(""))
    }
}
