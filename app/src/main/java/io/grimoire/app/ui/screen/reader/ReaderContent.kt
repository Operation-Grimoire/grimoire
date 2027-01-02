package io.grimoire.app.ui.screen.reader

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.app.data.txt.WrappedLines
import io.grimoire.app.data.txt.isPlainText
import io.grimoire.app.util.imageUrl
import io.grimoire.app.util.isReaderItem
import io.grimoire.app.util.isSeparator
import io.grimoire.app.util.readableText
import io.grimoire.app.util.text
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.ChapterOrigin
import io.grimoire.reading.LoadedChapter
import io.grimoire.reading.anchor.ProjectedPage
import io.grimoire.reading.anchor.ReadingProjection
import io.grimoire.reading.anchor.ReaderCheckpointLoad
import io.grimoire.reading.anchor.ReaderCheckpoints
import io.grimoire.reading.anchor.LegacyReaderViewport
import io.grimoire.reading.place.effectivePlace
import io.grimoire.reading.place.startsOver
import io.grimoire.reading.storage.ChapterStorageObservation
import java.util.Collections
import java.util.UUID

/** Atomically published load. Audio keeps its previous input; the screen uses the mapped body. */
internal class ReaderContent(
    val chapterId: Long, val projection: ReadingProjection, val pages: List<NovelPage>,
    storageObservation: ChapterStorageObservation? = null,
    checkpoint: ReaderCheckpointLoad? = null,
    val loaded: LoadedChapter? = null,
    val opening: PageTarget? = null,
    /** By canonical ordinal, the text of pages that read better than they are stored. See [WrappedLines]. */
    private val readable: Map<Int, String> = emptyMap(),
    private val suppressRestoreNotice: Boolean = false,
) {
    var storageObservation = storageObservation
        private set
    var checkpoint = checkpoint
        private set

    // Stable lazy-item identity for this load; not a measured-layout or persistence/session token.
    val loadKey: String = UUID.randomUUID().toString()

    /** The text at the top of the page as last seen, for a page that is laid out again: turned, or in another font size. */
    var shown: PageTarget? = null

    /** True when the chapter holds at least one non-blank text paragraph or image to display. */
    val hasShownContent: Boolean
        get() = projection.body.any { !it.page.isSeparator }

    /** Plain text for display, including paragraphs supplied only as HTML. */
    fun textOf(page: ProjectedPage): String = readable[page.canonicalOrdinal] ?: page.page.text

    fun prepared(checkpoint: ReaderCheckpointLoad, opening: PageTarget?, suppressRestoreNotice: Boolean = false) =
        ReaderContent(chapterId, projection, pages, storageObservation, checkpoint, loaded, opening, readable, suppressRestoreNotice)

    /** Attach a writer to the same page after Incognito without moving its viewport. */
    fun resumeRecording(observation: ChapterStorageObservation, load: ReaderCheckpointLoad) {
        storageObservation = observation
        checkpoint = load
    }

    fun target(): PageTarget = shown ?: opening ?: PageTarget(0)

    /** What to say about the place. One that this device lost does not matter when the chapter opens at its synced place. */
    fun notice(): ReaderPositionMessage? = if (suppressRestoreNotice) null else checkpoint?.restore?.let { restore ->
        restore.notice?.let(::readerPositionMessage)?.takeUnless {
            it == ReaderPositionMessage.LOST && opening != null && opening.index != restore.viewport.index
        }
    }
}

/** Production preparation, also exercised with real Room in instrumentation. No restore callback writes. */
internal suspend fun prepareReaderCheckpoint(
    content: ReaderContent,
    checkpoints: ReaderCheckpoints,
    legacy: LegacyReaderViewport?,
    readProgress: Float = 0f,
    read: Boolean = true,
    resetToStart: Boolean = startsOver(readProgress.toDouble()),
    readOnly: Boolean = false,
): ReaderContent {
    val place = effectivePlace(read, readProgress.toDouble())
    val load = checkpoints.open(content.projection, content.storageObservation.takeUnless { readOnly }, if (resetToStart) null else legacy)
    if (resetToStart) {
        return content.prepared(load, PageTarget(0), suppressRestoreNotice = true)
    }
    // A place without a legacy position came from another device or from read-aloud, after whatever is kept here.
    val own = load.restore.viewport.takeIf { legacy != null || load.restore.logical != null && place <= 0.0 }
    val opening = if (content.projection.body.isEmpty()) null else ReaderPage.opening(content.projection, own, place)
    return content.prepared(load, opening)
}

internal fun androidReaderContent(
    chapterId: Long, key: ChapterKey?, loaded: LoadedChapter, textOnly: Boolean = false,
    localImage: (NovelPage) -> String? = { null },
): ReaderContent {
    // After Incognito, compare the full saved copy even when only its text can be shown.
    val original = loaded.pages.toList()
    val raw = if (textOnly) original.filter { it.imageUrl == null } else original
    val readable = mutableMapOf<Int, String>()
    val mapped = raw.mapIndexedNotNull { ordinal, page ->
        val prose = page.readableText()
        if (!page.isReaderItem(prose)) return@mapIndexedNotNull null
        if (prose != page.text) readable[ordinal] = prose
        val rendered = if (loaded.origin == ChapterOrigin.SAVED && page.imageUrl != null) {
            localImage(page)?.let { page.copy(content = PageContent.Image(it)) } ?: page
        } else page
        ProjectedPage(ordinal, rendered)
    }
    if (key?.novel?.isPlainText() == true) {
        val stored = raw.map { it.text }
        WrappedLines.rejoin(stored).forEachIndexed { ordinal, text -> if (text != stored[ordinal]) readable[ordinal] = text }
    }
    val projection = ReadingProjection.create(key, raw, mapped, leadingStart = true, trailingEnd = !textOnly)
    val legacyPages = if (loaded.origin == ChapterOrigin.SAVED) mapped.map { it.page } else raw
    return ReaderContent(chapterId, projection, Collections.unmodifiableList(legacyPages), loaded.storageObservation,
        loaded = loaded.copy(pages = Collections.unmodifiableList(original)), readable = readable)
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
