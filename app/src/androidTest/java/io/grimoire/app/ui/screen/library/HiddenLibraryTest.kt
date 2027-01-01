package io.grimoire.app.ui.screen.library

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import io.grimoire.app.data.library.LibraryAccess
import io.grimoire.app.data.sync.RoomSyncDatabase
import io.grimoire.app.data.sync.SYNC_SCHEMA_CALLBACK
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncState
import io.grimoire.app.data.local.FavoriteSnapshot
import io.grimoire.app.data.local.RoomLibraryDao
import io.grimoire.app.ui.screen.browse.catalogChapter
import io.grimoire.app.ui.screen.browse.shareData
import io.grimoire.app.ui.screen.browse.toNovel
import io.grimoire.reading.NovelKey
import io.grimoire.reading.storage.LibraryRepository
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.RoomReadingStateDao
import io.grimoire.app.data.local.RoomSavedChapterDao
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.reading.state.NovelReadingCompletionCommit
import io.grimoire.reading.state.ReadingCompletionSelection
import io.grimoire.reading.state.SelectedReadingCompletionIntent
import kotlinx.coroutines.flow.MutableStateFlow
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.tts.TtsNowPlaying
import io.grimoire.app.data.tts.publicMediaTitle
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class HiddenLibraryTest {
    private val db = Room.inMemoryDatabaseBuilder(
        InstrumentationRegistry.getInstrumentation().targetContext, AppDatabase::class.java,
    ).build()
    private val novels = db.novelDao()
    private val categories = db.categoryDao()
    private val hidden = CategoryEntity(id = 1, name = "Private", isHidden = true)
    private val book = NovelEntity(id = 1, title = "Private title", url = "/book", sourceId = 7,
        favorite = true, categoryId = hidden.id)

    @After fun close() = db.close()

    @Test fun mediaTitlesNeedTheCurrentBooksVisibilityAndRespectBothLocks() = runBlocking {
        categories.upsert(hidden)
        novels.upsert(book)
        val title = TtsNowPlaying("sample", book.id, book.title, "/chapter", "Private chapter")
        val visibility = novels.observeHidden(book.id)
        assertNull(publicMediaTitle(title, null, unlocked = true, incognito = false))
        assertNull(publicMediaTitle(title, 2L to false, unlocked = false, incognito = false))
        val shelf = book.id to visibility.first()
        assertEquals(title, publicMediaTitle(title, shelf, unlocked = true, incognito = false))
        assertNull(publicMediaTitle(title, shelf, unlocked = false, incognito = false))
        assertNull(publicMediaTitle(title.copy(chapterName = "Next"), shelf, false, false))
        categories.setHidden(hidden.id, false)
        assertEquals(title, publicMediaTitle(title, book.id to visibility.first(), false, false))
        assertNull(publicMediaTitle(title, book.id to visibility.first(), true, true))
        categories.setHidden(hidden.id, true)
        novels.updateCategory(book.id, null)
        assertEquals(title, publicMediaTitle(title, book.id to visibility.first(), false, false))
    }

    @Test fun favoritesReadTheLockAndDistinguishAnAbsentCategoryInOneQuery() = runBlocking {
        categories.upsert(hidden)
        novels.upsert(book)
        novels.upsert(book.copy(id = 2, url = "/orphan", categoryId = 99))
        val snapshot = FavoriteSnapshot(novels.libraryFavorites().first())
        assertEquals(listOf(2L), snapshot.books(false).map { it.id })
        assertNull(snapshot.books(false).single().categoryId)
        assertEquals(setOf(1L, 2L), snapshot.books(true).map { it.id }.toSet())
        categories.setHidden(hidden.id, false)
        assertEquals(2, FavoriteSnapshot(novels.libraryFavorites().first()).books(false).size)
    }

    @Test fun relockingKeepsPublicSelectionsButRejectsStaleMovesAndRemoval() = runBlocking {
        val unlocked = MutableStateFlow(true)
        val access = LibraryAccess(db, unlocked)
        categories.upsert(hidden)
        novels.upsert(book)
        novels.upsert(book.copy(id = 2, url = "/public", categoryId = null))
        val selected = setOf(1L, 2L)
        assertEquals(selected, access.visibleIds(selected))
        val rows = novels.getFavorites().first()
        assertEquals(selected, visibleSelection(selected, rows, listOf(hidden), true))
        assertEquals(setOf(2L), visibleSelection(selected, rows, listOf(hidden), false))
        assertTrue(visibleSelection(selected, rows, null, false).isEmpty())
        unlocked.value = false
        assertEquals(setOf(2L), access.visibleIds(selected))
        assertFalse(access.watch(selected).first())
        access.move(selected, null)
        assertEquals(hidden.id, novels.getById(1)!!.categoryId)
        access.move(setOf(2L), hidden.id)
        assertNull(novels.getById(2)!!.categoryId)
        // A move from another device arrived after opening a question.
        novels.updateCategory(2, hidden.id)
        access.ifVisible(setOf(2L)) { fail("Stale confirmation accepted") }
        assertTrue(access.visibleIds(selected).isEmpty())
    }

    @Test fun aPreparedMarkCannotChangeABookHiddenBeforeCommit() = runBlocking {
        categories.upsert(hidden)
        novels.upsert(book.copy(categoryId = null))
        db.chapterDao().insertAll(listOf(ChapterEntity(novelId = 1, url = "/a", name = "One")))
        val marks = RoomReadingStateDao(db, RoomSavedChapterDao(db))
        val batch = marks.prepareSelectedCompletion(SelectedReadingCompletionIntent(
            ReadingCompletionSelection.Novels(listOf(1L)), read = true, atMillis = 1_000,
        )).single()
        novels.updateCategory(1, hidden.id)
        assertTrue(marks.commitSelectedCompletion(batch) is NovelReadingCompletionCommit.NotApplied)
        assertFalse(db.chapterDao().getChaptersOnce(1).single().read)
        assertEquals(0, db.chapterDao().queueRequestedDownloads(
            listOf(db.chapterDao().getChaptersOnce(1).single().id), 1, listOf(0), unlocked = false,
        ))
        val chapters = db.chapterDao()
        val id = chapters.getChaptersOnce(1).single().id
        chapters.setDownloadStatus(id, 4)
        assertEquals(0, chapters.retryDownload(id, unlocked = false))
        assertEquals(0, chapters.retryAllFailed(1, unlocked = false))
        chapters.cancelAllFailed(1, unlocked = false)
        assertEquals(4, chapters.getDownloadStatus(id))
        assertEquals(1, chapters.retryDownload(id, unlocked = true))
        assertEquals(0, chapters.countQueuedDownloads(listOf(id), unlocked = false))
        assertEquals(1, chapters.countQueuedDownloads(listOf(id), unlocked = true))
    }

    @Test fun aPrivateBookWithNoRowIsLockedOnTheFirstBrowseWriteAndOnAddOrUndo() = runBlocking {
        val sql = db.openHelper.writableDatabase
        SYNC_SCHEMA_CALLBACK.onCreate(sql)
        categories.upsert(hidden)
        sql.execSQL("INSERT INTO sync_category_rows (localId, id) VALUES (1, 'cat_private')")
        val key = NovelKey(book.sourceId, book.url)
        SqlSyncStore(RoomSyncDatabase(db)).transaction {
            saveState(SyncState("owner", "device", fullResync = false))
            put(SyncRecord.Novel(SyncIds.novelId(key.sourceId, key.url), key.sourceId, key.url, false, 2,
                categoryId = "cat_private", seq = 1, hlc = Hlc(1, 0, "dev")), 1)
        }
        val unlocked = MutableStateFlow(false)
        val access = LibraryAccess(db, unlocked)
        val library = LibraryRepository(RoomLibraryDao(db))
        val cached = access.cache(key) {
            assertNull(it)
            book.copy(id = 0, favorite = false, categoryId = null)
        }
        assertTrue(cached.locked(false))
        val id = cached.novel.id
        assertEquals(hidden.id, novels.getById(id)!!.categoryId)
        // A stale cache from an older version needs the same protection on lookup and at Add.
        novels.updateCategory(id, null)
        assertTrue(access.cachedBook(key.sourceId, key.url)!!.locked(false))
        novels.updateCategory(id, null)
        assertEquals(LibraryAccess.AddResult.LOCKED, access.add(key, library))
        assertFalse(novels.getById(id)!!.favorite)
        assertEquals(hidden.id, novels.getById(id)!!.categoryId)
        unlocked.value = true
        assertEquals(LibraryAccess.AddResult.ADDED, access.add(key, library))
        assertTrue(FavoriteSnapshot(novels.libraryFavorites().first()).books(false).isEmpty())
        novels.leaveLibrary(listOf(id), 100L)
        novels.updateCategory(id, null)
        val other = novels.upsert(book.copy(id = 0, url = "/other", favorite = false, categoryId = null))
        access.ifVisible(setOf(id, other), favorite = false) { novels.returnToLibrary(listOf(id, other)) }
        assertEquals(2, novels.countFavorites())
        assertEquals(listOf(other), FavoriteSnapshot(novels.libraryFavorites().first()).books(false).map { it.id })
    }

    @Test fun catalogHidesOnlyPrivateMembershipAndAddCannotChangeIt() = runBlocking {
        val unlocked = MutableStateFlow(false)
        val access = LibraryAccess(db, unlocked)
        val library = LibraryRepository(RoomLibraryDao(db))
        categories.upsert(hidden)
        novels.upsert(book.copy(userRating = 8, overrideTitle = "My title"))
        novels.upsert(book.copy(id = 2, sourceId = 8, categoryId = null))
        val key = NovelKey(book.sourceId, book.url)
        val keys = access.catalogFavorites()
        assertEquals(setOf(8L), keys.first().map { it.sourceId }.toSet())
        val result = novels.catalogBook(key.sourceId, key.url)!!
        assertTrue(result.locked(false))
        assertFalse(result.locked(true))
        assertEquals(LibraryAccess.AddResult.LOCKED, access.add(key, library))
        assertTrue(access.catalogFavorites(7L).first().isEmpty())
        assertEquals(listOf(book.id), novels.hiddenBookIds().first())
        val kept = access.cache(key) { error("A late source response overwrote a hidden book") }
        assertEquals(result, kept)
        assertEquals(2, novels.countFavorites())
        assertEquals(hidden.id, novels.getById(book.id)!!.categoryId)
        unlocked.value = true
        assertEquals(LibraryAccess.AddResult.UNCHANGED, access.add(key, library))
        assertEquals(setOf(7L, 8L), keys.first().map { it.sourceId }.toSet())
        assertEquals(8, novels.getById(book.id)!!.userRating)
        assertEquals("My title", novels.getById(book.id)!!.effectiveTitle)
        unlocked.value = false
        categories.setHidden(hidden.id, false)
        assertFalse(novels.observeCatalogBook(book.id).first()!!.locked(false))
        assertEquals(2, keys.first().size)
        novels.upsert(book.copy(id = 3, url = "/new", favorite = false, categoryId = null))
        assertEquals(LibraryAccess.AddResult.ADDED, access.add(NovelKey(7L, "/new"), library))
        assertEquals(3, novels.countFavorites())
    }

    @Test fun catalogChaptersContainNoPersonalReadingOrDownloadData() {
        val public = ChapterEntity(id = 1, novelId = 1, url = "/a", name = "Chapter")
        val saved = public.copy(read = true, readProgress = .42f, readAnchorItemIndex = 7, readAnchorItemOffset = 9,
            firstReadAt = 345, wordCount = 40, downloadStatus = 3, queueOrder = 11)
        assertEquals(public, saved.catalogChapter())
        val share = shareData(book.toNovel(), null, null, listOf(saved.catalogChapter()), false)
        assertEquals(book.title, share.title)
        assertNull(share.userRating)
        assertEquals(1, share.totalChapters)
        assertEquals(0, share.readChapters)
        assertEquals(0, share.totalWords)
        assertEquals(0, share.percent)
    }
}
