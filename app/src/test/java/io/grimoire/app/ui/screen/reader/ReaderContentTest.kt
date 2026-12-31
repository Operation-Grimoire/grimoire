package io.grimoire.app.ui.screen.reader

import io.grimoire.api.model.novel.*
import io.grimoire.app.data.download.fetchReadablePages
import io.grimoire.app.data.download.hasReadableContent
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.tts.SpokenPlace
import io.grimoire.reading.*
import io.grimoire.reading.anchor.*
import io.grimoire.reading.place.TextPlaces
import io.grimoire.reading.place.TopOfPage
import io.grimoire.reading.place.storedPlace
import io.grimoire.reading.state.*
import io.grimoire.reading.storage.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ReaderContentTest {
    @Test fun formattedProseAcceptedByTheDownloaderIsVisibleOffline() = runBlocking {
        val pages = fetchReadablePages(sleep = {}) {
            listOf(NovelPage(0, PageContent.Text("", "<b>The last line.</b>")))
        }
        val saved = decodeChapterContent(encodeChapterContent(pages))
        val content = androidReaderContent(7, key, LoadedChapter(saved, ChapterOrigin.SAVED))
        assertTrue(content.hasShownContent)
        assertEquals("The last line.", content.textOf(content.projection.body.single()))
        assertEquals(pages.single().content, content.projection.body.single().page.content)
    }

    @Test fun emptyMarkupIsNotProseAndRichTextDoesNotChangeTheStoredPlace() {
        val empty = NovelPage(10, PageContent.Text(" ", "<b> &nbsp;</b><br>"))
        assertFalse(hasReadableContent(listOf(empty)))
        val mixed = listOf(empty, NovelPage(11, PageContent.Text("First")),
            NovelPage(12, PageContent.Text("", "<i>One &amp; two</i>")), NovelPage(13, PageContent.Text("Last")))
        for (origin in ChapterOrigin.entries) {
            val loaded = androidReaderContent(7, key, LoadedChapter(mixed, origin))
            val projection = loaded.projection
            assertEquals(listOf(1, 2, 3), projection.body.map { it.canonicalOrdinal })
            assertEquals(listOf("First", "One & two", "Last"), projection.body.map(loaded::textOf))
            assertEquals(mixed, projection.originalPages)
            assertEquals(CanonicalDocument.fromPages(key, mixed).logicalRevision, projection.document!!.logicalRevision)
            assertEquals(PageTarget(3, top = TopOfPage.Text(3, 1)), ReaderPage(projection) { null }.target(6.0 / 9))
        }
    }

    private val key = ChapterKey(NovelKey(17, "/novel"), "/chapter")
    private val pages = listOf(NovelPage(99, PageContent.Text("")), NovelPage(99, PageContent.Text("   ")),
        NovelPage(99, PageContent.Text("Plain", "<b>Different</b>")), NovelPage(99, PageContent.Image("remote")),
        NovelPage(99, PageContent.Separator()), NovelPage(99, PageContent.Text("Last")))

    @Test fun textOnlyCopyKeepsTheOriginalForRecheckingAndCountsOnlyVisibleItems() {
        val content = androidReaderContent(7, key, LoadedChapter(pages, ChapterOrigin.SAVED), textOnly = true) {
            error("Images at a shared link do not belong to a known row")
        }
        assertEquals(pages, content.loaded!!.pages)
        assertTrue(content.pages.none { it.content is PageContent.Image })
        assertEquals(1 + content.pages.size, content.projection.itemCount)
    }

    @Test fun visualEvidenceStaysOnlyUntilTheReaderHasConsumedItAndWordCountsSucceed() = runBlocking {
        val observed = ChapterStorageObservation(key, "scope", "generation", ChapterContentPresence.SAVED)
        val content = androidReaderContent(7, key, LoadedChapter(pages, ChapterOrigin.SAVED, storageObservation = observed))
        val read = ReadingCompletionState(key, ReadStatus.READ, 10)
        val dao = object : ReadingStateDao {
            override suspend fun prepare(key: ChapterKey) =
                PreparedReadingState(ReadingStateBinding(key, "scope", "copy", 0), read.copy(status = ReadStatus.UNREAD, firstReadAt = null))
            override suspend fun register(binding: ReadingStateBinding, content: ChapterStorageObservation,
                document: CanonicalDocument, kind: ReadingStateWriterKind) = ReadingStateSession("writer", binding, content, document, kind)
            override suspend fun commit(command: ReadingStateCommand) = ReadingStateCommit.Committed(read, read, 1, false)
            override suspend fun read(key: ChapterKey) = read
            override suspend fun retire(session: ReadingStateSession) = true
        }
        var fail = true
        val facade = ReadingStateFacade(dao) { if (fail) error("Retry word count") }
        val writer = ReaderVisualWriter(dao, facade)
        writer.setTarget(content)
        writer.synchronize()
        val projection = content.projection
        val viewport = AndroidViewportV1.create(0, projection.itemCount - 1, projection.itemCount, 1f)!!
        val command = writer.capture(writer.authority(projection)!!, projection, viewport, AutomaticReadPolicy.AtEnd, 10)!!
        val queue = ReadingCompletionCommands(facade)
        val accepted = queue.acceptAutomatic(command)
        queue.deliverReaderCompletions { assertTrue(queue.isLatest(it.accepted)) }
        assertTrue(queue.hasPending())
        assertTrue(queue.isLatest(accepted))
        fail = false
        queue.deliverReaderCompletions {
            assertSame(accepted, it.accepted)
            assertTrue(queue.isLatest(accepted))
        }
        assertFalse(queue.hasPending())
        assertFalse("A finished chapter still holds its projection", queue.isLatest(accepted))
    }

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

    @Test fun whatThisDeviceKeptChoosesTheParagraphAndThePlaceTheLineInIt() = runBlocking {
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
        // Items: title (0), "Plain" (1, 5 letters), image (2, 500), separator (3), "Last" (4, 4 letters), end (5).
        val second = TopOfPage.Image(3, 495 / 500.0)
        suspend fun open(place: Float, legacy: LegacyReaderViewport? = null) = prepareReaderCheckpoint(loaded, checkpoints, legacy, place)

        // Only the place of another device.
        val fromSync = open(500 / 509f)
        assertNull(fromSync.notice())
        assertEquals(PageTarget(2, top = second), fromSync.opening)
        assertEquals(PageTarget(0), open(1f).opening)
        assertNull(open(0f).opening)

        // This device's own position is in another paragraph: that one counts, for the chapter's text may have changed.
        assertEquals(PageTarget(4, 17), open(500 / 509f, LegacyReaderViewport(4, 17)).opening)
        // In the same one, the place says where.
        assertEquals(PageTarget(2, top = second), open(500 / 509f, LegacyReaderViewport(2, 17)).opening)
        storedAnchor = loaded.projection.capture(4)!!
        assertEquals(PageTarget(4), open(500 / 509f, LegacyReaderViewport(4, 17)).opening)

        // Read aloud, or a place from elsewhere: it is newer than the kept position.
        assertEquals(PageTarget(2, top = second), open(500 / 509f).opening)
        assertEquals(PageTarget(4), open(0f).opening)

        storedAnchor = null
        val empty = prepareReaderCheckpoint(androidReaderContent(7, key, LoadedChapter(emptyList(), ChapterOrigin.SOURCE)), checkpoints, null, 0.6f)
        assertEquals(CheckpointNotice.EMPTY, empty.checkpoint!!.restore.notice)
        assertNull(empty.opening)
    }

    @Test fun aPrivatePageCanUseAnExistingAnchorWithoutRegisteringOrWritingAnything() = runBlocking {
        val key = ChapterKey(NovelKey(17, "/novel"), "/chapter")
        val observation = ChapterStorageObservation(key, "scope", "generation", ChapterContentPresence.SAVED)
        val content = androidReaderContent(1, key, LoadedChapter(pages, ChapterOrigin.SAVED, "revision", observation))
        val checkpoints = ReaderCheckpoints(object : ReadingCheckpointDao {
            override suspend fun register(observation: ChapterStorageObservation, document: CanonicalDocument): ReadingSession? =
                error("No private checkpoint registration")
            override suspend fun commit(command: CheckpointCommand): CheckpointCommit = error("No private checkpoint")
            override suspend fun read(key: ChapterKey) = content.projection.capture(2)
        })
        val page = prepareReaderCheckpoint(content, checkpoints, null, readOnly = true)
        assertEquals(2, page.target().index)
        val privateLoad = requireNotNull(page.checkpoint)
        checkpoints.userPosition(privateLoad)
        assertNull(checkpoints.capture(privateLoad, 3))
        checkpoints.flush()
        Unit
    }

    @Test fun aFinishedChapterOpensAtStartWithEitherReadMarkEvenWithSavedLocalAnchors() = runBlocking {
        val loaded = androidReaderContent(7, key, LoadedChapter(pages, ChapterOrigin.SOURCE))
        val endAnchor = loaded.projection.capture(4)!!
        val dao = object : ReadingCheckpointDao {
            override suspend fun register(observation: ChapterStorageObservation, document: CanonicalDocument): ReadingSession? =
                ReadingSession("s1", observation, document, endAnchor)
            override suspend fun commit(command: CheckpointCommand): CheckpointCommit =
                CheckpointCommit.Committed(command.anchor, command.sequence, false)
            override suspend fun read(key: ChapterKey): ReadingAnchor? = endAnchor
        }
        val checkpoints = ReaderCheckpoints(dao)
        // Stored progress = 1f, legacy anchor = end, reading_checkpoints = end, but read = false -> must open at Start (0)!
        val opened = prepareReaderCheckpoint(loaded, checkpoints, LegacyReaderViewport(4, 17), readProgress = 1f, read = false)
        assertEquals(PageTarget(0), opened.opening)
        assertNull(opened.notice())
        // Partial progress below 1.0 still restores the saved anchor (index 4).
        val partial = prepareReaderCheckpoint(loaded, checkpoints, LegacyReaderViewport(4, 17), readProgress = 0.5f, read = false)
        assertEquals(PageTarget(4), partial.opening)
        val rereading = prepareReaderCheckpoint(loaded, checkpoints, LegacyReaderViewport(4, 17), readProgress = 0.5f, read = true)
        assertEquals(PageTarget(4), rereading.opening)
        // A reread starts at the title only at the end.
        val readEnd = prepareReaderCheckpoint(loaded, checkpoints, LegacyReaderViewport(4, 17), readProgress = 1f, read = true)
        assertEquals(PageTarget(0), readEnd.opening)
        // Unread chapter stopped at the bottom before automatic mark-as-read (stored as UNFINISHED_END)
        // reopens at the last paragraph, NOT at 0, and stays at 99% after pause (live = null).
        val unfinishedEnd = storedPlace(read = false, place = 1.0).toFloat()
        assertEquals(TextPlaces.UNFINISHED_END.toFloat(), unfinishedEnd)
        val stoppedAtBottom = prepareReaderCheckpoint(loaded, checkpoints, LegacyReaderViewport(4, 17), readProgress = unfinishedEnd, read = false)
        assertEquals(PageTarget(4, top = TopOfPage.Text(5, 3)), stoppedAtBottom.opening)
        val stoppedChapter = ChapterEntity(id = 7, novelId = 5, url = key.url, name = "Chapter", read = false, readProgress = unfinishedEnd)
        assertEquals(99, readerChapterPercent(stoppedChapter, live = null))
    }

    @Test fun readAloudCompletionKeepsChapterAtOneHundredPercentAfterLiveClears() {
        val unread = ChapterEntity(id = 7, novelId = 5, url = key.url, name = "Chapter", read = false, readProgress = 0.9f)
        val finishedByTts = unread.at(SpokenPlace(chapterId = 7, fraction = 1f, finished = true))
        assertTrue(finishedByTts.read)
        assertEquals(1f, finishedByTts.readProgress)
        assertEquals(100, readerChapterPercent(finishedByTts, live = null))

        // If TTS ended without marking read (e.g. incognito or failed completion), storedPlace keeps 99% instead of dropping to 0%.
        val unfinishedByTts = unread.at(SpokenPlace(chapterId = 7, fraction = TextPlaces.UNFINISHED_END.toFloat(), finished = false))
        assertFalse(unfinishedByTts.read)
        assertEquals(99, readerChapterPercent(unfinishedByTts, live = null))

        // Float-rounded UNFINISHED_END (0.9999f) promotes to 1.0f once the chapter is marked read.
        val storedFloat = storedPlace(read = false, place = 1.0).toFloat()
        assertTrue(shouldPromoteCompletedEnd(storedFloat, isRead = true, isNext = false))
        assertFalse(shouldPromoteCompletedEnd(storedFloat, isRead = false, isNext = false))
        assertFalse(shouldPromoteCompletedEnd(0.95f, isRead = true, isNext = false))
        assertTrue(shouldPromoteCompletedEnd(0.4f, isRead = true, isNext = true))
    }

    @Test fun hasShownContentRequiresAtLeastOneNonBlankTextOrImage() {
        fun content(vararg content: PageContent) = androidReaderContent(
            7, key, LoadedChapter(content.mapIndexed { i, c -> NovelPage(i, c) }, ChapterOrigin.SOURCE),
        )
        assertFalse(content().hasShownContent)
        assertFalse(content(PageContent.Text(""), PageContent.Text("   \n\t  ")).hasShownContent)
        assertFalse(content(PageContent.Separator(), PageContent.Text("   ")).hasShownContent)
        assertTrue(content(PageContent.Text("Hello")).hasShownContent)
        assertTrue(content(PageContent.Image("https://example.com/1.png")).hasShownContent)
        assertTrue(content(PageContent.Separator(), PageContent.Image("https://example.com/1.png")).hasShownContent)
    }
}
