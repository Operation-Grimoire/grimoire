package io.grimoire.app.data.tts

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.ChapterOrigin
import io.grimoire.reading.LoadedChapter
import io.grimoire.reading.NovelKey
import io.grimoire.reading.storage.ChapterContentPresence
import io.grimoire.reading.storage.ChapterStorageObservation
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class TtsChapterContentTest {
    @Test fun playbackBelongsToTheBookEvenWhenTheSourceIsUnavailable() {
        val here = ChapterEntity(novelId = 1, url = "/chapter", name = "Chapter")
        val other = here.copy(novelId = 2)
        val player = content.nowPlaying
        assertEquals(true, player.matches("source", here))
        assertEquals(false, player.matches("source", other))
        assertEquals(false, player.matches("other-source", here))
        assertEquals(false, player.matches("source", here.copy(url = "/another")))
        assertEquals(true, player.copy(pkg = "").matches("", here))
        assertEquals(false, player.copy(pkg = "").matches("", other))
        for (state in TtsPlaybackState.entries) {
            val active = state in listOf(TtsPlaybackState.LOADING, TtsPlaybackState.PLAYING, TtsPlaybackState.PAUSED)
            assertEquals(active, player.activeFor("source", here, state))
            assertEquals(false, player.activeFor("source", other, state))
            assertEquals(false, player.activeFor("source", null, state))
        }
    }

    private val content = TtsChapterContent(TtsNowPlaying("source", 1, "Book", "/chapter", "Chapter"),
        LoadedChapter(emptyList(), ChapterOrigin.SOURCE))

    @Test fun aSharedAddressCannotSelectAChapterForPlayback() {
        val first = ChapterEntity(id = 1, novelId = 1, url = "/chapter", name = "One")
        val second = first.copy(id = 2, name = "Two")
        assertEquals(-1, content.readerChapterIndex("source", listOf(first, second)))
        assertEquals(0, content.readerChapterIndex("source", listOf(first, second.copy(novelId = 2))))
    }

    @Test fun followingReaderFindsTheLoadedChapter() {
        val chapters = listOf(ChapterEntity(novelId = 1, url = "/previous", name = "Previous"),
            ChapterEntity(novelId = 1, url = "/chapter", name = "Chapter"))
        assertEquals(1, content.readerChapterIndex("source", chapters))
    }

    @Test fun aLineTheFileBrokeInASentenceIsNoPause() {
        val lines = "It was a bright cold day in the middle of spring, and the clocks in\nthe old town were striking noon when the two travellers came over the\n" +
            "last hill and saw the river below them, wide and slow, and neither of\nthem had spoken since the morning, not even to ask for the way to the\ninn."
        val pages = listOf(NovelPage(4, PageContent.Text(lines)), NovelPage(5, PageContent.Text("\"Come.\"")))
        fun input(novel: NovelKey) = TtsChapterInput.fromLoaded(LoadedChapter(pages, ChapterOrigin.SAVED,
            storageObservation = ChapterStorageObservation(ChapterKey(novel, "/1"), "scope", "generation", ChapterContentPresence.SAVED)))
        val book = input(NovelKey(0, "txt:sha256:${"a".repeat(64)}"))
        assertEquals(listOf(Utterance(4, lines.replace('\n', ' '), 0), Utterance(5, "\"Come.\"", 1)),
            TtsTextChunker.chunk(book.spokenPages, Locale.ENGLISH))
        assertEquals(pages, book.pages)
        assertEquals(pages, input(NovelKey(17, "/novel")).spokenPages)
    }

    @Test fun aReplacementAtTheSameAddressCannotTakeOverPlayback() {
        val chapter = ChapterEntity(id = 3, novelId = 1, url = "/chapter", name = "Chapter")
        val player = content.copy(nowPlaying = content.nowPlaying.copy(chapterId = chapter.id))
        assertEquals(0, player.readerChapterIndex("source", listOf(chapter)))
        assertEquals(-1, player.readerChapterIndex("source", listOf(chapter.copy(id = 4))))
        assertEquals(-1, player.readerChapterIndex("source", listOf(chapter, chapter.copy(id = 4))))
    }

    @Test fun identicalUrlsCannotShareContentAcrossSourcesOrNovels() {
        val chapter = ChapterEntity(novelId = 1, url = "/chapter", name = "Chapter")
        assertEquals(-1, content.readerChapterIndex("other-source", listOf(chapter)))
        assertEquals(-1, content.readerChapterIndex("source", listOf(chapter.copy(novelId = 2))))
        assertEquals(-1, content.readerChapterIndex("source", listOf(chapter.copy(url = "/other"))))
    }
}
