package io.grimoire.app.ui.screen.browse

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import org.junit.Assert.assertNull
import io.grimoire.app.R
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.sync.KnownChapter
import io.grimoire.app.data.sync.RoomSyncDatabase
import io.grimoire.app.data.sync.knownChapters
import io.grimoire.app.testing.ScreenTest
import io.grimoire.app.ui.component.ChapterItem
import io.grimoire.reading.sync.SyncSchema
import java.net.UnknownHostException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A book that came by sync, on a device that has not read it: what its page shows offline. */
class SyncedBookPageTest : ScreenTest() {
    @Test fun aBookWhoseChaptersAreInAFileNotHereHasNoCount() {
        assertFalse(showsChapterCount(inAFile = true, hasChapters = false, noListWithoutSource = false))
        assertFalse(showsChapterCount(inAFile = false, hasChapters = false, noListWithoutSource = true))
        assertTrue(showsChapterCount(inAFile = true, hasChapters = true, noListWithoutSource = false))
        assertTrue(showsChapterCount(inAFile = false, hasChapters = false, noListWithoutSource = false))
    }

    @Test fun theAccountsChaptersAreReadFromWhatSyncStored() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            val sync = RoomSyncDatabase(db)
            assertEquals(emptyList<KnownChapter>(), sync.transaction { knownChapters(it, "book") })
            sync.transaction { sql ->
                SyncSchema.upgrade(sql)
                fun record(id: String, book: String, title: String?, number: Double?, read: Int, progress: Double?) =
                    sql.execute(
                        "INSERT INTO sync_chapter_states (id, novelId, chapterUrl, read, progress, seq, hlc, " +
                            "generation, chapterTitle, chapterNumber) VALUES (?, ?, ?, ?, ?, 1, 'h', 1, ?, ?)",
                        listOf(id, book, "/$id", read, progress, title, number),
                    )
                record("b", "book", "Two", 2.0, 0, 0.18)
                record("a", "book", "One", 1.0, 1, null)
                record("nameless", "book", null, null, 1, null)
                record("c", "other", "Elsewhere", 1.0, 1, null)
            }
            assertEquals(
                listOf(KnownChapter("/a", "One", 1f, true, 0f), KnownChapter("/b", "Two", 2f, false, 0.18f, isPlace = true)),
                sync.transaction { knownChapters(it, "book") },
            )
        } finally {
            db.close()
        }
    }

    /** A source that gives no chapter numbers: the account has titles only. */
    @Test fun chaptersWithoutNumbersKeepReadingOrder() = withRecords({ record ->
        (1..12).forEach { record("id$it", "Chapter $it", null, true) }
    }) { listed ->
        assertEquals((1..12).map { "Chapter $it" }, listed.map { it.title })
        assertEquals(10, shortAccountList(listed).size)
        assertEquals("Chapter 3", shortAccountList(listed).first().title)
    }

    @Test fun thePlaceOfSomeoneReadingEarlierChaptersAgainIsAmongTheTen() = withRecords({ record ->
        (1..30).forEach { record("id$it", "Chapter $it", it.toDouble(), true) }
    }, opened = "id4" to "Chapter 4", openedProgress = 0.3) { listed ->
        assertEquals("Chapter 4", listed.single { it.isPlace }.title)
        assertEquals((1..10).map { "Chapter $it" }, shortAccountList(listed).map { it.title })
    }

    @Test fun aChapterOnlyOpenedIsListedAsThePlace() = withRecords({ record ->
        (1..30).filter { it != 15 }.forEach { record("id$it", "Chapter $it", it.toDouble(), it < 15) }
    }, opened = "id15" to "Chapter 15") { listed ->
        assertEquals("Chapter 15", listed.single { it.isPlace }.title)
        assertEquals((7..16).map { "Chapter $it" }, shortAccountList(listed).map { it.title })
    }

    /** The other device moved to the lasting addresses, and an older one still wrote to a number after that. */
    @Test fun anEpubChapterUnderItsNumberAndItsAddressIsListedOnce() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            val sync = RoomSyncDatabase(db)
            val file = "epub:sha256:" + "a".repeat(64)
            sync.transaction { sql ->
                SyncSchema.upgrade(sql)
                fun record(id: String, url: String, title: String, number: Double, read: Int, progress: Double?, at: Int) = sql.execute(
                    "INSERT INTO sync_chapter_states (id, novelId, chapterUrl, read, firstReadAt, progress, seq, hlc, generation, chapterTitle, chapterNumber) " +
                        "VALUES (?, 'book', ?, ?, ?, ?, 1, ?, 1, ?, ?)",
                    listOf(id, url, read, if (read == 1) 1_000L else null, progress, "$at:0:d", title, number),
                )
                record("old1", "/book/0", "Chapter 1", 1.0, 1, null, 10)
                record("new1", "$file/c1.xhtml", "Chapter 1", 1.0, 1, null, 20)
                record("old2", "/book/1", "Chapter 2", 2.0, 0, 0.5, 30)
                record("new2", "$file/c2.xhtml", "Chapter 2", 2.0, 0, 0.2, 20)
                // Two chapters of the file with one name, and one that only the old number has.
                record("new3", "$file/n3.xhtml", "Notes", 3.0, 1, null, 20)
                record("new4", "$file/n4.xhtml", "Notes", 4.0, 1, null, 20)
                record("old5", "/book/4", "Chapter 5", 5.0, 1, null, 10)
                sql.execute(
                    "INSERT INTO sync_resumes (id, chapterId, seq, hlc, generation, chapterTitle, chapterNumber) VALUES ('book', 'new2', 1, '900000:0:d', 1, 'Chapter 2', 2)",
                )
            }
            val listed = sync.read { knownChapters(it, "book") }
            assertEquals(listOf("Chapter 1", "Chapter 2", "Notes", "Notes", "Chapter 5"), listed.map { it.title })
            assertEquals(listOf("$file/c1.xhtml", "/book/1"), listed.take(2).map { it.url })
            assertEquals("Chapter 2", listed.single { it.isPlace }.title)
        } finally {
            db.close()
        }
    }

    /** What sync stored of one book: chapter records, and the chapter opened last. */
    private fun withRecords(
        records: ((String, String, Double?, Boolean) -> Unit) -> Unit,
        opened: Pair<String, String>? = null,
        openedProgress: Double = 0.0,
        check: (List<KnownChapter>) -> Unit,
    ) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            val sync = RoomSyncDatabase(db)
            sync.transaction { sql ->
                SyncSchema.upgrade(sql)
                records { id, title, number, read ->
                    sql.execute(
                        "INSERT INTO sync_chapter_states (id, novelId, chapterUrl, read, firstReadAt, progress, seq, hlc, " +
                            "generation, chapterTitle, chapterNumber) VALUES (?, 'book', ?, ?, ?, ?, 1, '1:0:d', 1, ?, ?)",
                        listOf(
                            id, "/$id", if (read) 1 else 0, if (read) 1_000L else null,
                            openedProgress.takeIf { id == opened?.first }, title, number,
                        ),
                    )
                }
                if (opened != null) sql.execute(
                    "INSERT INTO sync_resumes (id, chapterId, seq, hlc, generation, chapterTitle, chapterNumber) " +
                        "VALUES ('book', ?, 1, '900000:0:d', 1, ?, ?)",
                    listOf(opened.first, opened.second, opened.second.substringAfterLast(' ').toDouble()),
                )
            }
            check(sync.read { knownChapters(it, "book") })
        } finally {
            db.close()
        }
    }

    @Test fun offlineStandsInOneRowAboveTheChapterControls() {
        val message = context.getString(R.string.load_error_offline_short)
        var retried = 0
        compose.setContent { MaterialTheme { ChaptersLoadNote(message, { retried++ }) } }
        val text = compose.onNodeWithText(message).getUnclippedBoundsInRoot()
        val retry = compose.onNodeWithText(context.getString(R.string.action_retry))
        val button = retry.getUnclippedBoundsInRoot()
        assertTrue(text.top < button.bottom && button.top < text.bottom && text.right <= button.left)
        retry.performClick()
        compose.runOnIdle { assertEquals(1, retried) }
        val items = detailItems(
            hasNovel = true, hasError = false, hasGenres = false, hasDescription = false, showBookLocker = false,
            showEpubDownload = false, showNovelUpdates = false, showChapterControls = true, hasChaptersError = true,
            showLockedBanner = false, quietChaptersError = true,
        )
        assertEquals(items.indexOf(DetailItem.CHAPTER_CONTROLS) - 1, items.indexOf(DetailItem.CHAPTERS_NOTE))
        assertFalse(DetailItem.CHAPTERS_ERROR in items)
    }

    @Test fun aFailedRefreshIsSaidAgainOnlyWhenTheNoteIsScrolledAway() {
        val failures = Channel<String>(Channel.CONFLATED)
        val snackbar = SnackbarHostState()
        lateinit var list: LazyListState
        compose.setContent {
            MaterialTheme {
                list = rememberLazyListState()
                RefreshFailureSnackbar(remember { failures.receiveAsFlow() }, list, snackbar)
                LazyColumn(Modifier.height(400.dp), state = list) {
                    item(key = DetailItem.CHAPTERS_NOTE.name) { ChaptersLoadNote("Said here", {}) }
                    items(30) { Text("Row $it", Modifier.height(56.dp)) }
                }
            }
        }
        compose.runOnIdle { failures.trySend("Said again") }
        compose.waitForIdle()
        compose.runOnIdle { assertNull(snackbar.currentSnackbarData) }
        compose.runOnIdle { runBlocking { list.scrollToItem(20) } }
        compose.runOnIdle { failures.trySend("Said again") }
        compose.waitUntil { snackbar.currentSnackbarData != null }
        assertEquals("Said again", snackbar.currentSnackbarData?.visuals?.message)
    }

    @Test fun theyAreListedWithTheirPlaceAndATapOffersTheSource() {
        var offered = 0
        compose.setContent {
            MaterialTheme {
                LazyColumn {
                    accountChapterItems(
                        listOf(KnownChapter("/a", "One", 1f, true, 0f), KnownChapter("/b", null, 2f, false, 0.18f)),
                        newestFirst = false, expanded = false, onToggle = {},
                    ) { offered++ }
                }
            }
        }
        compose.onNodeWithText(context.getString(R.string.novel_account_chapters)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.novel_chapter_number, "2")).assertIsDisplayed()
        compose.onNodeWithText("18%").assertIsDisplayed()
        compose.onNodeWithText("One").performClick()
        compose.runOnIdle { assertEquals(1, offered) }
    }

    @Test fun aLongListShowsWhereTheReaderIsInTheOrderOfTheBooksList() {
        val chapters = (1..12).map { KnownChapter("/$it", "Part $it.", it.toFloat(), true, 0f) }
        var newestFirst by mutableStateOf(false)
        var expanded by mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                LazyColumn { accountChapterItems(chapters, newestFirst, expanded, { expanded = !expanded }) {} }
            }
        }
        fun top(number: Int) = compose.onNodeWithText("Part $number.").getUnclippedBoundsInRoot().top
        compose.onNodeWithText("Part 2.").assertDoesNotExist()
        assertTrue(top(3) < top(12))
        compose.runOnIdle { newestFirst = true }
        compose.waitForIdle()
        assertTrue(top(12) < top(3))
        compose.runOnIdle { newestFirst = false }
        compose.onNodeWithText(context.getString(R.string.nu_show_all, 12)).performClick()
        compose.onNodeWithText("Part 1.").assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.nu_show_less)).assertIsDisplayed()
    }

    @Test fun aChaptersNoteJoinsItsSecondLine() {
        val note = context.getString(R.string.chapter_on_device_only)
        compose.setContent {
            MaterialTheme {
                ChapterItem(
                    chapter = ChapterEntity(id = 1, novelId = 1, url = "#", name = "One", readProgress = 0.18f),
                    note = note, selected = false, selectionMode = false, allowDownloadChanges = false,
                    onClick = {}, onLockedClick = {}, onToggleSelection = null, onDownload = {},
                    onCancelDownload = {}, onDeleteDownload = {}, onRedownload = {},
                )
            }
        }
        compose.onNodeWithText("18% · $note").assertIsDisplayed()
    }

    @Test fun offlineIsSaidAtTheChapterListOnAPageThatShowsTheBook() {
        assertFalse(failsAboveBook(showsBook = true, needsWebsiteCheck = false, hasList = true))
        assertFalse(failsAboveBook(showsBook = true, needsWebsiteCheck = false, hasList = false))
        assertFalse(failsAboveBook(showsBook = true, needsWebsiteCheck = true, hasList = false))
        assertTrue(failsAboveBook(showsBook = true, needsWebsiteCheck = true, hasList = true))
        assertTrue(failsAboveBook(showsBook = false, needsWebsiteCheck = false, hasList = false))
        assertEquals(R.string.load_error_offline, loadErrorMessageRes(UnknownHostException()))
    }
}
