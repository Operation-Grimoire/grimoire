package io.grimoire.app.ui.screen.browse

import io.grimoire.app.data.local.entity.ChapterEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterProjectionTest {

    private fun chapter(
        id: Long,
        name: String = "Chapter $id",
        number: Float = id.toFloat(),
        uploadDate: Long = id * 1000L,
    ) = ChapterEntity(
        id = id,
        novelId = 1L,
        url = "https://example.test/$id",
        name = name,
        chapterNumber = number,
        uploadDate = uploadDate,
    )

    @Test
    fun `NUMBER_ASC returns input order untouched`() {
        val input = listOf(chapter(1), chapter(2), chapter(3))
        val out = projectChapters(input, ChapterSort.NUMBER_ASC, "")
        assertEquals(listOf(1L, 2L, 3L), out.map { it.id })
    }

    @Test
    fun `NUMBER_DESC reverses input order`() {
        val input = listOf(chapter(1), chapter(2), chapter(3))
        val out = projectChapters(input, ChapterSort.NUMBER_DESC, "")
        assertEquals(listOf(3L, 2L, 1L), out.map { it.id })
    }

    @Test
    fun `DATE_ASC sorts by uploadDate ascending`() {
        val input = listOf(
            chapter(1, uploadDate = 300L),
            chapter(2, uploadDate = 100L),
            chapter(3, uploadDate = 200L),
        )
        val out = projectChapters(input, ChapterSort.DATE_ASC, "")
        assertEquals(listOf(2L, 3L, 1L), out.map { it.id })
    }

    @Test
    fun `DATE_DESC sorts by uploadDate descending`() {
        val input = listOf(
            chapter(1, uploadDate = 300L),
            chapter(2, uploadDate = 100L),
            chapter(3, uploadDate = 200L),
        )
        val out = projectChapters(input, ChapterSort.DATE_DESC, "")
        assertEquals(listOf(1L, 3L, 2L), out.map { it.id })
    }

    @Test
    fun `empty query returns full sorted list`() {
        val input = listOf(chapter(1, "First"), chapter(2, "Second"))
        val out = projectChapters(input, ChapterSort.NUMBER_ASC, "")
        assertEquals(2, out.size)
    }

    @Test
    fun `whitespace-only query is treated as empty`() {
        val input = listOf(chapter(1, "First"), chapter(2, "Second"))
        val out = projectChapters(input, ChapterSort.NUMBER_ASC, "   ")
        assertEquals(2, out.size)
    }

    @Test
    fun `query filters chapter names case-insensitively`() {
        val input = listOf(
            chapter(1, "Prologue"),
            chapter(2, "Chapter One: The Beginning"),
            chapter(3, "The End"),
        )
        val out = projectChapters(input, ChapterSort.NUMBER_ASC, "the")
        assertEquals(listOf(2L, 3L), out.map { it.id })
    }

    @Test
    fun `query is applied after sort`() {
        val input = listOf(
            chapter(1, "Alpha", uploadDate = 300L),
            chapter(2, "Beta", uploadDate = 100L),
            chapter(3, "Alpha 2", uploadDate = 200L),
        )
        val out = projectChapters(input, ChapterSort.DATE_ASC, "alpha")
        // DATE_ASC sort: [Beta(100), Alpha 2(200), Alpha(300)]
        // Filter "alpha" keeps Alpha 2 then Alpha (case-insensitive contains)
        assertEquals(listOf(3L, 1L), out.map { it.id })
    }

    @Test
    fun `query with no matches returns empty list`() {
        val input = listOf(chapter(1, "Foo"), chapter(2, "Bar"))
        val out = projectChapters(input, ChapterSort.NUMBER_ASC, "xyz")
        assertTrue(out.isEmpty())
    }

    @Test
    fun `empty chapter list returns empty`() {
        val out = projectChapters(emptyList(), ChapterSort.NUMBER_ASC, "anything")
        assertTrue(out.isEmpty())
    }

    @Test
    fun `jump matches the chapter number before any name`() {
        // Newest first: "Chapter 195" comes before chapter 5.
        val chapters = listOf(chapter(195), chapter(15), chapter(5), chapter(1))
        assertEquals(2, findJumpIndex(chapters, 5))
    }

    @Test
    fun `jump falls back to a name that mentions the whole number`() {
        val unnumbered = listOf(
            chapter(1, name = "Chapter 195", number = -1f),
            chapter(2, name = "Volume 2 Chapter 5: Storm", number = -1f),
        )
        assertEquals(1, findJumpIndex(unnumbered, 5))
        assertEquals(-1, findJumpIndex(unnumbered, 19))
    }

    @Test
    fun `jump accepts a part of the chapter when the whole one is missing`() {
        assertEquals(1, findJumpIndex(listOf(chapter(1), chapter(2, number = 5.5f)), 5))
        assertEquals(-1, findJumpIndex(emptyList(), 5))
    }

    @Test
    fun `read progress leaves out locked chapters unless asked`() {
        val chapters = listOf(
            chapter(1).copy(read = true),
            chapter(2),
            chapter(3).copy(locked = true),
            chapter(4).copy(locked = true, read = true),
        )
        assertEquals(2 to 3, readProgress(chapters, includeLocked = false))
        assertEquals(2 to 4, readProgress(chapters, includeLocked = true))
    }

    private fun items(
        hasNovel: Boolean = true,
        hasError: Boolean = false,
        extras: Boolean = false,
        chapterControls: Boolean = true,
    ) = detailItems(
        hasNovel = hasNovel,
        hasError = hasError,
        hasGenres = extras,
        hasDescription = extras,
        showBookLocker = extras,
        showEpubDownload = extras,
        showNovelUpdates = extras,
        showChapterControls = chapterControls,
        hasChaptersError = extras,
        showLockedBanner = extras,
        showSourceMissing = extras,
    )

    @Test
    fun `detail rows always include the action row and every optional row shown`() {
        assertEquals(listOf(DetailItem.HEADER, DetailItem.ACTIONS, DetailItem.CHAPTER_CONTROLS), items())
        assertEquals(DetailItem.entries - DetailItem.CHAPTERS_NOTE, items(hasError = true, extras = true))
    }

    @Test
    fun `an EPUB whose chapters are not known has no chapter heading`() {
        assertEquals(listOf(DetailItem.HEADER, DetailItem.ACTIONS), items(chapterControls = false))
        assertEquals(
            DetailItem.entries - DetailItem.CHAPTER_CONTROLS - DetailItem.CHAPTERS_NOTE,
            items(hasError = true, extras = true, chapterControls = false),
        )
    }

    @Test
    fun `without a novel only its error is shown`() {
        assertEquals(emptyList<DetailItem>(), items(hasNovel = false, extras = true))
        assertEquals(listOf(DetailItem.ERROR), items(hasNovel = false, hasError = true, extras = true))
    }
}
