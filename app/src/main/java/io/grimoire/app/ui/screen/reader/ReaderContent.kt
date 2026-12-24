package io.grimoire.app.ui.screen.reader

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.app.data.txt.WrappedLines
import io.grimoire.app.data.txt.isPlainText
import io.grimoire.app.util.imageUrl
import io.grimoire.app.util.isSeparator
import io.grimoire.app.util.text
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.ChapterOrigin
import io.grimoire.reading.LoadedChapter
import io.grimoire.reading.anchor.ProjectedPage
import io.grimoire.reading.anchor.ReadingProjection
import io.grimoire.reading.anchor.ReaderCheckpointLoad
import io.grimoire.reading.anchor.ReaderCheckpoints
import io.grimoire.reading.anchor.LegacyReaderViewport
import io.grimoire.reading.anchor.ReaderViewport
import io.grimoire.reading.storage.ChapterStorageObservation
import java.util.Collections
import java.util.UUID
import kotlin.math.roundToInt

/** Atomically published load. Audio keeps its previous input; the screen uses the mapped body. */
internal class ReaderContent(
    val chapterId: Long, val projection: ReadingProjection, val pages: List<NovelPage>,
    val storageObservation: ChapterStorageObservation? = null,
    val checkpoint: ReaderCheckpointLoad? = null,
    val loaded: LoadedChapter? = null,
    val syncedViewport: ReaderViewport? = null,
    /** By canonical ordinal, the text of pages that read better than they are stored. See [WrappedLines]. */
    private val readable: Map<Int, String> = emptyMap(),
) {
    // Stable lazy-item identity for this load; not a measured-layout or persistence/session token.
    val loadKey: String = UUID.randomUUID().toString()

    fun restoreViewport(): ReaderViewport? = syncedViewport ?: checkpoint?.restore?.viewport

    /** What [page] shows as its text: the stored one, or that with only its white space changed. */
    fun textOf(page: ProjectedPage): String = readable[page.canonicalOrdinal] ?: page.page.text

    fun prepared(checkpoint: ReaderCheckpointLoad, syncedViewport: ReaderViewport?) =
        ReaderContent(chapterId, projection, pages, storageObservation, checkpoint, loaded, syncedViewport, readable)
}

/** Maps a synced fraction-only reading progress (`0 < readProgress <= 1`) to a viewport item index. */
internal fun syncedProgressViewport(readProgress: Float, itemCount: Int): ReaderViewport? {
    if (!readProgress.isFinite() || readProgress <= 0f || itemCount <= 1) return null
    val clamped = readProgress.coerceIn(0f, 1f)
    val index = (clamped * (itemCount - 1)).roundToInt().coerceIn(0, itemCount - 1)
    return ReaderViewport(index = index, offset = 0, end = clamped >= 1f)
}

/** Production preparation, also exercised with real Room in instrumentation. No restore callback writes. */
internal suspend fun prepareReaderCheckpoint(
    content: ReaderContent,
    checkpoints: ReaderCheckpoints,
    legacy: LegacyReaderViewport?,
    readProgress: Float = 0f,
): ReaderContent {
    val load = checkpoints.open(content.projection, content.storageObservation, legacy)
    val synced = if (legacy == null && load.restore.logical == null && load.restore.notice == null) {
        syncedProgressViewport(readProgress, content.projection.itemCount)
    } else null
    return content.prepared(load, synced)
}

internal fun androidReaderContent(
    chapterId: Long, key: ChapterKey?, loaded: LoadedChapter,
    localImage: (NovelPage) -> String? = { null },
): ReaderContent {
    val raw = loaded.pages.toList()
    val mapped = raw.mapIndexedNotNull { ordinal, page ->
        if (page.text.isBlank() && page.imageUrl == null && !page.isSeparator) return@mapIndexedNotNull null
        val rendered = if (loaded.origin == ChapterOrigin.SAVED && page.imageUrl != null) {
            localImage(page)?.let { page.copy(content = PageContent.Image(it)) } ?: page
        } else page
        ProjectedPage(ordinal, rendered)
    }
    val projection = ReadingProjection.create(key, raw, mapped, leadingStart = true, trailingEnd = true)
    val legacyPages = if (loaded.origin == ChapterOrigin.SAVED) mapped.map { it.page } else raw
    return ReaderContent(chapterId, projection, Collections.unmodifiableList(legacyPages), loaded.storageObservation,
        loaded = loaded.copy(pages = Collections.unmodifiableList(raw)), readable = readableText(key, raw))
}

private fun readableText(key: ChapterKey?, pages: List<NovelPage>): Map<Int, String> {
    if (key?.novel?.isPlainText() != true) return emptyMap()
    val stored = pages.map { it.text }
    return buildMap {
        WrappedLines.rejoin(stored).forEachIndexed { ordinal, text -> if (text != stored[ordinal]) put(ordinal, text) }
    }
}

/** Bind UI observations to the exact loaded projection, including reloads of the same chapter. */
internal fun captureReaderPosition(
    currentChapterId: Long?, content: ReaderContent?, observed: ReadingProjection,
    chapterId: Long, fraction: Float, index: Int, offset: Int,
): ReaderPosition? {
    if (!acceptsReaderProgress(currentChapterId, content?.chapterId, chapterId) || content?.projection !== observed) return null
    if (index !in 0 until observed.itemCount || offset < 0) return null
    return ReaderPosition(chapterId, fraction, index, offset, observed.capture(index), content.checkpoint)
}
