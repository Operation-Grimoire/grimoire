package io.grimoire.app.data.tts

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.sharesAddressIn
import io.grimoire.app.data.txt.WrappedLines
import io.grimoire.app.data.txt.isPlainText
import io.grimoire.app.util.text
import io.grimoire.reading.LoadedChapter
import io.grimoire.reading.anchor.CanonicalDocument
import io.grimoire.reading.storage.ChapterStorageObservation

/** The pages sent to the engine and the authority captured when their original body loaded. */
data class TtsChapterInput(
    val loaded: LoadedChapter,
    val pages: List<NovelPage>,
    val document: CanonicalDocument?,
) {
    val observation: ChapterStorageObservation? get() = loaded.storageObservation

    /**
     * [pages] as they are read out: a line the file broke in the middle of a sentence is no pause.
     * It goes through the whole chapter, so the first use is not on the main thread.
     */
    val spokenPages: List<NovelPage> by lazy {
        if (loaded.storageObservation?.key?.novel?.isPlainText() != true) {
            pages
        } else {
            pages.zip(WrappedLines.rejoin(pages.map { it.text })) { page, text ->
                if (text == page.text) page else page.copy(content = PageContent.Text(text))
            }
        }
    }

    companion object {
        fun fromLoaded(loaded: LoadedChapter): TtsChapterInput {
            val pages = loaded.pages.toList()
            val observation = loaded.storageObservation
            return TtsChapterInput(loaded.copy(pages = pages), pages, observation?.let { CanonicalDocument.fromPages(it.key, pages) })
        }
    }
}

/** The active chapter's original pages, shared with a reader following playback. */
data class TtsChapterContent(
    val nowPlaying: TtsNowPlaying,
    val loaded: LoadedChapter,
) {
    internal fun readerChapterIndex(pkg: String, chapters: List<ChapterEntity>): Int =
        chapters.indexOfFirst { nowPlaying.matches(pkg, it) }
            .takeUnless { it >= 0 && chapters[it].sharesAddressIn(chapters) } ?: -1
}

/** A relative address can be the same in several books, even with no source installed. */
internal fun TtsNowPlaying.matches(pkg: String, chapter: ChapterEntity): Boolean =
    this.pkg == pkg && novelId == chapter.novelId && chapterUrl == chapter.url &&
        (chapterId == null || chapterId == chapter.id)

internal fun TtsNowPlaying?.activeFor(pkg: String, chapter: ChapterEntity?, state: TtsPlaybackState): Boolean =
    this != null && chapter != null && matches(pkg, chapter) &&
        state != TtsPlaybackState.IDLE && state != TtsPlaybackState.ERROR
