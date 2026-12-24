package io.grimoire.app.ui.screen.reader

import io.grimoire.api.model.novel.*
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.reading.*
import io.grimoire.reading.anchor.*
import io.grimoire.reading.storage.ChapterStorageObservation
import io.grimoire.reading.storage.ChapterContentPresence
import io.grimoire.reading.storage.CheckpointCommand
import io.grimoire.reading.storage.CheckpointCommit
import io.grimoire.reading.storage.ReadingCheckpointDao
import io.grimoire.reading.storage.ReadingSession
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ReaderContentTest {
    private val key = ChapterKey(NovelKey(17, "/novel"), "/chapter")
    private val pages = listOf(NovelPage(99, PageContent.Text("")), NovelPage(99, PageContent.Text("   ")),
        NovelPage(99, PageContent.Text("Plain", "<b>Different</b>")), NovelPage(99, PageContent.Image("remote")),
        NovelPage(99, PageContent.Separator()), NovelPage(99, PageContent.Text("Last")))

    @Test fun savedProjectionMapsImagesAfterCanonicalCaptureAndKeepsLegacyAudioInput() {
        var lookups = 0
        val observation = ChapterStorageObservation(key, "scope", "generation", ChapterContentPresence.SAVED)
        val loaded = androidReaderContent(7, key, LoadedChapter(pages, ChapterOrigin.SAVED, "revision", observation)) {
            assertEquals(99, it.index); lookups++; "file:///cache"
        }
        assertEquals(1, lookups)
        assertSame(observation, loaded.storageObservation)
        assertEquals(observation.key, loaded.projection.document!!.key)
        assertEquals(pages, loaded.projection.originalPages)
        assertEquals(listOf(2, 3, 4, 5), loaded.projection.body.map { it.canonicalOrdinal })
        assertEquals(4, loaded.pages.size)
        assertEquals(PageContent.Image("file:///cache"), loaded.pages[1].content)
        val document = loaded.projection.document!!
        assertEquals(AnchorBlock.Image("remote"), document.blocks[3])
        assertEquals(CanonicalDocument.fromPages(key, pages).logicalRevision, document.logicalRevision)
        assertTrue(loaded.pages.all { it.index == 99 }) // Source indices remain available to existing audio/image consumers.
    }

    @Test fun sourceAndPreloadedAudioRetainUnfilteredPagesAndNeverUseSavedImageLookup() {
        for (origin in listOf(ChapterOrigin.SOURCE, ChapterOrigin.PRELOADED)) {
            val loaded = androidReaderContent(7, key, LoadedChapter(pages, origin)) { error("Saved-image lookup on $origin") }
            assertEquals(pages, loaded.pages)
            assertEquals(4, loaded.projection.body.size)
            assertEquals(PageContent.Image("remote"), loaded.projection.body[1].page.content)
        }
    }

    @Test fun captureKeepsRenderedLegacyFieldsSeparateFromCanonicalOrdinalAndReadHistory() {
        val loaded = androidReaderContent(7, key, LoadedChapter(pages, ChapterOrigin.SAVED))
        val position = captureReaderPosition(7, loaded, loaded.projection, 7, 0.4f, 1, 17)!!
        assertEquals(1, position.anchorIndex); assertEquals(17, position.anchorOffset)
        val block = position.contentAnchor!!.position as AnchorPosition.Block
        assertEquals(2, block.ordinal)
        assertEquals(AnchorPrecision.BLOCK_START, block.precision)
        val chapter = ChapterEntity(id = 7, novelId = 5, url = key.url, name = "Chapter", firstReadAt = 321, wordCount = 42)
        assertEquals(chapter.copy(readProgress = 0.4f, readAnchorItemIndex = 1, readAnchorItemOffset = 17), chapter.withReaderPosition(position))
        assertFalse(chapter.withReaderPosition(position).read)
    }

    /** The place in a book, its marks and its document all stand on the stored text. */
    @Test fun aPlainTextBookShowsWholeSentencesAndKeepsEveryPlace() = runBlocking {
        val lines = listOf(
            "It was a bright cold day in the middle of spring, and the clocks in\nthe old town were striking noon when the two travellers came over the\nlast hill and saw the river below them.",
            "They had walked for three days and nights along the edge of the well-\nknown road, and neither of them had spoken since the morning, not even\nto ask the way.",
        )
        val stored = lines.mapIndexed { index, text -> NovelPage(index, PageContent.Text(text)) }
        fun open(key: ChapterKey) = androidReaderContent(7, key, LoadedChapter(stored, ChapterOrigin.SAVED))
        val txt = ChapterKey(NovelKey(0, "txt:sha256:${"a".repeat(64)}"), "txt:sha256:${"a".repeat(64)}/1")
        val content = open(txt)

        val shown = content.projection.body.map(content::textOf)
        assertEquals(lines.map { it.replace("well-\n", "well-").replace('\n', ' ') }, shown)
        // A place counted in letters is the same in the file's lines and in the joined ones.
        fun letters(text: String) = text.count { !it.isWhitespace() }
        for ((before, after) in lines.zip(shown)) {
            assertEquals(letters(before), letters(after))
            assertEquals(letters(before.substringBefore("neither of them")), letters(after.substringBefore("neither of them")))
        }

        assertEquals(stored, content.projection.originalPages)
        assertEquals(stored, content.projection.body.map { it.page })
        assertEquals(CanonicalDocument.fromPages(txt, stored).logicalRevision, content.projection.document!!.logicalRevision)
        val nothingSaved = object : ReadingCheckpointDao {
            override suspend fun register(observation: ChapterStorageObservation, document: CanonicalDocument): ReadingSession? = null
            override suspend fun commit(command: CheckpointCommand): CheckpointCommit = error("Nothing to save")
            override suspend fun read(key: ChapterKey): ReadingAnchor? = null
        }
        val reopened = prepareReaderCheckpoint(content, ReaderCheckpoints(nothingSaved), legacy = null)
        assertEquals(shown, reopened.projection.body.map(reopened::textOf))

        // Books keyed before the file's hash was the key, and nothing but plain text.
        assertEquals(shown, open(ChapterKey(NovelKey(0, "txt:5f1c"), "/1")).let { it.projection.body.map(it::textOf) })
        for (other in listOf(NovelKey(0, "epub:sha256:${"a".repeat(64)}"), NovelKey(17, "txt:novel"))) {
            assertEquals(lines, open(ChapterKey(other, "/1")).let { it.projection.body.map(it::textOf) })
        }
    }

    @Test fun staleSameChapterReloadAndOtherChapterCallbacksAreRejected() {
        val old = androidReaderContent(7, key, LoadedChapter(pages, ChapterOrigin.SAVED))
        val fresh = androidReaderContent(7, key, LoadedChapter(pages, ChapterOrigin.SAVED))
        assertNotEquals(old.loadKey, fresh.loadKey)
        assertEquals(old.projection.document!!.logicalRevision, fresh.projection.document!!.logicalRevision)
        assertNull(captureReaderPosition(7, fresh, old.projection, 7, 0.4f, 1, 17))
        assertNull(captureReaderPosition(8, fresh, fresh.projection, 7, 0.4f, 1, 17))
        assertNull(captureReaderPosition(7, null, fresh.projection, 7, 0.4f, 1, 17))
        assertNull(captureReaderPosition(7, fresh, fresh.projection, 7, 0.4f, 99, 17))
        assertNull(captureReaderPosition(7, fresh, fresh.projection, 7, 0.4f, 1, -1))
        assertNotNull(captureReaderPosition(7, fresh, fresh.projection, 7, 0.4f, 1, 17))
    }

    @Test fun keylessLegacyCaptureAndHtmlDisagreementDoNotInventPortableTextOffsets() {
        val keyless = androidReaderContent(7, null, LoadedChapter(pages, ChapterOrigin.SAVED))
        val legacy = captureReaderPosition(7, keyless, keyless.projection, 7, 0.4f, 1, 17)!!
        assertNull(legacy.contentAnchor)
        assertEquals(1, legacy.anchorIndex)
        val known = androidReaderContent(7, key, LoadedChapter(pages, ChapterOrigin.SAVED))
        val coarse = known.projection.capture(1, RenderedTextPosition("Different", 3))!!
        val block = coarse.position as AnchorPosition.Block
        assertEquals(AnchorPrecision.BLOCK_START, block.precision)
        assertEquals(0, block.textOffset)
    }

    @Test fun syncedProgressViewportMapsFractionToRenderedItemIndex() {
        assertNull(syncedProgressViewport(0f, 100))
        assertNull(syncedProgressViewport(-0.2f, 100))
        assertNull(syncedProgressViewport(Float.NaN, 100))
        assertNull(syncedProgressViewport(0.5f, 1))
        assertEquals(ReaderViewport(50, 0, end = false), syncedProgressViewport(0.5f, 101))
        assertEquals(ReaderViewport(65, 0, end = false), syncedProgressViewport(0.65f, 101))
        assertEquals(ReaderViewport(100, 0, end = true), syncedProgressViewport(1f, 101))
        assertEquals(ReaderViewport(100, 0, end = true), syncedProgressViewport(1.5f, 101))
    }

    @Test fun prepareReaderCheckpointRestoresSyncedProgressOnlyWhenNoLocalCheckpointOrLegacyAnchorExists() = runBlocking {
        var storedAnchor: ReadingAnchor? = null
        val dao = object : ReadingCheckpointDao {
            override suspend fun register(observation: ChapterStorageObservation, document: CanonicalDocument): ReadingSession? =
                ReadingSession("s1", observation, document, storedAnchor)
            override suspend fun commit(command: CheckpointCommand): CheckpointCommit =
                CheckpointCommit.Committed(command.anchor, command.sequence, false)
            override suspend fun read(key: ChapterKey): ReadingAnchor? = storedAnchor
        }
        val checkpoints = ReaderCheckpoints(dao)
        val loaded = androidReaderContent(7, key, LoadedChapter(pages, ChapterOrigin.SOURCE))
        // projection has 6 items: title(0), 4 body items(1..4), end(5).

        // 1. No checkpoint, no legacy anchor, synced readProgress = 0.6f -> index 3, no LEGACY banner.
        val fromSync = prepareReaderCheckpoint(loaded, checkpoints, legacy = null, readProgress = 0.6f)
        assertNull(fromSync.checkpoint!!.restore.notice)
        assertEquals(ReaderViewport(3, 0, end = false), fromSync.restoreViewport())

        // 2. Legacy anchor present -> legacy anchor wins with LEGACY notice, syncedViewport is null.
        val fromLegacy = prepareReaderCheckpoint(loaded, checkpoints, legacy = LegacyReaderViewport(2, 17), readProgress = 0.6f)
        assertEquals(CheckpointNotice.LEGACY, fromLegacy.checkpoint!!.restore.notice)
        assertNull(fromLegacy.syncedViewport)
        assertEquals(ReaderViewport(2, 17), fromLegacy.restoreViewport())

        // 3. Portable checkpoint present -> portable anchor wins over synced readProgress.
        storedAnchor = loaded.projection.capture(1)!!
        val fromAnchor = prepareReaderCheckpoint(loaded, checkpoints, legacy = null, readProgress = 0.8f)
        assertNull(fromAnchor.syncedViewport)
        assertEquals(ReaderViewport(1, 0, end = false), fromAnchor.restoreViewport())

        // 4. Empty chapter body -> EMPTY notice, syncedViewport is null.
        storedAnchor = null
        val emptyLoaded = androidReaderContent(7, key, LoadedChapter(emptyList(), ChapterOrigin.SOURCE))
        val fromEmpty = prepareReaderCheckpoint(emptyLoaded, checkpoints, legacy = null, readProgress = 0.6f)
        assertEquals(CheckpointNotice.EMPTY, fromEmpty.checkpoint!!.restore.notice)
        assertNull(fromEmpty.syncedViewport)
    }
}
