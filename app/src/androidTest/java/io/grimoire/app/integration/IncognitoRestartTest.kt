package io.grimoire.app.integration

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Process
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.app.MainActivity
import io.grimoire.app.R
import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.local.entity.*
import io.grimoire.app.data.sync.LibraryMirror
import io.grimoire.app.data.sync.RoomSyncDatabase
import io.grimoire.app.testing.IntegrationTestEntryPoint
import io.grimoire.app.ui.tour.TourId
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Incognito over the end of the process, in the real app. Each test runs in a process of its own and in
 * this order (see `.github/scripts/android_integration.py`): the first turns Incognito on and is killed
 * at once, the others start with what it left on the disk.
 */
@RunWith(AndroidJUnit4::class)
class IncognitoRestartTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val bindings get() = EntryPointAccessors.fromApplication(context, IntegrationTestEntryPoint::class.java)
    private val db get() = bindings.database()
    private val before = File(context.noBackupFilesDir, "incognito-restart-rows.json")
    private val url = "txt:sha256:" + "b".repeat(64)
    private val pages = (0 until 40).map { NovelPage(it, PageContent.Text("Private paragraph %02d. ".format(it) + "A quiet reader follows the path. ".repeat(8))) }
    private fun <T> io(block: suspend () -> T): T = runBlocking(Dispatchers.IO) { block() }

    @Before fun onlyInTheOwnedEmulator() {
        // A plain run of all tests has no second process to look at.
        assumeTrue(InstrumentationRegistry.getArguments().getString("integrationFixtures") == "true")
        check(Build.HARDWARE in setOf("ranchu", "goldfish")) { "Integration fixtures require an emulator" }
    }

    /** Everything reading leaves, and what waits to be sent. */
    private fun rows(): String = io {
        val sql = db.openHelper.readableDatabase
        val tables = listOf("novels", "chapters", "reading_history", "kept_places", "sync_outbox") +
            sql.query("SELECT name FROM sqlite_master WHERE type='table' AND (name LIKE 'reading_checkpoint%' OR name LIKE 'reading_state%') ORDER BY name")
                .use { buildList { while (it.moveToNext()) add(it.getString(0)) } }
        val found = JSONObject()
        tables.forEach { table ->
            found.put(table, sql.query("SELECT * FROM $table ORDER BY 1").use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add((0 until cursor.columnCount).joinToString { cursor.getColumnName(it) + "=" + cursor.getString(it) })
                }.joinToString("\n")
            })
        }
        found.toString(1)
    }

    /** Ordered behind every accepted open, even one still resolving its chapter. */
    private fun awaitHistory() = io { bindings.openedHistory().delete(listOf(-1L))!!.await().getOrThrow() }

    private fun queued() = io { SqlSyncStore(RoomSyncDatabase(db), LibraryMirror()).let { store -> store.transaction { queued(0, 100) } } }

    @Test fun incognitoIsTurnedOnAndTheProcessKilled() {
        io {
            bindings.onboarding().done.set(true)
            TourId.entries.forEach { bindings.tours().completedVersion(it.key).set(Int.MAX_VALUE) }
            bindings.analytics().crashReportsEnabled.set(false)
            bindings.analytics().usageAnalyticsEnabled.set(false)
            bindings.incognito().set(false).join()
            db.clearAllTables()
            val sync = RoomSyncDatabase(db)
            val mirror = LibraryMirror()
            sync.transaction { mirror.install(it) }
            // Room does not know sync's tables. What an earlier test queued there would hide what this one queues.
            val sql = db.openHelper.writableDatabase
            sql.query("SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'sync\\_%' ESCAPE '\\'")
                .use { buildList { while (it.moveToNext()) add(it.getString(0)) } }.forEach { sql.execSQL("DELETE FROM $it") }
            SqlSyncStore(sync, mirror).transaction { saveState(SyncState("owner", "dev_a")) }
            db.novelDao().upsert(NovelEntity(id = 1, sourceId = LOCAL_SOURCE_ID, url = url, title = "Restart book", favorite = true, lastAccessedAt = 5, lastReadAt = 6))
            db.chapterDao().insertAll((1L..3L).map {
                ChapterEntity(id = it, novelId = 1, url = "/restart/$it", name = "Restart chapter $it", chapterNumber = it.toFloat(),
                    downloadStatus = ChapterDownloadStatus.DOWNLOADED.ordinal)
            })
            (1L..3L).forEach { db.chapterDao().upsertContent(ChapterContentEntity(it, encodeChapterContent(pages))) }
            // Read in public: this waits to be sent and still has to go out.
            db.chapterDao().markAllBeforeRaw(1, 2f, true)
        }
        assertTrue(queued().isNotEmpty())
        before.writeText(rows())
        // As a tap does it. The switch is saved right after.
        io { bindings.incognito().toggle().join() }
        Process.killProcess(Process.myPid())
        fail("The process is still running")
    }

    @Test fun workWithoutAScreenLeavesNothing() {
        val waiting = queued()
        // As reading aloud does it from a notification: no Activity was there in this process.
        bindings.openedHistory().open(LOCAL_PKG, bindings.incognito().enabled.value, System.currentTimeMillis()) { db.chapterDao().getByUrl(1, "/restart/3") }
        val period = bindings.incognito().period.value
        if (period.canRecordIn(bindings.incognito().period.value)) io { db.novelDao().updateLastReadAt(1, System.currentTimeMillis()) }
        awaitHistory()
        assertEquals(before.readText(), rows())
        // Were a place written after all, the database would keep it off the account.
        val chapter = io { requireNotNull(db.chapterDao().getByUrl(1, "/restart/3")) }
        io { db.chapterDao().setReadAnchor(3, 0.5f, 20, 0) }
        assertEquals(waiting, queued())
        io { db.chapterDao().setReadAnchor(3, chapter.readProgress, chapter.readAnchorItemIndex, chapter.readAnchorItemOffset) }
        assertEquals(waiting, queued())
        assertTrue(bindings.incognito().enabled.value)
        assertEquals(before.readText(), rows())
    }

    @Test fun aChapterReadAfterTheRestartLeavesNothingButTheMark() {
        val route = "novel?pkg=$LOCAL_PKG&url=${Uri.encode(url)}&sourceId=$LOCAL_SOURCE_ID"
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_NAV_TARGET, route)).use { activity ->
            waitText("Restart chapter 3")
            val banner = compose.onAllNodesWithText(context.getString(R.string.incognito_banner)).fetchSemanticsNodes().size
            // On a small screen the row is not there yet, and then it is under the main button.
            val list = compose.onNode(hasScrollToIndexAction())
            list.performScrollToNode(hasText("Restart chapter 3"))
            list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 10_000f) }
            compose.waitForIdle()
            compose.onNodeWithText("Restart chapter 3").performClick()
            waitText("Private paragraph")
            compose.waitForIdle()
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(pages.size - 6)
            repeat(3) {
                compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeUp(startY = height * 0.85f, endY = height * 0.2f, durationMillis = 600) }
            }
            compose.waitForIdle()
            awaitHistory()
            assertEquals(before.readText(), rows())
            // Back waits for progress, completions and checkpoints before returning to the book.
            activity.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            waitText("Restart book")
            awaitHistory()
            assertEquals("The page says that Incognito is on", 1, banner)
        }
        assertEquals(before.readText(), rows())
        // What the reader does by hand is saved and sent, in Incognito too.
        val waiting = queued()
        io { db.chapterDao().markAllBeforeRaw(1, 3f, true) }
        assertEquals(waiting.size + 1, queued().size)
        io { bindings.incognito().toggle().join() }
        assertFalse(File(context.noBackupFilesDir, "incognito").exists())
        before.delete()
    }

    private fun waitText(text: String) =
        compose.waitUntil(30_000) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
}
