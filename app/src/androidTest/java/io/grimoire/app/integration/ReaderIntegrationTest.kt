package io.grimoire.app.integration

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.activity.BackEventCompat
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.navArgument
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.source.web.PageListSource
import io.grimoire.app.extension.ExtensionInfo
import io.grimoire.app.extension.LoadedExtension
import io.grimoire.app.ui.screen.reader.ReaderViewModel
import androidx.navigation.compose.rememberNavController
import io.grimoire.app.ui.*
import io.grimoire.app.ui.theme.GrimoireTheme
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.activity.compose.setContent
import io.grimoire.app.RestoreRecentsPicture
import io.grimoire.app.auth.account.AccountConfig
import io.grimoire.app.auth.account.AccountProblem
import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.api.model.novel.PageContent
import io.grimoire.app.data.sync.*
import io.grimoire.reading.sync.*
import io.grimoire.app.BuildConfig
import io.grimoire.app.MainActivity
import io.grimoire.app.R
import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.book.SourceShelf
import io.grimoire.app.data.book.hasLastingAddress
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.download.withDownloadSpace
import io.grimoire.app.data.local.RoomReadingCheckpointDao
import io.grimoire.app.data.local.RoomReadingStateDao
import io.grimoire.app.data.local.TransientNovelPruner
import io.grimoire.reading.state.NovelReadingCompletionIntent
import io.grimoire.app.data.local.RoomSavedChapterDao
import io.grimoire.app.data.local.entity.*
import io.grimoire.app.data.preferences.MarkAsReadStrategy
import io.grimoire.app.testing.IntegrationTestEntryPoint
import io.grimoire.app.ui.tour.TourId
import androidx.room.withTransaction
import io.grimoire.app.data.local.setAside
import io.grimoire.app.data.libraryupdate.asStoredRow
import io.grimoire.reading.Reason
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.anchor.*
import io.grimoire.reading.place.TextPlaces
import io.grimoire.reading.place.TopOfPage
import io.grimoire.reading.storage.CheckpointCommand
import io.grimoire.reading.storage.CheckpointCommit
import io.grimoire.reading.storage.DownloadCommit
import io.grimoire.reading.storage.DownloadRejection
import io.grimoire.reading.storage.decodeReadingStateRecord
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Real MainActivity/Hilt/Room/reader journeys; fixture setup never replaces application providers. */
@RunWith(AndroidJUnit4::class)
class ReaderIntegrationTest {
    // Queue test frames on the UI clock. A background flow must not lay out a page during a draw.
    @OptIn(ExperimentalTestApi::class)
    @get:Rule val compose = createEmptyComposeRule(effectContext = StandardTestDispatcher())
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val bindings get() = EntryPointAccessors.fromApplication(context, IntegrationTestEntryPoint::class.java)
    private val db get() = bindings.database()
    private var activity: ActivityScenario<MainActivity>? = null
    private val novelUrl = "txt:sha256:" + "a".repeat(64)
    private val key = ChapterKey(NovelKey(LOCAL_SOURCE_ID, novelUrl), "/integration/first")
    private val firstName = "Integration chapter one"
    private val secondName = "Integration chapter two"
    private val paragraphs = (0 until 40).map { i ->
        "Integration paragraph %02d. ".format(i) + "A quiet reader follows the path through the valley. ".repeat(5)
    }
    private val pages = paragraphs.mapIndexed { i, text -> NovelPage(i, PageContent.Text(text)) }
    private fun <T> io(block: suspend () -> T): T = runBlocking(Dispatchers.IO) { block() }
    private fun checkpoint(): ReadingAnchor? = io { RoomReadingCheckpointDao(db, RoomSavedChapterDao(db)).read(key) }
    private fun first() = io { requireNotNull(db.chapterDao().getByUrl(1, key.url)) }
    private fun completionRecord() = io { decodeReadingStateRecord(requireNotNull(db.readingStateStorageDao().find(1)).state) }
    private fun receipts(): Int = io {
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM reading_state_receipts WHERE chapterId=1").use {
            check(it.moveToFirst()); it.getInt(0)
        }
    }
    private fun showReaderActions() {
        compose.onNodeWithText(paragraphs[0].trim()).performTouchInput { click(center) }
        compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(context.getString(R.string.reader_mark_read)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Before fun seedOwnedEmulator() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("integrationFixtures") == "true") { "Use the dedicated disposable-emulator runner" }
        check(Build.HARDWARE in setOf("ranchu", "goldfish")) { "Integration fixtures require an emulator" }
        assertEquals(args.getString("integrationSourceSha"), BuildConfig.GIT_SHA)
        instrumentation.uiAutomation.adoptShellPermissionIdentity(Manifest.permission.ACCESS_NETWORK_STATE)
        try {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            val deadline = SystemClock.uptimeMillis() + 15_000
            while (connectivity.activeNetwork != null && SystemClock.uptimeMillis() < deadline) Thread.sleep(100)
            assertNull("Run these local-content journeys with emulator networking disabled", connectivity.activeNetwork)
        }
        finally { instrumentation.uiAutomation.dropShellPermissionIdentity() }
        io {
            bindings.onboarding().done.set(true)
            TourId.entries.forEach { bindings.tours().completedVersion(it.key).set(Int.MAX_VALUE) }
            bindings.reader().markAsReadStrategy.set(MarkAsReadStrategy.AT_END)
            bindings.reader().grimoireEasterEggEnabled.set(false)
            bindings.analytics().crashReportsEnabled.set(false)
            bindings.analytics().usageAnalyticsEnabled.set(false)
            db.clearAllTables()
            // Auto-download, unlike notifications, does not give LibraryUpdatesScreen its
            // second tab.
            db.novelDao().upsert(
                NovelEntity(
                    id = 1,
                    sourceId = LOCAL_SOURCE_ID,
                    url = novelUrl,
                    title = "Integration book",
                    favorite = true,
                    autoDownloadNewChapters = true,
                ),
            )
            db.chapterDao().insertAll(listOf(
                ChapterEntity(id = 1, novelId = 1, url = key.url, name = firstName, chapterNumber = 1f, downloadStatus = ChapterDownloadStatus.DOWNLOADED.ordinal),
                ChapterEntity(id = 2, novelId = 1, url = "/integration/second", name = secondName, chapterNumber = 2f, downloadStatus = ChapterDownloadStatus.DOWNLOADED.ordinal),
            ))
            db.chapterDao().upsertContent(ChapterContentEntity(1, encodeChapterContent(pages)))
            db.chapterDao().upsertContent(ChapterContentEntity(2, encodeChapterContent(listOf(NovelPage(0, PageContent.Text("Second chapter saved offline."))))))
        }
    }

    private fun waitText(text: String, substring: Boolean = false) {
        compose.waitUntil(30_000) { compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun openDetail() {
        val route = "novel?pkg=$LOCAL_PKG&url=${Uri.encode(novelUrl)}&sourceId=$LOCAL_SOURCE_ID"
        activity = ActivityScenario.launch(Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_NAV_TARGET, route))
        waitText("Integration book")
    }
    /** Waits for the book page's chapter list and scrolls the lazy list to [name] (needed on small/large-text displays). */
    private fun scrollToChapter(name: String) {
        compose.waitUntil(30_000) {
            runCatching {
                compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(name))
                true
            }.getOrDefault(false)
        }
        compose.waitForIdle()
    }
    /**
     * Scrolls the novel page to its end so the final chapter rows sit cleanly in the viewport.
     * The Continue button docks in its own bottom strip below the list rather than floating over rows.
     */
    private fun clearMainButton() {
        compose.onNode(hasScrollToIndexAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 10_000f) }
        compose.waitForIdle()
    }
    private fun openFirst() {
        openDetail()
        scrollToChapter(firstName)
        compose.onNodeWithText(firstName).performClick()
        waitText("Integration paragraph", true)
        compose.waitForIdle()
    }
    private fun swipe() {
        compose.onNode(hasScrollAction() and hasAnyDescendant(hasText("Integration paragraph", substring = true)))
            .performTouchInput { swipeUp(startY = height * 0.85f, endY = height * 0.2f, durationMillis = 600) }
    }
    private fun back() {
        requireNotNull(activity).onActivity { it.onBackPressedDispatcher.onBackPressed() }
        waitText("Integration book")
    }
    private fun snapshot(name: String) {
        val directory = File(context.filesDir, "integration-evidence").apply { mkdirs() }
        instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
            File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes().decodeToString().trim() }
    private fun journey(name: String, action: () -> Unit) {
        try { action() }
        catch (failure: Throwable) { snapshot("$name-failure"); throw failure }
        finally {
            // A fault must not leak into another journey or leave its Activity running.
            io { db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS integration_write_fault") }
            activity?.close(); activity = null
        }
    }

    private fun MainActivity.pictureAllowed() = Build.VERSION.SDK_INT < 33 ||
        (application as io.grimoire.app.GrimoireApp).recents.get().pictures.enabled(this)

    @Test fun coverStartsEvenWhenThePageIsComposedAfterPause() = journey("paused-cover") {
        if (Build.VERSION.SDK_INT < 33) return@journey
        val hidden = bindings.hiddenCategories()
        io { db.categoryDao().upsert(CategoryEntity(id = 7, name = "Personal", isHidden = true)) }
        hidden.unlock()
        try {
            val screen = ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java))
            activity = screen
            waitText("Integration book")
            screen.moveToState(Lifecycle.State.STARTED)
            // Reinstall the content while already paused, as when Android recreates
            // the activity behind the chooser and the theme finishes loading later.
            val composed = java.util.concurrent.atomic.AtomicBoolean()
            screen.onActivity { host ->
                host.setContent {
                    host.RestoreRecentsPicture((host.application as io.grimoire.app.GrimoireApp).recents.get().pictures)
                    androidx.compose.runtime.SideEffect { composed.set(true) }
                }
            }
            compose.waitUntil(10_000) { composed.get() }
            screen.onActivity { host ->
                assertEquals(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                    host.window.decorView.importantForAccessibility)
            }
            screen.moveToState(Lifecycle.State.RESUMED)
            screen.onActivity { host ->
                assertNotEquals(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                    host.window.decorView.importantForAccessibility)
            }
        } finally {
            hidden.lock()
        }
    }

    @Test fun recentsWaitsForAPublicFrameAfterRelock() = journey("recents") {
        val hidden = bindings.hiddenCategories()
        val preference = bindings.libraryPreferences().includeHiddenInAll
        val previous = io { preference.changes().first() }
        hidden.lock()
        io { preference.set(true) }
        try {
            val screen = ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java))
            activity = screen
            waitText("Integration book")
            fun waitForPicture(allowed: Boolean) {
                compose.waitUntil(10_000) {
                    var ready = false
                    screen.onActivity { ready = it.pictureAllowed() == allowed }
                    ready
                }
            }
            waitForPicture(true)
            screen.onActivity { hidden.unlock() }
            waitForPicture(true) // No hidden categories.
            var dialog: android.app.Dialog? = null
            lateinit var draft: android.widget.EditText
            fun checkCover(expected: Boolean) {
                screen.onActivity { host ->
                    for (root in listOfNotNull(host.window.decorView, dialog?.window?.decorView)) {
                        assertEquals("Cover on $root while ${host.lifecycle.currentState}", expected,
                            root.importantForAccessibility ==
                                android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS)
                        if (expected) assertTrue(root.foreground is android.graphics.drawable.ColorDrawable)
                    }
                }
            }
            screen.moveToState(Lifecycle.State.STARTED)
            checkCover(false)
            screen.moveToState(Lifecycle.State.RESUMED)
            io {
                db.categoryDao().upsert(CategoryEntity(id = 7, name = "Personal shelf", isHidden = true))
                db.novelDao().upsert(NovelEntity(id = 2, sourceId = LOCAL_SOURCE_ID, url = "local://hidden",
                    title = "Private book", favorite = true, categoryId = 7))
            }
            waitText("Private book")
            val ordinary = Build.VERSION.SDK_INT < 33
            waitForPicture(ordinary)
            screen.recreate()
            waitText("Private book")
            waitForPicture(ordinary)
            checkCover(false)
            // A dialog can still be open underneath the system share sheet.
            screen.onActivity { host ->
                dialog = android.app.Dialog(host).apply {
                    draft = android.widget.EditText(host).apply { setText("Draft") }
                    setContentView(draft)
                    show()
                }
            }
            try {
                checkCover(false)
                screen.moveToState(Lifecycle.State.STARTED)
                checkCover(!ordinary)
                screen.moveToState(Lifecycle.State.RESUMED)
                checkCover(false)
                screen.onActivity { assertEquals("Draft", draft.text.toString()) }
            } finally {
                screen.onActivity { dialog?.dismiss() }
                dialog = null
            }
            screen.moveToState(Lifecycle.State.CREATED)
            screen.onActivity {
                hidden.lock()
                assertEquals(ordinary, it.pictureAllowed())
            }
            checkCover(!ordinary)
            screen.moveToState(Lifecycle.State.RESUMED)
            waitGone("Private book")
            waitText("Integration book")
            waitForPicture(true)
            checkCover(false)
            screen.onActivity {
                hidden.unlock()
                assertEquals(ordinary, it.pictureAllowed())
            }
            waitText("Private book")
            screen.onActivity {
                hidden.lock()
                assertEquals(ordinary, it.pictureAllowed())
            }
            waitGone("Private book")
            waitForPicture(true)
        } finally {
            hidden.lock()
            io { preference.set(previous) }
        }
    }

    @Test fun orphanSignInResultIsConsumedOnce() = journey("orphan-sign-in") {
        val sync = bindings.accountSync()
        val url = io { checkNotNull(sync.beginSignIn()) }
        val state = checkNotNull(Uri.parse(url).getQueryParameter("state"))
        val redirect = "${AccountConfig.REDIRECT_URI}?error=server_error&state=${Uri.encode(state)}"
        val intent = Intent(context, MainActivity::class.java)
            .putExtra("com.operationleyline.cardea.android.REDIRECT", redirect)
        activity = ActivityScenario.launch(intent)
        compose.waitUntil(10_000) { !sync.state.value.signingIn && sync.state.value.problem != null }
        sync.dismissProblem()
        compose.waitUntil(10_000) { sync.state.value.problem == null }
        // Delivery records a job synchronously, even before its IO dispatcher runs.
        activity!!.onActivity { assertNotNull(it.orphanSignInJob) }
        io { checkNotNull(sync.beginSignIn()) }
        compose.waitUntil(10_000) { sync.state.value.signingIn }
        activity!!.recreate()
        activity!!.onActivity { assertNull(it.orphanSignInJob) }
        assertTrue(sync.state.value.signingIn)
        io { sync.finishSignIn(com.operationleyline.cardea.android.BrowserResult.Cancelled) }
    }

    @Test fun runningActivityReceivesSignInRedirect() = journey("running-sign-in") {
        val sync = bindings.accountSync()
        activity = ActivityScenario.launch(Intent(context, MainActivity::class.java))
        val url = io { checkNotNull(sync.beginSignIn()) }
        val state = checkNotNull(Uri.parse(url).getQueryParameter("state"))
        compose.waitUntil(10_000) { sync.state.value.signingIn && sync.state.value.problem == null }
        runBlocking {
            // The library can consume the problem for a toast before waitUntil polls again.
            val failure = async(start = CoroutineStart.UNDISPATCHED) {
                sync.state.first { !it.signingIn && it.problem != null }.problem
            }
            activity!!.onActivity { existing ->
                existing.startActivity(
                    Intent(existing, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra("com.operationleyline.cardea.android.REDIRECT",
                            "${AccountConfig.REDIRECT_URI}?error=server_error&state=${Uri.encode(state)}"),
                )
            }
            assertEquals(AccountProblem.SIGN_IN_FAILED, withTimeout(10_000) { failure.await() })
        }
        activity!!.onActivity { assertNotNull(it.orphanSignInJob) }
        sync.dismissProblem()
    }

    @Test fun signInCancellationReturnsWithoutAccountScreen() = journey("sign-in-cancel") {
        val sync = bindings.accountSync()
        val monitor = instrumentation.addMonitor(
            "com.operationleyline.cardea.android.CardeaBrowserActivity",
            Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null), true,
        )
        try {
            activity = ActivityScenario.launch(Intent(context, MainActivity::class.java))
            activity!!.moveToState(Lifecycle.State.STARTED)
            sync.signInAsync()
            compose.waitUntil(10_000) { sync.state.value.signingIn && sync.hostedSignIn.value != null }
            assertEquals(0, monitor.hits)
            activity!!.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(10_000) { monitor.hits == 1 && !sync.state.value.signingIn }
            assertNull(sync.hostedSignIn.value)
            assertNull(sync.state.value.problem)
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    @Test fun signOutDoesNotLaunchBrowser() = journey("local-sign-out") {
        val sync = bindings.accountSync()
        val monitor = instrumentation.addMonitor(
            "com.operationleyline.cardea.android.CardeaBrowserActivity",
            Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null), true,
        )
        try {
            activity = ActivityScenario.launch(Intent(context, MainActivity::class.java))
            activity!!.moveToState(Lifecycle.State.STARTED)
            io { sync.signOut() }
            activity!!.moveToState(Lifecycle.State.RESUMED)
            activity!!.recreate()
            instrumentation.waitForIdleSync()
            assertEquals(0, monitor.hits)
            assertNull(sync.state.value.problem)
        } finally {
            instrumentation.removeMonitor(monitor)
            sync.dismissProblem()
        }
    }

    @Test fun inputBackColdReopenAndRecreationRestoreOfflinePosition() = journey("restore") {
        val original = io { db.chapterDao().getContent(1) }
        openFirst()
        assertNull(checkpoint()); assertEquals(0f, first().readProgress, 0f); assertFalse(first().read)
        repeat(2) { swipe() }
        compose.waitUntil(15_000) { (checkpoint()?.position as? AnchorPosition.Block)?.ordinal?.let { it > 0 } == true }
        back()
        val saved = requireNotNull(checkpoint())
        val ordinal = (saved.position as AnchorPosition.Block).ordinal
        assertTrue(ordinal in 1 until paragraphs.lastIndex)
        assertTrue(first().readProgress > 0f && first().readProgress < 1f)
        assertFalse(first().read); assertNull(first().firstReadAt)
        activity!!.close(); activity = null
        openFirst()
        compose.onNodeWithText(paragraphs[ordinal].trim()).assertIsDisplayed()
        assertEquals(saved, checkpoint())
        activity!!.recreate()
        waitText(paragraphs[ordinal].trim())
        compose.onNodeWithText(paragraphs[ordinal].trim()).assertIsDisplayed()
        assertEquals(saved, checkpoint()); assertEquals(original, io { db.chapterDao().getContent(1) })
        snapshot("restore-passed")
        back()
    }

    @Test fun signedOutResetMovesContinueWithoutRewritingHistory() = journey("reset") {
        val history = ReadingHistoryEntity(
            sourcePackage = LOCAL_PKG, novelId = 1, novelUrl = novelUrl, novelTitle = "Integration book",
            chapterUrl = "/integration/second", chapterName = secondName, chapterNumber = 2f, openedAt = 1000, chapterId = 2,
        )
        val again = context.getString(R.string.novel_continue_named, secondName)
        io { db.readingHistoryDao().upsert(history) }
        openDetail()
        waitText(again)
        io {
            val dao = RoomReadingStateDao(db, RoomSavedChapterDao(db))
            val reset = NovelReadingCompletionIntent(NovelKey(LOCAL_SOURCE_ID, novelUrl), false, 2000)
            dao.commitNovelCompletion(requireNotNull(dao.prepareNovelCompletion(reset)))
        }
        waitText(context.getString(R.string.novel_continue_named, firstName))
        assertEquals(secondName, io { db.readingHistoryDao().latestForNovel(1).first()?.chapterName })
        io { db.readingHistoryDao().refresh(history.copy(openedAt = 3000)) }
        waitText(again)
    }

    @Test fun finishedChapterStartsAtTitleWithoutChangingTheMarkOrContinue() = journey("reread") {
        io {
            db.chapterDao().deleteByIds(listOf(2L))
            db.chapterDao().setRead(1, true)
            db.chapterDao().setReadAnchor(1, 1f, pages.size, 0)
        }
        val label = context.getString(R.string.novel_continue_named, firstName)
        fun checkStart() {
            waitText(paragraphs.first().trim())
            compose.waitForIdle()
            compose.onNodeWithText(paragraphs.first().trim()).assertIsDisplayed()
            assertTrue(first().read)
            assertEquals(1f, first().readProgress, 0f)
        }
        openDetail()
        waitText(label)
        compose.onNodeWithText(label).performClick()
        checkStart()
        back()
        waitText(label)
        scrollToChapter(firstName)
        compose.onNodeWithText(firstName).performClick()
        checkStart()
        back()
        activity?.close()
        openHistory()
        waitText("Integration book")
        compose.onNodeWithText("Integration book").performClick()
        checkStart()
    }

    @Test fun nextChapterNamesTheFinishedChapterAndStartsAtItsFirstParagraph() = journey("next-reread") {
        io {
            db.chapterDao().upsertContent(ChapterContentEntity(2, encodeChapterContent(pages)))
            db.chapterDao().setRead(2, true)
            db.chapterDao().setReadAnchor(2, 1f, pages.size, 0)
        }
        openFirst()
        showReaderActions()
        val outsidePage = !hasAnyAncestor(hasScrollToIndexAction())
        compose.onNode(hasText(context.getString(R.string.reader_next_chapter)) and outsidePage).performClick()
        waitText(secondName)
        waitText(paragraphs.first().trim())
        if (compose.onAllNodesWithContentDescription(context.getString(R.string.reader_mark_unread)).fetchSemanticsNodes().isEmpty()) {
            compose.onNodeWithText(paragraphs.first().trim()).performTouchInput { click(center) }
        }
        compose.waitForIdle()
        compose.onNode(hasText(secondName) and outsidePage).assertIsDisplayed()
        compose.onNodeWithText(paragraphs.first().trim()).assertIsDisplayed()
        snapshot("next-reread")
        back()
        val chapter = io { requireNotNull(db.chapterDao().getByUrl(1, "/integration/second")) }
        assertTrue(chapter.read)
        assertEquals(1f, chapter.readProgress, 0f)
    }

    @Test fun clearingARemovedBookThenImportingItRestoresItsTextAndPlace() = journey("reimport") {
        val importer = bindings.bookImporter()
        val removed = bindings.removedBookFiles()
        val file = File(context.cacheDir, "A walk.txt").apply { writeText("The path followed the stream. ".repeat(200)) }
        suspend fun add() = importer.commit(importer.stage(Uri.fromFile(file)).getOrThrow()).getOrThrow().novelId
        io {
            removed.install()
            val novelId = add()
            val chapterId = db.chapterDao().getChaptersOnce(novelId).single().id
            db.chapterDao().setReadAnchor(chapterId, .38f, 2, 0)
            db.novelDao().leaveLibrary(listOf(novelId), System.currentTimeMillis())
            val files = removed.measure()
            assertTrue(files.bytes >= file.length())
            removed.clear(files)
            assertNull(db.chapterDao().getContent(chapterId))
            assertEquals(0, db.novelDao().countClearableBrowse())
            assertEquals(0, db.novelDao().pruneTransient(Long.MAX_VALUE))
            assertEquals(novelId, add())
            val chapter = db.chapterDao().getChaptersOnce(novelId).single()
            assertEquals(chapterId, chapter.id)
            assertFalse(chapter.read)
            assertEquals(.38f, chapter.readProgress, 0f)
            assertNotNull(db.chapterDao().getContent(chapter.id))
        }
    }

    private fun navigation(): NavHostController {
        val screen = ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java))
        activity = screen
        waitText("Integration book")
        lateinit var nav: NavHostController
        screen.onActivity { host ->
            host.setContent {
                GrimoireTheme {
                    nav = rememberNavController()
                    AppNavigation(navController = nav, otherDialogVisible = true)
                }
            }
        }
        compose.waitForIdle()
        return nav
    }

    // Every new leaf needs either a journey from a book or an explicit reason it can stand alone.
    private val linkedPages = mapOf(
        ROUTE_NU_SERIES to "nu_series?slug=personal",
        ROUTE_WEBVIEW to "webview?url=${Uri.encode("https://books.example.test/private")}",
        ROUTE_GLOBAL_SEARCH_ARG to "global_search?q=Personal",
        ROUTE_SOURCE_BROWSE to "browse/missing.source?q=Personal",
    )

    @Test fun everyDestinationHasABookAccessDecision() = journey("destination-inventory") {
        val nav = navigation()
        // A test-only NavHost can miss entire groups registered only in the app.
        compose.onNodeWithText(context.getString(R.string.nav_browse)).assertExists()
        val independent = setOf(
            TopLevelDestination.Library.route, TopLevelDestination.More.route,
            ROUTE_BROWSE_HOME, ROUTE_NU_BROWSER, ROUTE_NU_SEARCH, ROUTE_NU_BOOKMARKS,
            ROUTE_MANAGE_CATEGORIES, ROUTE_HISTORY, ROUTE_UPDATES, ROUTE_UPDATE_ISSUES,
            ROUTE_DOWNLOADS, ROUTE_STATISTICS, ROUTE_CRASH_REPORT, ROUTE_ABOUT, ROUTE_TOURS,
            ROUTE_EXTENSION_MANAGE, ROUTE_SOURCE_SETTINGS, ROUTE_SOURCE_LANGUAGES, ROUTE_SOURCE_LOGIN,
            ROUTE_SETTINGS_ROOT, ROUTE_SETTINGS_SEARCH, ROUTE_SETTINGS_ACCOUNT, ROUTE_SETTINGS_CONNECTIONS,
            ROUTE_SETTINGS_GITHUB, ROUTE_SETTINGS_APPEARANCE, ROUTE_SETTINGS_LIBRARY, ROUTE_SETTINGS_HIDDEN,
            ROUTE_SETTINGS_BROWSE, ROUTE_SETTINGS_LANGUAGES, ROUTE_SETTINGS_CONTENT_LANGUAGES,
            ROUTE_SETTINGS_READER, ROUTE_SETTINGS_TTS, ROUTE_SETTINGS_TTS_VOICE, ROUTE_SETTINGS_BACKUP,
            ROUTE_SETTINGS_DATA, ROUTE_SETTINGS_PRIVACY, ROUTE_SETTINGS_LIBRARY_UPDATE,
        )
        fun leaves(graph: androidx.navigation.NavGraph): List<String> = graph.flatMap {
            if (it is androidx.navigation.NavGraph) leaves(it) else listOf(requireNotNull(it.route))
        }
        assertEquals(linkedPages.keys, linkedBookRoutes)
        val owners = setOf(ROUTE_NOVEL_DETAIL, ROUTE_READER, ROUTE_MIGRATE)
        compose.runOnIdle { assertEquals(independent + owners + linkedPages.keys, leaves(nav.graph).toSet()) }
    }

    @Test fun importedBookKeepsItsOwnPinPromptOnRelock() = journey("import-relock") {
        val hidden = bindings.hiddenCategories()
        val url = "txt:sha256:" + "c".repeat(64)
        io {
            hidden.setPin("8074")
            db.categoryDao().upsert(CategoryEntity(id = 7, name = "Personal", isHidden = true))
            db.novelDao().upsert(NovelEntity(id = 2, sourceId = LOCAL_SOURCE_ID, url = url, title = "Private import",
                favorite = true, categoryId = 7))
        }
        try {
            val nav = navigation()
            hidden.unlock()
            compose.runOnIdle { nav.navigate("novel?pkg=$LOCAL_PKG&url=${Uri.encode(url)}&sourceId=$LOCAL_SOURCE_ID") }
            waitText("Private import")
            leaveAndRelock(pruneId = null)
            waitText(context.getString(R.string.unlock_hidden_categories))
            compose.runOnIdle { assertEquals(ROUTE_NOVEL_DETAIL, nav.currentDestination?.route) }
            compose.onNodeWithText("Private import").assertDoesNotExist()
            compose.onNode(hasSetTextAction()).performTextInput("8074")
            compose.onNodeWithText(context.getString(R.string.library_unlock)).performClick()
            waitText("Private import")
        } finally {
            hidden.lock()
            io { hidden.clearPin() }
        }
    }

    @Test fun linkedPagesFollowTheImportedBookThroughRelock() = journey("linked-pages") {
        val hidden = bindings.hiddenCategories()
        val url = "txt:sha256:" + "b".repeat(64)
        io {
            db.categoryDao().upsert(CategoryEntity(id = 7, name = "Personal", isHidden = true))
            db.novelDao().upsert(NovelEntity(id = 2, sourceId = LOCAL_SOURCE_ID, url = url, title = "Private import",
                favorite = true, categoryId = 7))
        }
        val nav = navigation()
        try {
            for ((route, target) in linkedPages) {
                hidden.unlock()
                compose.runOnIdle { nav.navigate("novel?pkg=$LOCAL_PKG&url=${Uri.encode(url)}&sourceId=$LOCAL_SOURCE_ID") }
                waitText("Private import")
                compose.runOnIdle { nav.navigate("nu_series?slug=first") }
                compose.runOnIdle { nav.navigate(target) }
                compose.runOnIdle { assertEquals(route, nav.currentDestination?.route) }
                leaveAndRelock(pruneId = null)
                compose.runOnIdle { assertEquals(route, TopLevelDestination.Library.route, nav.currentDestination?.route) }
                waitText("Integration book")
            }
        } finally {
            hidden.lock()
        }
    }

    @Test fun migrationLinksCheckBothBooksAndIndependentResultsKeepTheirOwnQuery() = journey("book-origins") {
        val hidden = bindings.hiddenCategories()
        val privatePage = "novel?pkg=missing.source&url=${Uri.encode("/private")}&sourceId=7"
        val publicPage = "novel?pkg=missing.source&url=${Uri.encode("/public")}&sourceId=7"
        io {
            db.categoryDao().upsert(CategoryEntity(id = 7, name = "Personal", isHidden = true))
            db.novelDao().upsert(NovelEntity(id = 2, sourceId = 7, url = "/private", title = "Private original",
                favorite = true, categoryId = 7))
            db.novelDao().upsert(NovelEntity(id = 3, sourceId = 7, url = "/public", title = "Public result",
                favorite = true))
        }
        hidden.unlock()
        try {
            val nav = navigation()
            fun open(route: String) = compose.runOnIdle { nav.navigate(route) }
            open(privatePage)
            waitText("Private original")
            open("migrate?novelId=2")
            open("$publicPage&migrateFrom=2")
            waitText("Public result")
            open(linkedPages.getValue(ROUTE_WEBVIEW))
            waitText("books.example.test")
            leaveAndRelock(pruneId = null)
            compose.runOnIdle { assertEquals(TopLevelDestination.Library.route, nav.currentDestination?.route) }

            hidden.unlock()
            open(TopLevelDestination.Browse.route)
            open(ROUTE_GLOBAL_SEARCH)
            waitFor(hasSetTextAction())
            compose.onNode(hasSetTextAction()).performTextReplacement("Independent")
            val browse = compose.runOnIdle {
                val graph = nav.getBackStackEntry(TopLevelDestination.Browse.route)
                ViewModelProvider(graph)[io.grimoire.app.ui.screen.browse.BrowseViewModel::class.java]
            }
            open(privatePage)
            waitText("Private original")
            open(linkedPages.getValue(ROUTE_NU_SERIES))
            open(linkedPages.getValue(ROUTE_GLOBAL_SEARCH_ARG))
            waitText("Personal")
            open(publicPage)
            waitText("Public result")
            leaveAndRelock(pruneId = null)
            waitText("Public result")
            assertEquals("Independent", browse.search.searchQuery.value)
            swipeBack(cancel = true)
            waitText("Public result")
            swipeBack(cancel = false)
            compose.runOnIdle { assertEquals(TopLevelDestination.Library.route, nav.currentDestination?.route) }
        } finally {
            hidden.lock()
        }
    }

    @Test fun restoredProblemWebsiteWithoutAnOwnerRequiresAPublicLibrary() = journey("old-issue-website") {
        val nav = navigation()
        // Older releases saved the URL but no websiteBook on the Update problems entry.
        compose.runOnIdle {
            nav.navigate(ROUTE_UPDATE_ISSUES)
            nav.navigate("webview?url=${Uri.encode("https://books.example.test/book")}")
        }
        waitText("books.example.test")
        io { db.categoryDao().upsert(CategoryEntity(id = 7, name = "Personal", isHidden = true)) }
        waitText("Integration book")
        compose.runOnIdle { assertEquals(TopLevelDestination.Library.route, nav.currentDestination?.route) }
    }

    @Test fun blockedWebsiteFollowsTheBookWhoseAddressWasOpened() = journey("issue-website") {
        val hidden = bindings.hiddenCategories()
        io {
            db.categoryDao().upsert(CategoryEntity(id = 7, name = "Personal", isHidden = true))
            for (id in 2L..3L) {
                val url = "https://books.example.test/$id"
                val title = "Problem $id"
                db.novelDao().upsert(NovelEntity(id = id, sourceId = 7, url = url, title = title,
                    favorite = true, categoryId = if (id == 3L) 7 else null))
                db.updateIssueDao().recordFailure(UpdateIssueEntity(novelId = id, sourcePackage = "missing.source",
                    novelUrl = url, novelTitle = title, severity = 1, occurredAt = 1,
                    message = if (id == 3L) io.grimoire.app.data.libraryupdate.UpdateFailure.BLOCKED.code else "NoConnection"))
            }
        }
        hidden.unlock()
        try {
            val nav = navigation()
            compose.runOnIdle { nav.navigate(ROUTE_UPDATE_ISSUES) }
            val action = context.getString(R.string.action_open_in_webview)
            waitText(action)
            compose.onNodeWithText(action).performClick()
            waitText("books.example.test")
            compose.runOnIdle { assertEquals("https://books.example.test/3", nav.currentBackStackEntry?.arguments?.getString("url")) }
            leaveAndRelock(pruneId = null)
            compose.runOnIdle { assertEquals(TopLevelDestination.Library.route, nav.currentDestination?.route) }
        } finally {
            hidden.lock()
        }
    }

    private fun swipeBack(cancel: Boolean) {
        fun progress(fraction: Float) = BackEventCompat(500f * fraction, 500f, fraction, BackEventCompat.EDGE_LEFT)
        activity!!.onActivity { it.onBackPressedDispatcher.dispatchOnBackStarted(progress(0f)) }
        compose.waitForIdle()
        for (fraction in listOf(0.2f, 0.6f)) {
            activity!!.onActivity { it.onBackPressedDispatcher.dispatchOnBackProgressed(progress(fraction)) }
            compose.mainClock.advanceTimeByFrame()
        }
        activity!!.onActivity {
            if (cancel) it.onBackPressedDispatcher.dispatchOnBackCancelled()
            else it.onBackPressedDispatcher.onBackPressed()
        }
        compose.waitForIdle()
    }

    @Test fun predictiveBackFromBookRevealsTheSourceAfterCancelAndCompletion() = journey("book-back") {
        val nav = navigation()
        compose.runOnIdle { nav.navigate("browse/missing.source") }
        compose.runOnIdle { nav.navigate("novel?pkg=$LOCAL_PKG&url=${Uri.encode(novelUrl)}&sourceId=$LOCAL_SOURCE_ID") }
        waitText("Integration book")
        swipeBack(cancel = true)
        compose.runOnIdle { assertEquals(ROUTE_NOVEL_DETAIL, nav.currentDestination?.route) }
        swipeBack(cancel = false)
        compose.runOnIdle { assertEquals(ROUTE_SOURCE_BROWSE, nav.currentDestination?.route) }
    }

    @Test fun predictiveBackFromSourceSettingsSkipsTheBookThatLockedUnderneath() = journey("locked-book-back") {
        val hidden = bindings.hiddenCategories()
        io {
            db.categoryDao().upsert(CategoryEntity(id = 7, name = "Personal", isHidden = true))
            db.novelDao().upsert(NovelEntity(id = 2, sourceId = 7, url = "/book", title = "Private book",
                favorite = true, categoryId = 7))
        }
        hidden.unlock()
        try {
            val nav = navigation()
            compose.runOnIdle { nav.navigate("novel?pkg=missing.source&url=${Uri.encode("/book")}&sourceId=7") }
            waitText("Private book")
            compose.runOnIdle { nav.navigate("settings/source/missing.source") }
            compose.waitForIdle()
            hidden.lock()
            swipeBack(cancel = true)
            compose.runOnIdle { assertEquals(ROUTE_SOURCE_SETTINGS, nav.currentDestination?.route) }
            swipeBack(cancel = false)
            compose.runOnIdle { assertEquals(TopLevelDestination.Library.route, nav.currentDestination?.route) }
            waitText("Integration book")
        } finally {
            hidden.lock()
        }
    }

    @Test fun searchOnlyResumesEditingWhenRecreatedOnScreen() = journey("search-focus") {
        val screen = ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java))
        activity = screen
        waitText("Integration book")
        compose.onNodeWithContentDescription(context.getString(R.string.action_search)).performClick()
        waitFor(hasSetTextAction())
        val field = compose.onNode(hasSetTextAction())
        fun waitForKeyboard() {
            compose.waitUntil(10_000) {
                var shown = false
                screen.onActivity {
                    shown = androidx.core.view.ViewCompat.getRootWindowInsets(it.window.decorView)
                        ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true
                }
                shown
            }
            field.assertIsFocused()
        }
        field.performClick()
        waitForKeyboard()
        // Android reports the target insets before the IME finishes opening.
        // Recreating mid-animation cancels the input session before Compose sees it.
        Thread.sleep(800)
        field.performTextInput("Integ")
        field.assertTextEquals("Integ")
        screen.recreate()
        waitFor(hasSetTextAction())
        waitForKeyboard()
        for (recreateOnBook in listOf(false, true)) {
            field.performClick()
            waitForKeyboard()
            compose.onNodeWithText("Integration book").performClick()
            scrollToChapter(firstName)
            if (recreateOnBook) {
                screen.recreate()
                scrollToChapter(firstName)
            }
            back()
            waitFor(hasSetTextAction())
            field.assertTextEquals("Integ")
            field.assertIsNotFocused()
        }
    }

    @Test fun directReaderWebsiteClosesOnLockAndTheReaderKeepsItsPrompt() = journey("reader-website") {
        val hidden = bindings.hiddenCategories()
        val book = NovelEntity(id = 2, sourceId = 7, url = "/book", title = "Private book", favorite = true, categoryId = 7)
        val address = "https://chapter.example.test/first"
        io {
            hidden.setPin("8074")
            db.categoryDao().upsert(CategoryEntity(id = 7, name = "Personal", isHidden = true))
            db.novelDao().upsert(book)
            db.chapterDao().insertAll(listOf(ChapterEntity(id = 3, novelId = 2, url = address,
                name = "Private chapter", chapterNumber = 1f, downloadStatus = ChapterDownloadStatus.DOWNLOADED.ordinal)))
            db.chapterDao().upsertContent(ChapterContentEntity(3, encodeChapterContent(pages)))
        }
        hidden.unlock()
        try {
            val nav = navigation()
            compose.runOnIdle {
                nav.navigate("reader?pkg=missing.source&novelUrl=${Uri.encode(book.url)}&chapterUrl=${Uri.encode(address)}&novelId=2")
            }
            waitText("Integration paragraph", true)
            compose.runOnIdle { nav.navigate("webview?url=${Uri.encode(address)}") }
            waitText("chapter.example.test")
            hidden.lock()
            compose.waitForIdle()
            compose.runOnIdle { assertEquals(ROUTE_READER, nav.currentDestination?.route) }
            waitText(context.getString(R.string.unlock_hidden_categories))
            waitGone("chapter.example.test")
        } finally {
            io { hidden.clearPin() }
        }
    }

    @Test fun browseOpensOnTheFirstTapAfterItsSavedBookLocks() = journey("locked-browse") {
        val hidden = bindings.hiddenCategories()
        io {
            db.categoryDao().upsert(CategoryEntity(id = 7, name = "Personal", isHidden = true))
            db.novelDao().upsert(NovelEntity(id = 2, sourceId = 7, url = "/book", title = "Private book",
                favorite = true, categoryId = 7))
        }
        hidden.unlock()
        try {
            val nav = navigation()
            compose.runOnIdle { nav.openTab(TopLevelDestination.Browse, rememberTabs = true) }
            compose.runOnIdle { nav.navigate("novel?pkg=missing.source&url=${Uri.encode("/book")}&sourceId=7") }
            waitText("Private book")
            compose.runOnIdle { nav.openTab(TopLevelDestination.Library, rememberTabs = true) }
            waitText("Integration book")
            hidden.lock()
            compose.runOnIdle { nav.openTab(TopLevelDestination.Browse, rememberTabs = true) }
            compose.waitForIdle()
            compose.runOnIdle { assertEquals(ROUTE_BROWSE_HOME, nav.currentDestination?.route) }
        } finally {
            hidden.lock()
        }
    }

    @Test fun hiddenNotificationShowsCatalogThenUnlocksInPlaceAndRelocks() = journey("hidden-detail") {
        val hidden = bindings.hiddenCategories()
        val row = NovelEntity(
            id = 2, sourceId = 7, url = "/catalog", title = "Catalog title", favorite = true, categoryId = 7,
            userRating = 8, overrideTitle = "Personal title",
        )
        io {
            hidden.setPin("8074")
            db.categoryDao().upsert(CategoryEntity(id = 7, name = "Personal shelf", isHidden = true))
            db.novelDao().upsert(row)
        }
        hidden.lock()
        val add = context.getString(R.string.tour_step_novel_library_title)
        try {
            val route = "novel?pkg=missing.source&url=${Uri.encode(row.url)}&sourceId=${row.sourceId}"
            activity = ActivityScenario.launch(Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_NAV_TARGET, route))
            waitText("Catalog title")
            waitText(add)
            compose.onNodeWithText("Personal title").assertDoesNotExist()
            compose.onNodeWithText(add).performClick()
            waitText(context.getString(R.string.unlock_hidden_categories))
            assertEquals(row, io { db.novelDao().getById(row.id) })
            compose.onNode(hasSetTextAction()).performTextInput("8074")
            compose.onNodeWithText(context.getString(R.string.library_unlock)).performClick()
            waitText("Personal title")
            waitGone(add)
            hidden.lock()
            waitText("Integration book")
            waitGone("Catalog title")
            waitGone("Personal title")
            activity!!.recreate()
            waitText("Integration book")
            compose.onNodeWithText("Catalog title").assertDoesNotExist()
            compose.onNodeWithText("Personal shelf").assertDoesNotExist()
            assertEquals(row, io { db.novelDao().getById(row.id) })
            snapshot("hidden-detail-passed")
        } finally {
            io { hidden.clearPin() }
        }
    }

    @Test fun cleanupOnLeavingKeepsPublicBookOpen() = journey("pruned-public-book") {
        publicBookAfterCleanup(website = false)
    }

    @Test fun cleanupOnLeavingKeepsPublicWebsiteOpen() = journey("pruned-public-website") {
        publicBookAfterCleanup(website = true)
    }

    private fun publicBookAfterCleanup(website: Boolean) {
        val hidden = bindings.hiddenCategories()
        val privacy = bindings.incognito()
        val nav = navigation()
        try {
            for (incognito in listOf(true, false)) {
                hidden.unlock()
                io { privacy.set(incognito).join() }
                val url = "https://books.example.test/public"
                val accessed = if (incognito) 0L else System.currentTimeMillis() - TransientNovelPruner.STALE_AFTER_MS - 1
                io {
                    db.novelDao().upsert(NovelEntity(id = 2, sourceId = 7, url = url, title = "Public book",
                        favorite = false, lastAccessedAt = accessed))
                }
                compose.runOnIdle { nav.navigate("novel?pkg=missing.source&url=${Uri.encode(url)}&sourceId=7") }
                waitText("Public book")
                if (website) {
                    compose.runOnIdle { nav.navigate("webview?url=${Uri.encode(url)}") }
                    waitText("books.example.test")
                }
                leaveAndRelock(pruneId = 2)
                val expected = if (website) ROUTE_WEBVIEW else ROUTE_NOVEL_DETAIL
                compose.runOnIdle { assertEquals(expected, nav.currentDestination?.route) }
                waitText(if (website) "books.example.test" else "Public book")
                compose.runOnIdle { nav.popBackStack(TopLevelDestination.Library.route, inclusive = false) }
                waitText("Integration book")
            }
        } finally {
            hidden.lock()
            io { privacy.set(false).join() }
        }
    }

    private fun leaveAndRelock(pruneId: Long?) {
        val screen = requireNotNull(activity)
        screen.moveToState(Lifecycle.State.CREATED)
        // ActivityScenario stops this Activity but keeps the process in the foreground.
        // Run the same cleanup as GrimoireApp.onStop while the page is away.
        if (pruneId != null) io {
            TransientNovelPruner(db.novelDao()).prune()
            assertNull(db.novelDao().getById(pruneId))
        }
        screen.onActivity { bindings.hiddenCategories().lock() }
        screen.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
    }

    @Test fun cleanupOnLeavingStillClosesRemovedHiddenBook() = journey("pruned-hidden-book") {
        removeHiddenBookAndRelock(website = false, prune = true)
    }

    @Test fun cleanupOnLeavingStillClosesRemovedHiddenBookWebsite() = journey("pruned-hidden-website") {
        removeHiddenBookAndRelock(website = true, prune = true)
    }

    @Test fun relockClosesRemovedHiddenBook() = journey("removed-hidden-book") {
        removeHiddenBookAndRelock(website = false)
    }

    @Test fun relockClosesRemovedHiddenBookWebsite() = journey("removed-hidden-website") {
        removeHiddenBookAndRelock(website = true)
    }

    private fun removeHiddenBookAndRelock(website: Boolean, prune: Boolean = false) {
        val hidden = bindings.hiddenCategories()
        val url = "https://books.example.test/book"
        io {
            db.categoryDao().upsert(CategoryEntity(id = 7, name = "Personal", isHidden = true))
            db.novelDao().upsert(NovelEntity(id = 2, sourceId = 7, url = url, title = "Private book",
                favorite = true, categoryId = 7))
        }
        hidden.unlock()
        try {
            val nav = navigation()
            compose.runOnIdle { nav.navigate("novel?pkg=missing.source&url=${Uri.encode(url)}&sourceId=7") }
            val inLibrary = context.getString(R.string.content_description_in_library)
            waitText(inLibrary)
            compose.onNodeWithText(inLibrary).performClick()
            waitText(context.getString(R.string.tour_step_novel_library_title))
            val removed = io { requireNotNull(db.novelDao().catalogBook(2)) }
            assertFalse(removed.novel.favorite)
            assertTrue(removed.locked(unlocked = false))
            if (website) {
                compose.runOnIdle { nav.navigate("webview?url=${Uri.encode(url)}") }
                waitText("books.example.test")
            }
            if (prune) io { db.novelDao().touchAccessed(removed.novel.id, 0L) }
            leaveAndRelock(pruneId = removed.novel.id.takeIf { prune })
            compose.runOnIdle { assertEquals(TopLevelDestination.Library.route, nav.currentDestination?.route) }
            waitText("Integration book")
        } finally {
            // The Undo message survives its Activity and can cover the next test's chapter row.
            val removal = bindings.libraryRemoval()
            removal.removed.value?.let(removal::messageShown)
            hidden.lock()
        }
    }

    @Test fun backgroundLockClosesOnlyTheBookNowInAHiddenCategory() = journey("background-detail") {
        val hidden = bindings.hiddenCategories()
        val row = NovelEntity(
            id = 2, sourceId = 7, url = "/catalog", title = "Catalog title", favorite = true, categoryId = 7,
            overrideTitle = "Personal title",
        )
        io {
            db.categoryDao().upsert(CategoryEntity(id = 7, name = "Personal", isHidden = true))
            db.novelDao().upsert(row)
        }
        hidden.unlock()
        try {
            val route = "novel?pkg=missing.source&url=${Uri.encode(row.url)}&sourceId=${row.sourceId}"
            val screen = ActivityScenario.launch<MainActivity>(
                Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_NAV_TARGET, route),
            )
            activity = screen
            waitText("Personal title")
            fun relock() {
                screen.moveToState(Lifecycle.State.CREATED)
                screen.onActivity { hidden.lock() }
                screen.moveToState(Lifecycle.State.RESUMED)
            }
            io { db.novelDao().upsert(row.copy(categoryId = null, overrideTitle = "Public title")) }
            waitText("Public title")
            relock()
            waitText("Public title")
            hidden.unlock()
            io { db.novelDao().upsert(row) }
            waitText("Personal title")
            relock()
            waitText("Integration book")
            waitGone("Personal title")
            compose.onNodeWithText("Catalog title").assertDoesNotExist()
        } finally {
            hidden.lock()
        }
    }

    @Test fun relockingDismissesRemovalAndKeepsThePublicSelection() = journey("hidden-selection") {
        val hidden = bindings.hiddenCategories()
        val preference = bindings.libraryPreferences().includeHiddenInAll
        val previous = io { preference.changes().first() }
        io {
            preference.set(true)
            db.categoryDao().upsert(CategoryEntity(id = 7, name = "Personal shelf", isHidden = true))
            db.novelDao().upsert(NovelEntity(id = 2, sourceId = LOCAL_SOURCE_ID, url = "local://hidden",
                title = "Private book", favorite = true, categoryId = 7))
        }
        hidden.unlock()
        try {
            activity = ActivityScenario.launch(Intent(context, MainActivity::class.java))
            waitText("Private book")
            compose.onNodeWithText("Private book").performTouchInput { longClick() }
            compose.onNodeWithText("Integration book").performClick()
            waitText(context.resources.getQuantityString(R.plurals.selection_count, 2, 2))
            val remove = context.getString(R.string.library_remove_from_library)
            compose.onNode(hasText(context.getString(R.string.action_more)) and hasClickAction()).performClick()
            waitText(remove)
            compose.onNodeWithText(remove).performClick()
            val question = context.resources.getQuantityString(R.plurals.library_remove_novels_title, 2, 2)
            waitText(question)
            hidden.lock()
            waitGone(question)
            waitGone("Private book")
            waitText(context.resources.getQuantityString(R.plurals.selection_count, 1, 1))
            // The public list is rebuilt separately from the selection count after a lock.
            waitText("Integration book")
            compose.onNodeWithText("Integration book").assertIsSelected()
            assertEquals(2, io { db.novelDao().countFavorites() })
        } finally {
            hidden.lock()
            io { preference.set(previous) }
        }
    }

    @Test fun aRelockCoversAnOpenHiddenChapterUntilUnlock() = journey("hidden-reader") {
        val hidden = bindings.hiddenCategories()
        io {
            hidden.setPin("8074")
            db.categoryDao().upsert(CategoryEntity(id = 7, name = "Private", isHidden = true))
            db.novelDao().updateCategory(1, 7)
        }
        hidden.unlock()
        try {
            openFirst()
            hidden.lock()
            waitText(context.getString(R.string.unlock_hidden_categories))
            compose.onNodeWithText("Integration paragraph", substring = true).assertDoesNotExist()
            hidden.unlock()
            waitText("Integration paragraph", substring = true)
        } finally {
            io { hidden.clearPin() }
        }
    }

    @Test fun theScreenTurningOffLocksAtOnceAndKeepsThePlace() = journey("screen-off") {
        val hidden = bindings.hiddenCategories()
        io {
            hidden.setPin("8074")
            db.categoryDao().upsert(CategoryEntity(id = 7, name = "Private", isHidden = true))
            db.novelDao().updateCategory(1, 7)
        }
        hidden.unlock()
        try {
            openFirst()
            repeat(2) { swipe() }
            shell("input keyevent KEYCODE_SLEEP")
            compose.waitUntil(10_000) { !hidden.isUnlocked.value }
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
            waitText(context.getString(R.string.unlock_hidden_categories))
            compose.onNodeWithText("Integration paragraph", substring = true).assertDoesNotExist()
            // One prompt, and the place reached before the screen went off.
            compose.onAllNodesWithText(context.getString(R.string.library_pin)).assertCountEquals(1)
            compose.waitUntil(15_000) { (checkpoint()?.position as? AnchorPosition.Block)?.ordinal?.let { it > 0 } == true }
            hidden.unlock()
            waitText("Integration paragraph", substring = true)
        } finally {
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
            io { hidden.clearPin() }
        }
    }

    @Test fun aHiddenShelfCannotBeRestoredFromItsOldNoticeAfterLocking() = journey("relock") {
        val hidden = bindings.hiddenCategories()
        val shelf = CategoryEntity(id = 7, name = "Private", order = 1, isHidden = true)
        io {
            hidden.setPin("8074")
            db.categoryDao().upsert(shelf)
            db.novelDao().updateCategory(1, shelf.id)
        }
        hidden.unlock()
        try {
            activity = ActivityScenario.launch(Intent(context, MainActivity::class.java))
            lateinit var categories: io.grimoire.app.ui.screen.library.ManageCategoriesViewModel
            requireNotNull(activity).onActivity {
                categories = androidx.lifecycle.ViewModelProvider(it)[io.grimoire.app.ui.screen.library.ManageCategoriesViewModel::class.java]
            }
            io { categories.delete(shelf).join() }
            val notice = requireNotNull(categories.deleted.value)
            hidden.lock()
            compose.waitUntil(5_000) { categories.deleted.value == null }
            io {
                categories.undoDelete(notice).join()
                assertTrue(db.categoryDao().getAllOnce().none { it.id == shelf.id })
                assertNull(db.novelDao().getById(1)?.categoryId)
            }
        } finally {
            io { hidden.clearPin() }
        }
    }

    private fun openManageCategories() {
        activity = ActivityScenario.launch(Intent(context, MainActivity::class.java))
        val more = context.getString(R.string.action_more_actions)
        compose.waitUntil(15_000) { compose.onAllNodesWithContentDescription(more).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithContentDescription(more).onFirst().performClick()
        waitText(context.getString(R.string.library_manage_categories))
        compose.onNodeWithText(context.getString(R.string.library_manage_categories)).performClick()
    }

    @Test fun shelfVisibilityActionsNameTheShelfAndChangeAfterATap() = journey("shelf-visibility") {
        val hidden = bindings.hiddenCategories()
        io {
            hidden.setPin("8074")
            db.categoryDao().upsert(CategoryEntity(id = 7, name = "Reading", order = 1))
            db.categoryDao().upsert(CategoryEntity(id = 8, name = "Science fiction", order = 2, isHidden = true))
        }
        hidden.unlock()
        try {
            openManageCategories()
            waitText("Science fiction")
            val hide = context.getString(R.string.library_hide_category, "Reading")
            val show = context.getString(R.string.library_unhide_category, "Science fiction")
            compose.onNodeWithContentDescription(hide).assertIsDisplayed()
            compose.onNodeWithContentDescription(show).assertIsDisplayed().performClick()
            val next = context.getString(R.string.library_hide_category, "Science fiction")
            compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription(next).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription(next).performClick()
            waitText(context.getString(R.string.library_category_hidden))
            compose.onNodeWithContentDescription(show).assertIsDisplayed()
        } finally {
            io { hidden.clearPin() }
        }
    }

    @Test fun manageCategoriesKeepsLockedShelvesPrivateAndShowsHidingWithoutAPin() = journey("shelf-privacy") {
        val hidden = bindings.hiddenCategories()
        io {
            db.categoryDao().upsert(CategoryEntity(id = 7, name = "Mysteries", order = 1))
            db.categoryDao().upsert(CategoryEntity(id = 8, name = "Not visible", order = 2, isHidden = true))
        }
        hidden.lock()
        openManageCategories()
        waitText("Mysteries")
        compose.onNodeWithText("Not visible").assertDoesNotExist()
        compose.onNodeWithContentDescription(context.getString(R.string.library_hide_category, "Mysteries")).assertIsDisplayed().performClick()
        waitText(context.getString(R.string.hidden_title))
        assertFalse(io { db.categoryDao().getAllOnce().single { it.id == 7L }.isHidden })
    }

    /** Run on a fresh disposable emulator with only a new loopback test account. */
    @Test fun privateReadingSendsOnlyTheManualMark() = journey("private-sync") {
        org.junit.Assume.assumeTrue(File(context.filesDir, "token").isFile)
        val privacy = bindings.incognito()
        val sql = RoomSyncDatabase(db)
        val mirror = LibraryMirror()
        val remote = HttpSyncRemote("http://127.0.0.1:18925", { File(context.filesDir, "token").readText().trim() },
            OkHttpSyncTransport(okhttp3.OkHttpClient()))
        val engine = SyncEngine("test", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), SqlSyncStore(sql, mirror), remote)
        val other = SyncIds.newDeviceId()
        val initial = io {
            sql.transaction { mirror.install(it) }
            engine.sync()
            remote.register(other, SyncDevice(SyncDevice.Platform.DESKTOP_LINUX, "1.0"))
            engine.sync()
            remote.pull(other, null, 100).also { assertTrue(it.upToDate) }
        }
        val id = SyncIds.novelId(-1L, novelUrl)
        assertTrue(initial.changes.filterIsInstance<SyncRecord.Novel>().any { it.novelId == id })
        fun rows() = io {
            val database = db.openHelper.readableDatabase
            // Compare even empty queues, receipts and side tables. Only sync transport
            // metadata (last contact and clock) may change because of a successful poll.
            val names = database.query("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name!='sync_state'").use {
                buildList { while (it.moveToNext()) add(it.getString(0)) }
            }
            names.associateWith { name ->
                database.query("SELECT * FROM [$name]").use { cursor ->
                    buildList {
                        while (cursor.moveToNext()) add((0 until cursor.columnCount).map {
                            if (cursor.getType(it) == android.database.Cursor.FIELD_TYPE_BLOB) cursor.getBlob(it).contentToString() else cursor.getString(it)
                        })
                    }.sortedBy { it.toString() }
                }
            }
        }
        fun readToEnd(mark: Boolean) {
            privacy.set(true)
            try {
                openFirst()
                val list = compose.onNode(hasScrollToIndexAction())
                list.performScrollToIndex(pages.size - 6)
                repeat(3) { swipe() }
                compose.waitForIdle()
                if (mark) {
                    list.performTouchInput { click(center) }
                    val label = context.getString(R.string.reader_mark_read)
                    compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithContentDescription(label).performClick()
                    compose.waitUntil(10_000) { first().read }
                }
                back()
                activity?.close()
                activity = null
            } finally {
                io { privacy.set(false).join() }
            }
            Thread.sleep(1000)
        }
        // Opening the detail page initializes lazy tables for file management.
        // Start with the same schema as the screen where the user enters the reader.
        io { bindings.removedBookFiles().install() }
        openDetail()
        compose.waitUntil(10_000) { "book_locker_files" in rows() }
        compose.waitForIdle()
        activity?.close()
        activity = null
        val before = rows()
        readToEnd(false)
        assertEquals(0, io { engine.sync() }.pushed)
        val after = rows()
        assertEquals(before.keys, after.keys)
        before.forEach { (table, rows) -> assertEquals(table, rows, after[table]) }
        val quiet = io { remote.pull(other, initial.cursor, 100) }
        assertTrue(quiet.changes.isEmpty())
        readToEnd(true)
        val sent = io { engine.sync() }
        assertEquals(0, sent.rejected)
        val edit = io { remote.pull(other, quiet.cursor, 100) }.changes.single() as SyncRecord.ChapterState
        assertEquals(id, edit.novelId)
        assertEquals(key.url, edit.chapterUrl)
        assertTrue(edit.read)
        assertNull(edit.progress)
    }

    @Test fun privateNextAndWholeChapterLeaveNoReadingRows() = journey("private-next") {
        val privacy = bindings.incognito()
        val before = readingRows()
        try {
            privacy.set(true)
            openFirst()
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(pages.size - 6)
            repeat(3) { swipe() }
            compose.waitForIdle()
            compose.onNode(hasScrollToIndexAction()).performTouchInput { click(center) }
            val next = hasText(context.getString(R.string.reader_next_chapter)) and !hasAnyAncestor(hasScrollToIndexAction())
            compose.waitUntil(10_000) { compose.onAllNodes(next).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(next).performClick()
            waitText("Second chapter saved offline.")
            Thread.sleep(3600)
            back()
            compose.waitForIdle()
        } finally {
            io { privacy.set(false).join() }
        }
        Thread.sleep(800)
        assertEquals(before, readingRows())
    }

    @Test fun leavingPrivateReadingDoesNotCommitTheVisiblePage() = journey("private-visible") {
        val privacy = bindings.incognito()
        val before = readingRows()
        try {
            privacy.set(true)
            openFirst()
            swipe()
            compose.waitForIdle()
        } finally {
            io { privacy.set(false).join() }
        }
        Thread.sleep(800)
        assertEquals(before, readingRows())
        swipe()
        compose.waitUntil(10_000) { first().readProgress > 0f && checkpoint() != null && first().wordCount > 0 }
    }

    @Test fun bannerDoesNotRestoreAPrivateBookWhenReturningToLibrary() = journey("private-banner") {
        val privacy = bindings.incognito()
        try {
            privacy.set(true)
            openDetail()
            val banner = context.getString(R.string.incognito_banner)
            waitText(banner)
            compose.onNodeWithText(banner).performClick()
            // The banner and switch have the same description. Wait for More itself.
            waitText(context.getString(R.string.settings_title))
        } finally {
            io { privacy.set(false).join() }
        }
        compose.waitForIdle()
        compose.onNodeWithText(context.getString(R.string.nav_library))
            .performSemanticsAction(SemanticsActions.OnClick) { it() }
        waitText("Integration book")
        compose.waitForIdle()
        compose.onNodeWithText(firstName).assertDoesNotExist()
    }

    @Test fun privateReaderSurvivesRecreationWithoutLeavingReadingRows() = journey("private-rotate") {
        val privacy = bindings.incognito()
        val before = readingRows()
        try {
            privacy.set(true)
            openFirst()
            swipe()
            compose.waitForIdle()
            requireNotNull(activity).recreate()
            waitText("Integration paragraph", true)
            assertEquals(before, readingRows())
        } finally {
            io { privacy.set(false).join() }
        }
    }

    @Test fun firstPublicScrollOffersReloadIfTheChapterChangedWhilePrivate() = journey("private-reload") {
        val privacy = bindings.incognito()
        val replacement = "A revised chapter saved during private reading."
        try {
            privacy.set(true)
            openFirst()
            io {
                val updated = encodeChapterContent(listOf(NovelPage(0, PageContent.Text(replacement))))
                db.chapterDao().upsertContent(ChapterContentEntity(1, updated))
            }
        } finally {
            io { privacy.set(false).join() }
        }
        swipe()
        val reload = context.getString(R.string.reader_reload_chapter)
        waitText(reload)
        assertFalse(first().read)
        assertEquals(0f, first().readProgress, 0f)
        compose.onNodeWithText(reload).performClick()
        waitText(replacement)
    }

    @Test fun firstPublicFlingCanFinishAPrivatePage() = journey("private-fling") {
        val privacy = bindings.incognito()
        try {
            privacy.set(true)
            openFirst()
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(pages.size - 5)
            compose.waitForIdle()
            assertFalse(first().read)
            assertEquals(0, first().wordCount)
        } finally {
            io { privacy.set(false).join() }
        }
        compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeUp(durationMillis = 150) }
        compose.waitUntil(10_000) { first().read && first().wordCount > 0 && checkpoint() != null }
    }

    private fun readingRows(includeSync: Boolean = false) = io {
        val sql = db.openHelper.readableDatabase
        val queries = listOf(
            "SELECT id,read,readProgress,readAnchorItemIndex,readAnchorItemOffset,firstReadAt,wordCount,downloadStatus FROM chapters",
            "SELECT id,lastReadAt FROM novels",
            "SELECT * FROM reading_history",
            "SELECT * FROM chapter_download_state",
            "SELECT * FROM reading_state_receipts",
            "SELECT * FROM kept_places",
        ) + sql.query("SELECT name FROM sqlite_master WHERE type='table' AND (name LIKE 'reading_checkpoint%' OR name LIKE 'reading_state%')").use {
            buildList { while (it.moveToNext()) add("SELECT * FROM " + it.getString(0)) }
        }
        val sync = if (includeSync) listOf(
            "SELECT * FROM sync_changes", "SELECT * FROM sync_outbox",
            "SELECT * FROM sync_chapter_states", "SELECT * FROM sync_resumes",
        ) else emptyList()
        (queries + sync).associateWith { query ->
            sql.query(query).use { cursor ->
                buildList { while (cursor.moveToNext()) add((0 until cursor.columnCount).map { cursor.getString(it) }) }
            }
        }
    }

    @Test fun privacySwitchKeepsOnlyPublicScrolls() = journey("private-switch") {
        val privacy = bindings.incognito()
        openFirst()
        swipe()
        compose.waitUntil(10_000) { first().readProgress > 0f }
        compose.waitForIdle()
        try {
            privacy.set(true)
            Thread.sleep(800)
            val before = first()
            swipe()
            compose.waitForIdle()
            Thread.sleep(800)
            assertEquals(before, first())
        } finally {
            io { privacy.set(false).join() }
        }
        val public = first()
        Thread.sleep(800)
        assertEquals(public, first())
        swipe()
        compose.waitUntil(10_000) { first().readProgress > public.readProgress }
    }

    @Test fun syncedProgressFractionRestoresParagraphWithoutWriteback() = journey("synced-progress-restore") {
        io { db.chapterDao().setReadAnchor(1, 0.6f, 0, 0) }
        assertNull(checkpoint())
        assertEquals(0.6f, first().readProgress, 0f)
        assertEquals(0, first().readAnchorItemIndex)
        assertEquals(0, first().readAnchorItemOffset)
        assertFalse(first().read)

        openDetail()
        // An unfinished chapter with synced progress is continued, not started.
        val continueLabel = context.getString(R.string.novel_continue_named, firstName)
        waitText(continueLabel)
        compose.onNodeWithText(continueLabel).performClick()
        // The paragraph that holds 60% of the letters.
        val expectedParagraph = paragraphs[(TextPlaces.of(pages).topFor(0.6) as TopOfPage.Text).ordinal].trim()
        waitText(expectedParagraph)
        compose.onNodeWithText(expectedParagraph).assertIsDisplayed()
        compose.waitForIdle()
        // An older saved position that worked is nothing to tell the reader about.
        compose.onNodeWithContentDescription(context.getString(R.string.action_close)).assertDoesNotExist()
        // Backing out without user scroll must not write back progress or invent a checkpoint.
        back()
        assertNull(checkpoint())
        assertEquals(0.6f, first().readProgress, 0f)
        assertEquals(0, first().readAnchorItemIndex)
        assertEquals(0, first().readAnchorItemOffset)
        assertFalse(first().read)
        snapshot("synced-progress-restore-passed")
    }

    @Test fun aChapterOnOneScreenIsReadOnceItWasShownAndLeft() = journey("one-screen") {
        val text = "Second chapter saved offline."
        fun second() = io { requireNotNull(db.chapterDao().getByUrl(1, "/integration/second")) }
        fun open() {
            scrollToChapter(secondName)
            compose.onNodeWithText(secondName).performClick()
            waitText(text)
        }
        openDetail()
        open()
        back()
        assertFalse("It only flashed past", second().read)
        open()
        Thread.sleep(3_500)
        compose.waitForIdle()
        assertFalse("Still open", second().read)
        back()
        compose.waitUntil(10_000) { second().read }
        assertEquals(1f, second().readProgress, 0f)
    }

    @Test fun goingToAFurtherPlaceNearTheEndIsNotReadingToTheEnd() = journey("further-place") {
        val offered = 0.97
        openFirst()
        io {
            db.openHelper.writableDatabase.execSQL(
                "INSERT INTO kept_places (chapterId, fraction, keptAt) VALUES (1, $offered, ${System.currentTimeMillis()})",
            )
            db.invalidationTracker.refreshVersionsAsync()
        }
        waitText(context.getString(R.string.reader_offer_further, 97))
        snapshot("further-place-offered")
        compose.onNodeWithText(context.getString(R.string.reader_offer_go_there)).performClick()
        // The end of the text shows now, below the place.
        waitText(context.getString(R.string.reader_next_chapter))
        compose.waitUntil(10_000) { first().readProgress > 0f }
        Thread.sleep(1_000)
        compose.waitForIdle()
        assertEquals(offered.toFloat(), first().readProgress, 0.0001f)
        assertFalse(first().read)

        // A move of the reader counts again.
        compose.onNode(hasScrollAction() and hasAnyDescendant(hasText("Integration paragraph", substring = true)))
            .performTouchInput { swipeDown(startY = height * 0.2f, endY = height * 0.85f, durationMillis = 600) }
        compose.waitUntil(10_000) { first().readProgress < offered }
        back()
    }

    @Test fun formattedOnlyDownloadShowsItsProseOffline() = journey("formatted-offline") {
        val formatted = listOf(NovelPage(8, PageContent.Text("", "<b>Moon &amp; stars</b>")))
        io { db.chapterDao().upsertContent(ChapterContentEntity(1, encodeChapterContent(formatted))) }
        openDetail()
        scrollToChapter(firstName)
        compose.onNodeWithText(firstName).performClick()
        waitText("Moon & stars")
        snapshot("formatted-offline")
        val history = bindings.openedHistory()
        io {
            history.delete(listOf(-1L))!!.await().getOrThrow()
            assertEquals(key.url, history.entries(excludeHidden = false).first().single().chapterUrl)
        }
    }

    @Test fun restoredEndDoesNotMarkReadUntilExplicitNextNavigation() = journey("completion") {
        io {
            val saved = RoomSavedChapterDao(db)
            val checkpoints = RoomReadingCheckpointDao(db, saved)
            val document = CanonicalDocument.fromPages(key, pages)
            val session = requireNotNull(checkpoints.register(requireNotNull(saved.readObserved(key).observation), document))
            assertTrue(checkpoints.commit(CheckpointCommand(session, 1, ReadingAnchor(key, document.logicalRevision, AnchorPosition.End))) is CheckpointCommit.Committed)
        }
        // End restore intentionally has no first paragraph to wait for.
        val route = "novel?pkg=$LOCAL_PKG&url=${Uri.encode(novelUrl)}&sourceId=$LOCAL_SOURCE_ID"
        activity = ActivityScenario.launch(Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_NAV_TARGET, route))
        waitText("Integration book")
        scrollToChapter(firstName)
        compose.onNodeWithText(firstName).performClick()
        val next = context.getString(R.string.reader_next_chapter)
        waitText(next); compose.waitForIdle()
        assertFalse(first().read); assertNull(first().firstReadAt); assertEquals(0f, first().readProgress, 0f)
        assertEquals(AnchorPosition.End, checkpoint()!!.position)
        compose.onNodeWithText(next).performClick()
        waitText("Second chapter saved offline.")
        compose.waitUntil(10_000) { first().read }
        assertNotNull(first().firstReadAt)
        assertEquals(1L, completionRecord().intentRevision); assertEquals(1, receipts())
        compose.waitUntil(10_000) { first().readProgress == 1f }
        assertFalse(io { requireNotNull(db.chapterDao().getByUrl(1, "/integration/second")).read })
        snapshot("completion-passed")
        back()
    }

    @Test fun visualCompletionNeedsFreshScrollAfterLayoutAndExplicitUnread() = journey("visual-completion") {
        openFirst()
        val list = compose.onNode(hasScrollToIndexAction())
        val error = context.getString(R.string.reader_completion_save_error)
        compose.waitUntil(10_000) { io { db.readingStateStorageDao().find(1) != null } && completionRecord().visual != null }
        val firstWriter = requireNotNull(completionRecord().visual).id
        swipe()
        list.performScrollToIndex(pages.size + 1)
        compose.waitForIdle()
        assertFalse(first().read)
        assertEquals(0, receipts())

        fun approachEnd() {
            // Far enough from the end that a tall screen has not reached it already.
            list.performScrollToIndex(pages.size - 6)
            repeat(5) {
                if (!first().read && compose.onAllNodesWithText(error).fetchSemanticsNodes().isEmpty()) swipe()
            }
        }
        approachEnd()
        compose.waitUntil(10_000) { first().read }
        val at = requireNotNull(first().firstReadAt)
        assertEquals(0L, completionRecord().intentRevision)
        assertEquals(1, receipts())

        list.performTouchInput { click(center) }
        val markUnread = context.getString(R.string.reader_mark_unread)
        compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(markUnread).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(markUnread).performClick()
        compose.waitUntil(10_000) { !first().read && completionRecord().visual?.id?.let { it != firstWriter } == true }
        assertEquals(1L, completionRecord().intentRevision)
        list.performScrollToIndex(0)
        list.performScrollToIndex(pages.size + 1)
        compose.waitForIdle()
        assertFalse(first().read)
        assertEquals(2, receipts())

        io {
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER integration_write_fault BEFORE UPDATE OF read ON chapters WHEN OLD.id=1 " +
                    "BEGIN SELECT RAISE(ABORT,'visual completion write failure'); END"
            )
        }
        approachEnd()
        waitText(error)
        val retryWriter = requireNotNull(completionRecord().visual).id
        compose.onNodeWithContentDescription(context.getString(R.string.action_close)).performClick()
        requireNotNull(activity).onActivity { it.onBackPressedDispatcher.onBackPressed() }
        waitText(context.getString(R.string.reader_exit_unsaved))
        compose.onNodeWithText(context.getString(R.string.reader_leave_without_saving)).assertIsDisplayed()
        assertEquals(retryWriter, completionRecord().visual?.id)
        assertFalse(first().read)
        assertEquals(2, receipts())
        snapshot("visual-completion-retry")
        io { db.openHelper.writableDatabase.execSQL("DROP TRIGGER integration_write_fault") }
        // Trying again finishes what Back started.
        compose.onNodeWithText(context.getString(R.string.action_retry)).performClick()
        waitText("Integration book")
        assertTrue(first().read)
        assertEquals(at, first().firstReadAt)
        assertEquals(1L, completionRecord().intentRevision)
        assertEquals(3, receipts())
        snapshot("visual-completion-passed")
        assertNull(completionRecord().visual)
    }

    @Test fun manualReadFailureRetriesExactCommandAndUnreadSurvivesReopen() = journey("manual-retry") {
        openFirst(); showReaderActions()
        io { db.openHelper.writableDatabase.execSQL("CREATE TRIGGER integration_write_fault BEFORE UPDATE OF read ON chapters WHEN OLD.id=1 BEGIN SELECT RAISE(ABORT,'completion write failure'); END") }
        compose.onNodeWithContentDescription(context.getString(R.string.reader_mark_read)).performClick()
        waitText(context.getString(R.string.reader_completion_save_error))
        assertFalse(first().read); assertNull(first().firstReadAt); assertEquals(0, receipts())
        assertEquals(0L, completionRecord().intentRevision)
        snapshot("manual-retry-error")
        io { db.openHelper.writableDatabase.execSQL("DROP TRIGGER integration_write_fault") }
        compose.onNodeWithText(context.getString(R.string.action_retry)).performClick()
        compose.waitUntil(10_000) { first().read }
        val firstReadAt = requireNotNull(first().firstReadAt)
        assertEquals(0L, firstReadAt % 1000); assertEquals(1L, completionRecord().intentRevision); assertEquals(1, receipts())
        compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(context.getString(R.string.reader_mark_unread)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(context.getString(R.string.reader_mark_unread)).performClick()
        compose.waitUntil(10_000) { !first().read }
        assertEquals(firstReadAt, first().firstReadAt); assertEquals(2L, completionRecord().intentRevision); assertEquals(2, receipts())
        assertEquals(0f, first().readProgress, 0f); assertNull(checkpoint())
        snapshot("manual-retry-passed")
        back(); activity!!.close(); activity = null; openFirst()
        assertFalse(first().read); assertEquals(firstReadAt, first().firstReadAt); assertEquals(2, receipts())
        back()
    }

    @Test fun librarySelectedNovelsUseGuardedCompletion() = journey("library-selected-novels") {
        val secondTitle = "Second selected book"
        val chapterDao = db.chapterDao()
        val sqlite = db.openHelper.writableDatabase
        val otherChapter = ChapterEntity(id = 5, novelId = 3, url = "/unselected", name = "Unselected chapter")
        io {
            db.novelDao().upsert(NovelEntity(id = 2, sourceId = LOCAL_SOURCE_ID, url = "local://second-selected", title = secondTitle, favorite = true))
            db.novelDao().upsert(NovelEntity(id = 3, sourceId = LOCAL_SOURCE_ID, url = "local://unselected", title = "Unselected book", favorite = true))
            chapterDao.insertAll(listOf(
                ChapterEntity(id = 3, novelId = 2, url = "/second/first", name = "Another first chapter", readProgress = 0.375f),
                ChapterEntity(id = 4, novelId = 2, url = "/second/second", name = "Another second chapter", firstReadAt = 42),
                otherChapter,
            ))
            sqlite.execSQL(
                "CREATE TRIGGER integration_write_fault BEFORE UPDATE OF read ON chapters WHEN OLD.id=4 " +
                    "BEGIN SELECT RAISE(ABORT,'later selected novel failed'); END"
            )
        }
        val secondBefore = io { chapterDao.getChaptersOnce(2) }
        val retry = context.getString(R.string.action_retry)
        val pairSelected = context.resources.getQuantityString(R.plurals.selection_count, 2, 2)

        fun selectPair() {
            compose.onNodeWithText("Integration book").performTouchInput { longClick() }
            compose.onNodeWithText(secondTitle).performClick()
            waitText(pairSelected)
        }

        // Ensure shared-ui Compose resources are packaged in APK assets, not only java_res.
        context.assets.open("composeResources/io.grimoire.ui.resources/values/strings.commonMain.cvr").use {
            assertTrue(it.read() >= 0)
        }

        activity = ActivityScenario.launch(Intent(context, MainActivity::class.java))
        waitText("Integration book")
        waitText(secondTitle)
        selectPair()
        compose.onNodeWithText(context.getString(R.string.library_mark_read)).performClick()

        waitText(retry)
        val firstCommitted = io { chapterDao.getChaptersOnce(1) }
        assertTrue(firstCommitted.all { it.read && it.firstReadAt != null })
        assertEquals(secondBefore, io { chapterDao.getChaptersOnce(2) })
        assertEquals(1L, completionRecord().intentRevision)
        assertEquals(1, receipts())
        assertEquals(listOf(otherChapter), io { chapterDao.getChaptersOnce(3) })

        io {
            sqlite.execSQL("DROP TRIGGER integration_write_fault")
            sqlite.execSQL(
                "CREATE TRIGGER integration_write_fault BEFORE UPDATE OF read ON chapters WHEN OLD.novelId=1 " +
                    "BEGIN SELECT RAISE(ABORT,'confirmed novel must not be written on retry'); END"
            )
        }
        compose.onNodeWithText(retry).performClick()
        compose.waitUntil(10_000) { io { chapterDao.getChaptersOnce(2).all { it.read } } }
        assertEquals(firstCommitted, io { chapterDao.getChaptersOnce(1) })
        assertEquals(1L, completionRecord().intentRevision)
        assertEquals(1, receipts())
        val secondCommitted = io { chapterDao.getChaptersOnce(2) }
        val secondFirstRead = requireNotNull(secondCommitted.single { it.id == 3L }.firstReadAt)
        assertEquals(
            secondBefore.map { it.copy(read = true, firstReadAt = it.firstReadAt ?: secondFirstRead) },
            secondCommitted,
        )
        assertEquals(listOf(otherChapter), io { chapterDao.getChaptersOnce(3) })

        io { sqlite.execSQL("DROP TRIGGER integration_write_fault") }
        selectPair()
        compose.onNode(hasText(context.getString(R.string.nav_more)) and hasClickAction()).performClick()
        waitText(context.getString(R.string.library_mark_unread))
        compose.onNodeWithText(context.getString(R.string.library_mark_unread)).performClick()
        compose.waitUntil(10_000) { io { (chapterDao.getChaptersOnce(1) + chapterDao.getChaptersOnce(2)).none { it.read } } }
        assertEquals(firstCommitted.map { it.copy(read = false) }, io { chapterDao.getChaptersOnce(1) })
        assertEquals(secondCommitted.map { it.copy(read = false) }, io { chapterDao.getChaptersOnce(2) })
        assertEquals(2L, completionRecord().intentRevision)
        assertEquals(2, receipts())
        assertEquals(listOf(otherChapter), io { chapterDao.getChaptersOnce(3) })
        snapshot("library-selected-novels-passed")
    }

    @Test fun partialWordCountRetryPreservesLaterExplicitUnread() = journey("completion-partial") {
        io {
            db.chapterDao().insertAll(listOf(ChapterEntity(id=3, novelId=1, url="/integration/backfill", name="Backfill chapter",
                chapterNumber=3f, read=true, firstReadAt=42, downloadStatus=2)))
            db.chapterDao().upsertContent(ChapterContentEntity(3, encodeChapterContent(pages)))
        }
        openFirst(); showReaderActions()
        io { db.openHelper.writableDatabase.execSQL("CREATE TRIGGER integration_write_fault BEFORE UPDATE OF wordCount ON chapters WHEN OLD.id=3 BEGIN SELECT RAISE(ABORT,'word count failure'); END") }
        compose.onNodeWithContentDescription(context.getString(R.string.reader_mark_read)).performClick()
        val markUnread = context.getString(R.string.reader_mark_unread)
        compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(markUnread).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(first().read); val acceptedAt = first().firstReadAt
        assertEquals(1L, completionRecord().intentRevision); assertEquals(1, receipts())
        compose.onNodeWithContentDescription(markUnread).performClick()
        compose.waitUntil(10_000) { !first().read && receipts() == 2 }
        assertEquals(acceptedAt, first().firstReadAt); assertEquals(2L, completionRecord().intentRevision)
        compose.waitForIdle()
        // The read flag is saved. Statistics that are behind are no reason to interrupt.
        val close = context.getString(R.string.action_close)
        compose.onNodeWithContentDescription(close).assertDoesNotExist()
        assertEquals(0, io { db.chapterDao().getByUrl(1, "/integration/backfill")!!.wordCount })
        snapshot("completion-partial-error")
        io { db.openHelper.writableDatabase.execSQL("DROP TRIGGER integration_write_fault") }
        // It is caught up without being asked, at most 30 seconds after the last failure.
        compose.waitUntil(45_000) { io { db.chapterDao().getByUrl(1,"/integration/backfill")!!.wordCount > 0 } }
        compose.waitForIdle()
        assertFalse(first().read); assertEquals(acceptedAt, first().firstReadAt)
        assertEquals(2L, completionRecord().intentRevision); assertEquals(2, receipts())
        compose.onNodeWithContentDescription(context.getString(R.string.reader_mark_read)).assertExists()
        assertEquals(0f, first().readProgress, 0f); assertNull(checkpoint())
        snapshot("completion-partial-passed"); back()
    }

    @Test fun detailSelectedChaptersUseGuardedCompletion() = journey("detail-selected-chapters") {
        val unselected = ChapterEntity(id = 3, novelId = 1, url = "/integration/unselected", name = "Unselected chapter",
            chapterNumber = 3f, read = true, firstReadAt = 42)
        io {
            val chapters = db.chapterDao()
            val first = requireNotNull(chapters.getByUrl(1, key.url))
            val second = requireNotNull(chapters.getByUrl(1, "/integration/second"))
            val downloaded = ChapterDownloadStatus.DOWNLOADED.ordinal
            chapters.upsertAll(listOf(
                first.copy(downloadStatus = downloaded),
                second.copy(read = true, firstReadAt = 24, readProgress = 0.5f, downloadStatus = downloaded),
            ))
            chapters.insertAll(listOf(unselected))
        }
        fun chapterRows() = io { db.chapterDao().getChapterMetadataOnce(1) }

        openDetail()
        val before = chapterRows()
        val expected = before.map { if (it.id == 2L) it.copy(read = false) else it }

        scrollToChapter(firstName)
        clearMainButton()
        compose.onNodeWithText(firstName).performTouchInput { longClick() }
        compose.onNodeWithText(context.getString(R.string.action_select_all)).assertExists()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(secondName))
        compose.onNodeWithText(secondName).performClick()
        val sql = db.openHelper.writableDatabase
        io { sql.execSQL("CREATE TRIGGER integration_write_fault BEFORE UPDATE OF read ON chapters WHEN NEW.id=2 BEGIN SELECT RAISE(ABORT,'selected chapter write failure'); END") }
        val markUnread = context.getString(R.string.novel_mark_unread)
        compose.onNode(hasText(context.getString(R.string.action_more)) and hasClickAction()).performClick()
        waitText(markUnread)
        compose.onNode(hasText(markUnread) and hasClickAction()).performClick()

        val saveError = context.getString(R.string.reader_completion_save_error)
        waitText(saveError)
        assertEquals(before, chapterRows())
        assertEquals(0, receipts())
        snapshot("detail-selected-chapters-save-error")

        io { sql.execSQL("DROP TRIGGER integration_write_fault") }
        compose.onNodeWithText(context.getString(R.string.action_retry)).performClick()
        compose.waitUntil(10_000) { chapterRows() == expected }
        compose.waitUntil(10_000) { compose.onAllNodesWithText(saveError).fetchSemanticsNodes().isEmpty() }
        assertEquals(1L, completionRecord().intentRevision)
        assertEquals(1, receipts())
        assertNull(checkpoint())
        snapshot("detail-selected-chapters-passed")
    }

    @Test fun detailMarkAllRetriesAtomicWriteThenCatchesUpWordCountsQuietly() = journey("detail-mark-all") {
        val hidden = ChapterEntity(id = 3, novelId = 1, url = "/integration/locked", name = "Locked chapter",
            chapterNumber = 3f, locked = true, readProgress = 0.25f, readAnchorItemIndex = 4, readAnchorItemOffset = 12)
        val unrelated = hidden.copy(id = 4, novelId = 2, url = "/integration/other")
        io {
            // Just opened, so that the prune an earlier journey's onStop starts late does not take it.
            db.novelDao().upsert(NovelEntity(id = 2, sourceId = LOCAL_SOURCE_ID, url = "local://other", title = "Other", lastAccessedAt = System.currentTimeMillis()))
            db.chapterDao().insertAll(listOf(hidden, unrelated))
        }
        val sql = db.openHelper.writableDatabase
        fun selectedRows() = io { db.chapterDao().getChapterMetadataOnce(1) }
        fun menuAction(action: Int) {
            compose.onNodeWithContentDescription(context.getString(R.string.action_more_actions)).performClick()
            compose.onNodeWithText(context.getString(action)).performClick()
        }
        openDetail()
        scrollToChapter(firstName)
        val before = selectedRows()
        io { sql.execSQL("CREATE TRIGGER integration_write_fault BEFORE UPDATE OF read ON chapters WHEN NEW.id=2 BEGIN SELECT RAISE(ABORT,'atomic bulk failure'); END") }
        menuAction(R.string.novel_mark_all_read)
        waitText(context.getString(R.string.reader_completion_save_error))
        assertEquals(before, selectedRows())
        assertEquals(0, receipts())
        snapshot("detail-mark-all-save-error")

        io {
            sql.execSQL("DROP TRIGGER integration_write_fault")
            sql.execSQL("CREATE TRIGGER integration_write_fault BEFORE UPDATE OF wordCount ON chapters WHEN NEW.id=1 BEGIN SELECT RAISE(ABORT,'bulk word count failure'); END")
        }
        compose.onNodeWithText(context.getString(R.string.action_retry)).performClick()
        compose.waitUntil(10_000) { selectedRows().take(2).all { it.read } && receipts() == 1 }
        // The chapters are read. Statistics that are behind are no reason to interrupt.
        val retryLabel = context.getString(R.string.action_retry)
        compose.waitUntil(10_000) { compose.onAllNodesWithText(retryLabel).fetchSemanticsNodes().isEmpty() }
        compose.waitForIdle()
        compose.onNodeWithText(retryLabel).assertDoesNotExist()
        val committed = selectedRows()
        val firstReadAt = requireNotNull(committed.first().firstReadAt)
        assertEquals(0L, firstReadAt % 1000)
        assertEquals(before.map { it.copy(read = true, firstReadAt = firstReadAt) }, committed)
        assertEquals(1L, completionRecord().intentRevision)
        assertEquals(1, receipts())
        snapshot("detail-mark-all-word-counts-behind")

        io {
            sql.execSQL("DROP TRIGGER integration_write_fault")
            sql.execSQL("CREATE TRIGGER integration_write_fault BEFORE UPDATE OF read ON chapters BEGIN SELECT RAISE(ABORT,'unexpected read rewrite'); END")
        }
        // They are caught up without being asked, at most 30 seconds after the last failure.
        compose.waitUntil(45_000) { selectedRows().take(2).all { it.wordCount > 0 } }
        compose.waitForIdle()
        assertEquals(1L, completionRecord().intentRevision)
        assertEquals(1, receipts())
        val backfilled = selectedRows()
        io { sql.execSQL("DROP TRIGGER integration_write_fault") }
        menuAction(R.string.novel_mark_all_unread)
        compose.waitUntil(10_000) { selectedRows().none { it.read } }
        assertEquals(backfilled.map { it.copy(read = false) }, selectedRows())
        assertEquals(listOf(unrelated), io { db.chapterDao().getChapterMetadataOnce(2) })
        assertEquals(2L, completionRecord().intentRevision)
        assertEquals(2, receipts())
        assertNull(checkpoint())
        snapshot("detail-mark-all-passed")
    }

    @Test fun updatesSelectedEntriesUseGuardedCompletion() = journey("updates-selected-completion") {
        val otherNovelUrl = "local://updates-other"
        val crossNovel = ChapterEntity(
            id = 3, novelId = 2, url = "/updates/cross-novel", name = "Cross-novel chapter",
            readProgress = 0.25f, readAnchorItemIndex = 3, readAnchorItemOffset = 8,
        )
        val missingUrl = "/updates/missing"
        val laterChapter = ChapterEntity(id = 4, novelId = 1, url = missingUrl, name = "Chapter added after selection")
        val selectedLabel = "Selected chapter entry"
        val duplicateLabel = "Duplicate chapter entry"
        val missingLabel = "Unavailable chapter entry"
        val otherLabel = "Selected entry in another novel"
        val foundAt = System.currentTimeMillis()
        fun entry(id: Long, url: String, label: String, novelId: Long = 1) = LibraryUpdateEntity(
            id = id,
            novelId = novelId,
            sourcePackage = LOCAL_PKG,
            novelUrl = if (novelId == 1L) novelUrl else otherNovelUrl,
            novelTitle = if (novelId == 1L) "Integration book" else "Other updates novel",
            chapterUrl = url,
            chapterName = label,
            chapterId = when (url) {
                key.url -> 1L
                crossNovel.url -> 3L
                "/integration/second" -> 2L
                else -> null
            },
            foundAt = foundAt - id * 1000,
        )
        val unselected = io {
            // Both seeded chapters already have saved bodies. Give them a settled status before startup recovery.
            db.chapterDao().setDownloadStatusBatch(listOf(1L, 2L), ChapterDownloadStatus.DOWNLOADED.ordinal)
            db.novelDao().upsert(
                NovelEntity(id = 2, sourceId = LOCAL_SOURCE_ID, url = otherNovelUrl, title = "Other updates novel", lastAccessedAt = System.currentTimeMillis()),
            )
            db.chapterDao().insertAll(listOf(crossNovel))
            val second = requireNotNull(db.chapterDao().getByUrl(1, "/integration/second"))
            db.libraryUpdateDao().insertAll(listOf(
                entry(1, key.url, selectedLabel),
                entry(2, key.url, duplicateLabel),
                entry(3, missingUrl, missingLabel),
                entry(4, crossNovel.url, otherLabel, novelId = 2),
                entry(5, second.url, "Unselected chapter entry"),
            ))
            second
        }
        val untouchedFirst = first()
        fun secondNovelChapter() = io { requireNotNull(db.chapterDao().getByUrl(2, crossNovel.url)) }
        activity = ActivityScenario.launch(
            Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_NAV_TARGET, NAV_TARGET_UPDATES),
        )
        // Chapters of one novel on one day share a row, which opens in place.
        waitText("Other updates novel")
        val list = logList()
        list.performScrollToNode(hasText("Integration book"))
        compose.onNodeWithText("Integration book").performClick()
        waitText(selectedLabel)
        // One chapter that the log has twice is one line, and stands for both entries.
        compose.onNodeWithText(duplicateLabel).assertDoesNotExist()
        fun select(label: String, begin: Boolean = false) {
            list.performScrollToNode(hasText(label))
            val row = compose.onNodeWithText(label)
            if (begin) row.performTouchInput { longClick(center) } else row.performClick()
        }
        val markRead = context.getString(R.string.library_mark_read)
        val markUnread = context.getString(R.string.library_mark_unread)
        val error = context.getString(R.string.reader_completion_save_error)
        fun markSelection(label: String) {
            val action = hasText(label) and hasClickAction()
            compose.waitUntil(10_000) { compose.onAllNodes(action).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(action).performClick()
        }

        io {
            db.openHelper.writableDatabase.execSQL(
                """CREATE TRIGGER integration_write_fault BEFORE UPDATE OF read ON chapters
                    WHEN OLD.id=3 BEGIN SELECT RAISE(ABORT,'updates batch write failure'); END""",
            )
        }
        select(selectedLabel, begin = true)
        select(missingLabel)
        select(otherLabel)
        markSelection(markRead)
        waitText(error)
        assertEquals(untouchedFirst, first())
        assertEquals(crossNovel, secondNovelChapter())
        assertEquals(0, receipts())
        snapshot("updates-selected-completion-error")

        io {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER integration_write_fault")
            db.chapterDao().insertAll(listOf(laterChapter))
        }
        compose.onNodeWithText(context.getString(R.string.action_retry)).performClick()
        compose.waitUntil(10_000) { first().read && secondNovelChapter().read }
        val at = requireNotNull(first().firstReadAt)
        val otherAt = requireNotNull(secondNovelChapter().firstReadAt)
        assertEquals(1L, completionRecord().intentRevision)
        assertEquals(1, receipts())
        assertEquals(crossNovel.copy(read = true, firstReadAt = otherAt), secondNovelChapter())
        assertEquals(laterChapter, io { db.chapterDao().getByUrl(1, missingUrl) })
        assertNull(io { db.readingStateStorageDao().find(laterChapter.id) })
        assertEquals(unselected, io { db.chapterDao().getByUrl(1, unselected.url) })
        compose.waitUntil(10_000) { compose.onAllNodesWithText(error).fetchSemanticsNodes().isEmpty() }

        select(selectedLabel, begin = true)
        select(otherLabel)
        markSelection(context.getString(R.string.nav_more))
        markSelection(markUnread)
        compose.waitUntil(10_000) { !first().read && !secondNovelChapter().read }
        assertEquals(at, first().firstReadAt)
        assertEquals(crossNovel.copy(firstReadAt = otherAt), secondNovelChapter())
        assertEquals(2L, completionRecord().intentRevision)
        assertEquals(2, receipts())
        assertEquals(unselected, io { db.chapterDao().getByUrl(1, unselected.url) })
        compose.waitForIdle()
        snapshot("updates-selected-completion-passed")
    }

    @Test fun librarySearchKeepsResultsAndSelectionAfterRecreation() = journey("library-search") {
        val screen = ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java))
        activity = screen
        waitText("Integration book")
        compose.onNodeWithContentDescription(context.getString(R.string.action_search)).performClick()
        waitFor(hasSetTextAction())
        val field = compose.onNode(hasSetTextAction())
        field.performTextInput("Integrati")
        val selection = androidx.compose.ui.text.TextRange(5)
        field.performTextInputSelection(selection)
        assertEquals(selection, field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        screen.recreate()
        waitFor(hasSetTextAction())
        field.assertTextEquals("Integrati")
        waitText("Integration book")
        assertEquals(selection, field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        field.performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        field.performTextInput("X")
        field.assertTextEquals("IntegXrati")
    }

    @Test fun searchedSettingIsTintedUntilItsPageHasShownIt() = journey("search-highlight") {
        activity = ActivityScenario.launch(Intent(context, MainActivity::class.java))
        val more = context.getString(R.string.nav_more)
        waitText(more)
        compose.onNode(hasText(more) and hasClickAction()).performClick()
        val search = context.getString(R.string.settings_search)
        waitText(search)
        compose.onNodeWithText(search).performClick()
        // The last row of a long page, which has to scroll there.
        val wanted = context.getString(R.string.reader_settings_hide_images)
        compose.waitUntil(10_000) { compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasSetTextAction()).performTextInput(wanted)
        val result = hasText(wanted) and hasClickAction() and !hasSetTextAction()
        compose.waitUntil(10_000) { compose.onAllNodes(result).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(result).performClick()

        val neighbor = context.getString(R.string.reader_settings_novel_progress)
        waitText(neighbor)
        fun edge(row: String) = compose.onNodeWithText(row).captureToImage().run { toPixelMap()[2, height / 2] }
        fun tinted() = runCatching { edge(wanted) != edge(neighbor) }.getOrDefault(false)
        compose.waitUntil(10_000) { tinted() }
        compose.onNodeWithText(wanted).assertIsDisplayed()
        compose.waitUntil(10_000) { !tinted() }
        compose.onNodeWithText(wanted).assertIsDisplayed()
        assertEquals(edge(neighbor), edge(wanted))

        requireNotNull(activity).onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntil(10_000) { compose.onAllNodes(hasSetTextAction() and hasText(wanted)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(result).assertIsDisplayed()
        snapshot("search-highlight-passed")
    }

    @Test fun nextChapterAtTheEndIsClearOfTheBarAtLargeText() = journey("next-chapter-clear") {
        val scale = shell("settings get system font_scale").takeIf { it.toFloatOrNull() != null } ?: "1.0"
        shell("settings put system font_scale 2.0")
        try {
            openFirst()
            val next = context.getString(R.string.reader_next_chapter)
            val onPage = hasAnyAncestor(hasScrollToIndexAction())
            val button = hasText(next) and hasClickAction()
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(button)
            repeat(3) { compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeUp(durationMillis = 300) } }
            if (compose.onAllNodes(button and !onPage).fetchSemanticsNodes().isEmpty()) {
                compose.onNodeWithText(paragraphs.last().trim()).performTouchInput { click(center) }
            }
            compose.waitUntil(10_000) { compose.onAllNodes(button and !onPage).fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            val end = compose.onNode(button and onPage).fetchSemanticsNode().boundsInRoot
            val bar = compose.onNode(button and !onPage).fetchSemanticsNode().boundsInRoot
            assertTrue("The button ends at ${end.bottom}, the bar starts at ${bar.top}", end.bottom <= bar.top)
            // Its label is whole too: no word is cut or broken in two.
            val label = mutableListOf<TextLayoutResult>()
            compose.onNode(hasText(next) and !onPage and !hasClickAction(), useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(label) }
            assertFalse(label.single().hasVisualOverflow)
            assertEquals(next.split(" ").size, label.single().lineCount)
            snapshot("next-chapter-clear-passed")
            compose.onNode(button and onPage).performClick()
            waitText("Second chapter saved offline.")
        } finally {
            shell("settings put system font_scale $scale")
        }
    }

    @Test fun reviewShowsOnlySavedCopiesAndDeletesOneOrAll() = journey("review") {
        val title = "The Lantern Keeper"
        val first = "A light in the fog"
        val dusk = "A ship at dusk"
        val saved = "At daybreak the fog lifted. Where the lighthouse had stood, Mara found a single lantern."
        io {
            db.openHelper.writableDatabase.execSQL("UPDATE novels SET title=? WHERE id=1", arrayOf(title))
            db.chapterDao().setIdentity(1, key.url, "The harbour", 1f)
            db.chapterDao().setIdentity(2, "/integration/second", "The voyage", 2f)
        }
        val route = "novel?pkg=$LOCAL_PKG&url=${Uri.encode(novelUrl)}&sourceId=$LOCAL_SOURCE_ID"
        activity = ActivityScenario.launch(Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_NAV_TARGET, route))
        waitText("The harbour")
        compose.onNodeWithText("The harbour").assertIsDisplayed()
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        snapshot("book")
        fun label(n: Int) = context.getString(R.string.review_saved, n)
        compose.onNodeWithText(label(2)).assertDoesNotExist()
        io {
            db.withTransaction {
                val book = requireNotNull(db.novelDao().getById(1))
                val mark = ChapterEntity(id = 3, novelId = 1, url = "/gate", name = dusk, chapterNumber = 4f, read = true)
                val text = mark.copy(id = 4, name = first, chapterNumber = 3f, read = false,
                    readProgress = .6f, downloadStatus = ChapterDownloadStatus.DOWNLOADED.ordinal)
                db.chapterDao().insertAll(listOf(mark, text))
                val pages = listOf(saved, "She wiped the salt from its glass. A line of small letters ran round the base.",
                    "She turned the brass ring until the letters spelled the name of her ship.")
                db.chapterDao().upsertContent(ChapterContentEntity(4,
                    encodeChapterContent(pages.mapIndexed { i, prose -> NovelPage(i, PageContent.Text(prose)) })))
                db.setAside(book, mark, mark.asStoredRow(), Reason.SHARED, 1)
                db.setAside(book, text, text.asStoredRow(), Reason.SAVED, 1)
                db.chapterDao().deleteByIds(listOf(3, 4))
            }
        }
        waitText(label(2))
        compose.onNodeWithText(label(2)).performScrollTo().assertIsDisplayed()
        compose.waitForIdle()
        snapshot("book-review")
        compose.onNodeWithText(label(2)).performClick()
        waitText(dusk)
        compose.waitForIdle()
        snapshot("review-list")
        compose.onNodeWithText(context.getString(R.string.action_open)).performClick()
        waitText(saved)
        compose.waitForIdle()
        snapshot("review-text")
        compose.onNodeWithText(context.getString(R.string.action_close)).performClick()
        waitText(dusk)
        val delete = context.getString(R.string.action_delete)
        compose.onAllNodesWithText(delete)[0].performClick()
        waitText(context.getString(R.string.review_delete_one, first))
        compose.onAllNodesWithText(delete).onLast().performClick()
        waitText(label(1))
        compose.onNodeWithText(first).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.review_delete_all)).performClick()
        waitText(context.getString(R.string.review_delete_question))
        compose.onAllNodesWithText(delete).onLast().performClick()
        waitGone(label(1))
        compose.waitForIdle()
        snapshot("book-cleared")
        assertEquals(0L, io { db.chapterProtectionDao().bodyBytes(1) })
        assertEquals(2, io { db.chapterDao().getChapterMetadataOnce(1).size })
    }

    @Test fun updatesAndHistoryOpenTheBoundSibling() = journey("bound-sibling") {
        io {
            db.chapterDao().setIdentity(2, key.url, secondName, 2f)
            db.libraryUpdateDao().insertAll(listOf(LibraryUpdateEntity(
                novelId = 1, sourcePackage = LOCAL_PKG, novelUrl = novelUrl, novelTitle = "Integration book",
                chapterId = 2, chapterUrl = key.url, chapterName = secondName, chapterNumber = 2f,
                foundAt = System.currentTimeMillis(),
            )))
        }
        activity = ActivityScenario.launch(
            Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_NAV_TARGET, NAV_TARGET_UPDATES),
        )
        fun openSecond() {
            waitText("Integration book")
            compose.onNodeWithText("Integration book").performClick()
            waitText("Second chapter saved offline.")
            compose.onNodeWithText("Integration paragraph", substring = true).assertDoesNotExist()
        }
        openSecond()
        compose.waitUntil(10_000) { io { db.readingHistoryDao().latestForNovel(1).first()?.chapterId == 2L } }
        activity?.close()
        openHistory()
        openSecond()
    }

    @Test fun unboundUpdateCannotOpenALaterOwnerOfItsAddress() = journey("missing-update") {
        io {
            db.chapterDao().setIdentity(2, key.url, secondName, 2f)
            db.libraryUpdateDao().insertAll(listOf(LibraryUpdateEntity(
                novelId = 1, sourcePackage = LOCAL_PKG, novelUrl = novelUrl, novelTitle = "Integration book",
                chapterUrl = key.url, chapterName = "An earlier chapter", chapterNumber = 3f,
                foundAt = System.currentTimeMillis(),
            )))
        }
        activity = ActivityScenario.launch(
            Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_NAV_TARGET, NAV_TARGET_UPDATES),
        )
        waitText("Integration book")
        compose.onNodeWithText("Integration book").performTouchInput { click(center) }
        // On a small screen the second row is below the visible list.
        scrollToChapter(secondName)
        assertNull(io { db.readingHistoryDao().latestForNovel(1).first() })
    }

    @Test fun privateAndFailedOpensRespectOrderedHistoryClear() = journey("opened-history") {
        val incognito = bindings.incognito()
        val history = bindings.openedHistory()
        val secondUrl = "/integration/second"
        io { db.chapterDao().deleteContent(2) }
        try {
            incognito.set(true)
            openFirst()
            // A no-op delete is an ordering barrier for any prior accepted write.
            io { history.delete(listOf(-1L))!!.await().getOrThrow() }
            assertTrue(io { history.entries(excludeHidden = false).first().isEmpty() })
            back()
        } finally {
            io { incognito.set(false).join() }
            assertFalse(incognito.enabled.value)
        }

        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(secondName))
        clearMainButton()
        compose.onNodeWithText(secondName).performClick()
        // A book of this device needs no connection, so the reader does not blame a missing one.
        waitText(context.getString(R.string.error_source_not_available))
        // A chapter that fails to load must not enter reading history or become the Continue place.
        io { history.delete(listOf(-1L))!!.await().getOrThrow() }
        assertTrue(io { history.entries(excludeHidden = false).first().isEmpty() })
        // Once content is available and the reader taps Try again, showing it records history.
        io {
            db.chapterDao().upsertContent(
                ChapterContentEntity(2, encodeChapterContent(listOf(NovelPage(0, PageContent.Text("Second chapter saved offline."))))),
            )
        }
        compose.onNodeWithText(context.getString(R.string.action_retry)).performClick()
        waitText("Second chapter saved offline.")
        val accepted = io {
            history.delete(listOf(-1L))!!.await().getOrThrow()
            history.entries(excludeHidden = false).first().single()
        }
        assertEquals(secondUrl, accepted.chapterUrl)
        assertEquals(secondName, accepted.chapterName)
        assertEquals(LOCAL_PKG, accepted.sourcePackage)
        val oldChapter = first()
        back()
        activity!!.close()
        openHistory()
        waitText(context.getString(R.string.novel_chapter_number, "2"))

        val rejectedBody = io { requireNotNull(db.chapterDao().getByUrl(1, secondUrl)) }
        val releaseOpen = CompletableDeferred<ChapterEntity>()
        val queued = history.open(LOCAL_PKG, false, accepted.openedAt + 1) { releaseOpen.await() }!!
        try {
            clearHistory(R.string.history_clear_reading, R.string.history_clear_reading_title)
        } finally {
            releaseOpen.complete(rejectedBody)
        }
        io { queued.await().getOrThrow() }
        waitText(context.getString(R.string.history_reading_empty))
        assertTrue(io { history.entries(excludeHidden = false).first().isEmpty() })
        assertEquals(oldChapter, first())
        assertEquals(rejectedBody, io { db.chapterDao().getByUrl(1, secondUrl) })
        snapshot("opened-history-passed")
    }

    private fun openHistory() {
        activity = ActivityScenario.launch(Intent(context, MainActivity::class.java))
        for (label in listOf(R.string.nav_more, R.string.more_history)) {
            val text = context.getString(label)
            waitText(text)
            compose.onNode(hasText(text) and hasClickAction()).performClick()
        }
        waitText(context.getString(R.string.history_browsing))
    }
    private fun clearHistory(@StringRes action: Int, @StringRes question: Int) {
        val clear = context.getString(action)
        compose.onNodeWithContentDescription(context.getString(R.string.action_more_actions)).performClick()
        waitText(clear)
        compose.onNodeWithText(clear).assertIsEnabled().performClick()
        waitText(context.getString(question))
        // The menu closes first, so that only the button of the dialog has this text.
        compose.waitForIdle()
        compose.onNodeWithText(clear).performClick()
        compose.waitForIdle()
    }
    /** The list of Updates, History or Downloads, not the pages around it. */
    private fun logList() = compose.onNode(
        hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange),
    )
    private fun textColor(text: String): Color {
        val result = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(result) }
        return result.single().layoutInput.style.color
    }
    private fun tab(@StringRes label: Int) =
        hasText(context.getString(label)) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
    private fun waitFor(matcher: SemanticsMatcher) =
        compose.waitUntil(30_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    private fun waitGone(text: String) =
        compose.waitUntil(30_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isEmpty() }

    /** Four chapters of a novel whose source is not installed: read, unread twice, and locked. */
    private fun seedGroup(status: ChapterDownloadStatus = ChapterDownloadStatus.NONE) = io {
        db.novelDao().upsert(NovelEntity(id = 2, sourceId = 5, url = "/group", title = "Group novel", favorite = true, notifyOnNewChapters = true))
        db.chapterDao().insertAll((10L..13L).map {
            ChapterEntity(
                id = it, novelId = 2, url = "/group/$it", name = "Part $it", chapterNumber = it.toFloat(),
                read = it == 10L, locked = it == 13L, downloadStatus = if (it == 13L) 0 else status.ordinal,
            )
        })
    }
    private fun groupStatuses() = io { db.chapterDao().getChapterMetadataOnce(2).sortedBy { it.id }.map { it.downloadStatus } }

    @Test fun updatesRowOpensInPlaceAndDownloadsWhatIsMissing() = journey("updates-row") {
        seedGroup()
        val now = System.currentTimeMillis()
        io {
            db.chapterDao().setDownloadStatusBatch(listOf(1L, 2L), ChapterDownloadStatus.DOWNLOADED.ordinal)
            db.openHelper.writableDatabase.execSQL("UPDATE chapters SET read = 1 WHERE id = 1")
            fun entry(novel: Long, pkg: String, title: String, chapter: ChapterEntity) = LibraryUpdateEntity(
                novelId = novel, sourcePackage = pkg, novelUrl = if (novel == 1L) novelUrl else "/group", novelTitle = title,
                chapterUrl = chapter.url, chapterName = chapter.name, chapterNumber = chapter.chapterNumber, foundAt = now, chapterId = chapter.id,
            )
            db.libraryUpdateDao().insertAll(
                db.chapterDao().getChapterMetadataOnce(2).map { entry(2, "a.source", "Group novel", it) } +
                    entry(1, LOCAL_PKG, "Integration book", first()),
            )
        }
        activity = ActivityScenario.launch(
            Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_NAV_TARGET, NAV_TARGET_UPDATES),
        )
        // A novel with notifications gives the page its switch, which begins on that part.
        waitFor(tab(R.string.novel_notifications_on))
        compose.onNode(tab(R.string.novel_notifications_on)).assertIsSelected()
        compose.onNodeWithText("Integration book").assertDoesNotExist()
        compose.onNode(tab(R.string.updates_tab_all)).assertIsNotSelected().performClick()
        waitText("Integration book")
        compose.onNode(tab(R.string.updates_tab_all)).assertIsSelected()

        val unread = hasContentDescription(context.getString(R.string.log_unread))
        val group = hasText("Group novel") and hasText(context.getString(R.string.log_chapter_range, "10", "13"))
        compose.onNode(group and unread).assertExists()
        compose.onNode(hasText("Integration book") and unread).assertDoesNotExist()
        assertNotEquals(textColor("Group novel"), textColor("Integration book"))

        compose.onNode(group).performClick()
        waitText("Part 11")
        logList().performScrollToNode(hasText("Part 13"))
        compose.onNode(hasText("Part 13") and unread).assertExists()
        logList().performScrollToNode(hasText("Part 10"))
        compose.onNode(hasText("Part 10") and unread).assertDoesNotExist()
        activity!!.recreate()
        waitText("Part 11")
        compose.onNode(tab(R.string.updates_tab_all)).assertIsSelected()
        logList().performScrollToNode(group)
        compose.onNode(group).performClick()
        waitGone("Part 11")

        // Selecting swaps the switch for the actions, and back.
        compose.onNode(group).performTouchInput { longClick() }
        waitText(context.getString(R.string.updates_delete_from_log))
        compose.onNode(group).assertIsSelected()
        compose.waitUntil(10_000) { compose.onAllNodes(tab(R.string.updates_tab_all)).fetchSemanticsNodes().isEmpty() }
        requireNotNull(activity).onActivity { it.onBackPressedDispatcher.onBackPressed() }
        waitFor(tab(R.string.updates_tab_all))

        // The other row is saved, so one button is left. Without its source the download fails.
        compose.onNodeWithContentDescription(context.getString(R.string.library_download)).performClick()
        val failed = ChapterDownloadStatus.ERROR.ordinal
        compose.waitUntil(30_000) { groupStatuses() == listOf(failed, failed, failed, ChapterDownloadStatus.NONE.ordinal) }
        waitFor(hasContentDescription(context.getString(R.string.chapter_download_failed_retry)))
        snapshot("updates-row-passed")
    }

    @Test fun theFinalListItsNewsAndAutomaticDownloadCommitTogether() = io {
        val novel = NovelEntity(
            id = 2, sourceId = 42, url = "book", title = "Book", favorite = true,
            status = NovelStatus.ONGOING.ordinal, autoDownloadNewChapters = true,
        )
        db.novelDao().upsert(novel)
        db.chapterDao().insertAll(listOf(ChapterEntity(id = 3, novelId = 2, url = "one", name = "One")))
        val lists = bindings.chapterLists()
        val fetched = listOf(Chapter(url = "one", name = "One"), Chapter(url = "two", name = "Two"))
        suspend fun refresh(stop: Boolean) = lists.requests.fetch(novel.sourceId, novel.url) { request ->
            lists.refresh(request, novel.id, "source", fetched, status = NovelStatus.COMPLETED) { news ->
                bindings.libraryUpdater().recordNews(novel, "source", news, true)
                if (stop) error("Interrupted")
            }
        }
        // A manual response arriving after relock may not commit the ending. A worker can.
        db.categoryDao().upsert(CategoryEntity(id = 7, name = "Private", isHidden = true))
        db.novelDao().updateCategory(novel.id, 7)
        lists.requests.fetch(novel.sourceId, novel.url) { request ->
            lists.refresh(request, novel.id, "source", fetched, status = NovelStatus.COMPLETED,
                allowHidden = { false }) { error("Relocked response was applied") }
        }
        assertEquals(novel.status, db.novelDao().getById(2)?.status)
        assertNull(db.chapterDao().getByUrl(2, "two"))
        assertEquals("Interrupted", runCatching { refresh(true) }.exceptionOrNull()?.message)
        assertEquals(novel.status, db.novelDao().getById(2)?.status)
        assertNull(db.chapterDao().getByUrl(2, "two"))
        assertTrue(db.libraryUpdateDao().noticesAfter(0).isEmpty())
        refresh(false)
        refresh(false)
        assertEquals(NovelStatus.COMPLETED.ordinal, db.novelDao().getById(2)?.status)
        val notice = db.libraryUpdateDao().noticesAfter(0).single()
        assertTrue(db.libraryUpdateDao().getAll(excludeHidden = true).first().isEmpty())
        db.libraryUpdateDao().deleteByIds(listOf(notice.id), unlocked = false)
        db.libraryUpdateDao().clearAll(unlocked = false)
        assertEquals(listOf(notice), db.libraryUpdateDao().noticesAfter(0))
        assertEquals(1, db.chapterDao().getByUrl(2, "two")?.downloadStatus)
        db.chapterDao().cancelAllQueuedDownloads()
        Unit
    }

    @Test fun aBadDownloadDoesNotBlockTheNextChapter() = io {
        db.novelDao().upsert(NovelEntity(id = 2, sourceId = 42, url = "book", title = "Book"))
        fun queued(id: Long, link: String) =
            ChapterEntity(id = id, novelId = 2, url = link, name = "Chapter $id", downloadStatus = 1)
        db.chapterDao().insertAll(listOf(queued(3, "  "), queued(4, "/same"), queued(5, "/same"), queued(6, "/valid")))
        db.chapterDao().setDownloadedContent(4, encodeChapterContent(pages), 3)
        db.chapterDao().setDownloadStatus(4, 5)
        val queue = bindings.downloadQueue()
        val claimed = requireNotNull(queue.take())
        assertEquals(6L, claimed.chapter.id)
        assertEquals(4, db.chapterDao().getDownloadStatus(3))
        assertEquals(7, db.chapterDao().getDownloadStatus(4))
        assertEquals(encodeChapterContent(pages), db.chapterDao().getContent(4))
        assertEquals(4, db.chapterDao().getDownloadStatus(5))
        assertEquals(setOf(4L, 5L), db.chapterDao().failedWithSharedLinks().first().toSet())

        // A second row takes the same link while the first fetch is in flight.
        val downloads = bindings.downloadRepository()
        db.chapterDao().insertAll(listOf(queued(7, "/valid"), queued(8, "/next")))
        assertEquals(DownloadCommit.NotApplied(DownloadRejection.MISSING), downloads.commit(claimed.attempt, pages))
        assertNull(db.chapterDao().getContent(6))
        assertNull(db.chapterDao().getContent(7))
        assertEquals(4, db.chapterDao().getDownloadStatus(6))
        assertEquals(1, db.chapterDao().getDownloadStatus(7))
        assertTrue(6L in db.chapterDao().failedWithSharedLinks().first())
        val next = requireNotNull(queue.take())
        assertEquals(8L, next.chapter.id)
        assertEquals(4, db.chapterDao().getDownloadStatus(6))
        assertEquals(4, db.chapterDao().getDownloadStatus(7))
        assertTrue(downloads.commit(next.attempt, pages) is DownloadCommit.Committed)
        assertEquals(encodeChapterContent(pages), db.chapterDao().getContent(8))

        // Even if only the replacement remains, it never owned the old attempt.
        db.chapterDao().deleteByIds(listOf(6L))
        assertEquals(DownloadCommit.NotApplied(DownloadRejection.STALE), downloads.commit(claimed.attempt, pages))
        assertNull(db.chapterDao().getContent(7))
        assertEquals(encodeChapterContent(pages), db.chapterDao().getContent(4))
        assertNull(queue.take())
        db.chapterDao().cancelAllQueuedDownloads()
        Unit
    }

    private fun openDownloads() {
        activity = ActivityScenario.launch(Intent(context, MainActivity::class.java))
        val more = context.getString(R.string.nav_more)
        waitText(more)
        compose.onNode(hasText(more) and hasClickAction()).performClick()
        val downloads = hasText(context.getString(R.string.more_downloads)) and hasClickAction()
        waitFor(downloads)
        compose.onNode(downloads).performClick()
    }

    private val sharedBook = "The Lantern Keeper"
    private val sharedLink = "https://example.test/read?chapter=shared#preview"
    private val sharedTitle = "Noon at the lighthouse"
    private val sharedText = "At noon the fog lifted. Across the bay, Mara saw the little boat turning for home."
    private val siblingText = "Before dawn, a light appeared on the water."

    private fun sharedCopies(firstSaved: Boolean = true, third: Boolean = false, favorite: Boolean = true, sourceId: Long = 5) = io {
        db.novelDao().upsert(NovelEntity(id = 2, sourceId = sourceId, url = "/lantern", title = sharedBook, favorite = favorite))
        val first = ChapterEntity(id = 10, novelId = 2, url = sharedLink, name = "Before dawn",
            chapterNumber = 1f, downloadStatus = ChapterDownloadStatus.DOWNLOADED.ordinal)
        val second = first.copy(id = 11, name = sharedTitle, chapterNumber = 2f)
        db.chapterDao().insertAll(listOf(if (firstSaved) first else first.copy(downloadStatus = 0), second))
        suspend fun save(id: Long, vararg body: String) {
            val prose = body.mapIndexed { index, text -> NovelPage(index, PageContent.Text(text)) }
            db.chapterDao().upsertContent(ChapterContentEntity(id, encodeChapterContent(
                prose + NovelPage(prose.size, PageContent.Image("https://example.test/shared.png")),
            )))
        }
        if (firstSaved) save(10, siblingText)
        save(11, sharedText, "She folded the chart and put it back in its drawer.",
            "The bell on the pier rang twice. She picked up her coat and ran down the steps.")
        if (third) {
            db.chapterDao().insertAll(listOf(first.copy(id = 12, name = "Dusk", chapterNumber = 3f)))
            save(12, "As dusk fell, the lamp came on.", *paragraphs.toTypedArray())
        }
    }

    private fun tapSavedCopy(name: String? = null) {
        waitText(sharedBook)
        compose.onNodeWithText(sharedBook).performClick()
        if (name != null) {
            waitText(name)
            compose.onNodeWithText(name).performClick()
        }
    }

    private fun expectCopy(text: String) {
        val wrong = context.getString(R.string.reader_no_saved_text)
        waitFor(hasText(text) or hasText(siblingText) or hasText(wrong))
        compose.onNodeWithText(text).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.reader_place_on_device)).assertExists()
    }

    @Test fun downloadsOpensTheOnlySavedCopyBehindASharedLinkOffline() = journey("saved-only") {
        sharedCopies(firstSaved = false)
        val before = io { db.chapterDao().getChapterMetadataOnce(2).first() }
        openDownloads()
        waitText(sharedBook)
        snapshot("saved-list")
        tapSavedCopy()
        expectCopy(sharedText)
        compose.onNodeWithText("The bell on the pier", substring = true).assertIsDisplayed()
        compose.onNodeWithText("No more chapters").assertDoesNotExist()
        snapshot("saved-only")
        requireNotNull(activity).onActivity { it.onBackPressedDispatcher.onBackPressed() }
        waitText(sharedBook)
        assertEquals(before, io { db.chapterDao().getChapterMetadataOnce(2).first() })
        assertEquals(11L, io { db.readingHistoryDao().latestForNovel(2).first()?.chapterId })
    }

    @Test fun threeSavedCopiesKeepTheirOwnTextAndOnlyTheSelectedRowChanges() = journey("three-copies") {
        sharedCopies(third = true)
        val sql = RoomSyncDatabase(db)
        val mirror = LibraryMirror()
        io { sql.transaction { mirror.install(it) } }
        try {
            val before = io { db.chapterDao().getChapterMetadataOnce(2).take(2) }
            openDownloads()
            tapSavedCopy("Dusk")
            val dusk = "As dusk fell, the lamp came on."
            expectCopy(dusk)
            compose.onNodeWithText(dusk).performTouchInput { click() }
            compose.waitForIdle()
            compose.onNodeWithContentDescription(context.getString(R.string.reader_mark_read)).assertExists()
            compose.onNodeWithText(context.getString(R.string.reader_read_aloud)).assertDoesNotExist()
            // Close the notice and bars so the swipe starts on the text, even on a small screen.
            compose.onNodeWithContentDescription(context.getString(R.string.action_close)).performClick()
            compose.onNodeWithText(dusk).performTouchInput { click() }
            compose.waitForIdle()
            swipe()
            compose.waitForIdle()
            requireNotNull(activity).onActivity { it.onBackPressedDispatcher.onBackPressed() }
            waitText(sharedBook)
            val after = io { db.chapterDao().getChapterMetadataOnce(2) }
            assertEquals(before, after.take(2))
            assertTrue(after.last().readProgress > 0f)
            assertNotNull(io { db.readingCheckpointStateDao().find(12) })
            assertEquals(12L, io { db.readingHistoryDao().latestForNovel(2).first()?.chapterId })
        } finally {
            io { sql.transaction { mirror.uninstall(it) } }
        }
    }

    @Test fun bookDetailsOpensTheTappedCopyEvenAfterIncognitoEnds() = journey("detail-copy") {
        io { db.chapterDao().setIdentity(2, key.url, secondName, 2f) }
        val before = readingRows()
        val privacy = bindings.incognito()
        try {
            io { privacy.set(true).join() }
            openDetail()
            scrollToChapter(secondName)
            compose.onNodeWithText(secondName).performClick()
            waitFor(hasText("Second chapter saved offline.") or hasText("Integration paragraph", substring = true))
            compose.onNodeWithText("Second chapter saved offline.").assertIsDisplayed()
            io { privacy.set(false).join() }
            back()
            assertEquals(before, readingRows())
        } finally {
            io { privacy.set(false).join() }
        }
    }

    private fun sharedRoute(id: Long, continued: Boolean = false) =
        readerRoute("missing.source", "/lantern", ChapterEntity(id = id, novelId = 2, url = sharedLink, name = sharedTitle),
            continued = continued)

    @Test fun missingLockedAndForeignCopiesReturnToDownloadsWithoutOpeningASibling() = journey("missing-copy") {
        sharedCopies(third = true)
        io {
            db.chapterDao().updateChapterMeta(12, sharedLink, "Dusk", 0, 3f, null, locked = true)
            db.chapterDao().setIdentity(1, sharedLink, firstName, 1f)
        }
        val nav = navigation()
        val screen = requireNotNull(activity)
        screen.onActivity { nav.navigate(ROUTE_DOWNLOADS) }
        waitText(sharedBook)
        // A missing body can be retried, even when Downloads has no package for its source.
        io { db.chapterDao().deleteContent(11) }
        screen.onActivity { nav.openReader(sharedRoute(11).apply { putString("pkg", "") }) }
        waitText(context.getString(R.string.reader_no_saved_text))
        compose.onNodeWithText(siblingText).assertDoesNotExist()
        io { db.chapterDao().upsertContent(ChapterContentEntity(11, encodeChapterContent(pages))) }
        compose.onNodeWithText(context.getString(R.string.action_retry)).performClick()
        waitText("Integration paragraph", true)
        screen.onActivity { nav.popBackStack() }
        waitText(sharedBook)
        for (id in listOf(1L, 12L, 10L)) {
            if (id == 10L) io { db.chapterDao().deleteByIds(listOf(10, 12)) }
            val before = readingRows()
            screen.onActivity {
                nav.openReader(sharedRoute(id))
                assertEquals(ROUTE_READER, nav.currentDestination?.route)
            }
            compose.waitUntil(5_000) {
                var returned = false
                screen.onActivity { returned = nav.currentDestination?.route == ROUTE_DOWNLOADS }
                returned
            }
            assertEquals(before, readingRows())
        }
    }

    @Test fun aLockedHiddenBookProtectsTheSelectedCopyBeforeAndAfterUnlock() = journey("hidden-copy") {
        sharedCopies()
        val hidden = bindings.hiddenCategories()
        io {
            hidden.setPin("8074")
            db.categoryDao().upsert(CategoryEntity(id = 7, name = "Personal", isHidden = true))
            db.novelDao().updateCategory(2, 7)
        }
        hidden.lock()
        try {
            val nav = navigation()
            val screen = requireNotNull(activity)
            screen.onActivity { nav.openReader(sharedRoute(11, continued = true)) }
            val before = io { db.chapterDao().getChapterMetadataOnce(2).first() }
            val prompt = context.getString(R.string.unlock_hidden_categories)
            waitText(prompt)
            compose.onNodeWithText(sharedText).assertDoesNotExist()
            hidden.unlock()
            expectCopy(sharedText)
            screen.onActivity {
                val reader = ViewModelProvider(requireNotNull(nav.currentBackStackEntry))[
                    io.grimoire.app.ui.screen.reader.ReaderViewModel::class.java]
                val page = requireNotNull(reader.content.value)
                assertEquals(11L, page.chapterId)
                assertTrue(page.pages.none { it.content is PageContent.Image })
                assertNotNull(page.projection.document)
                assertNotNull(page.checkpoint)
                assertFalse(reader.hasNext.value)
                assertFalse(reader.hasPrev.value)
                reader.toggleRead()
                reader.navigatePrev()
                reader.navigateNext()
                reader.loadPages()
                reader.toggleTts()
            }
            hidden.lock()
            waitText(prompt)
            compose.onNodeWithText(sharedText).assertDoesNotExist()
            hidden.unlock()
            expectCopy(sharedText)
            assertEquals(before, io { db.chapterDao().getChapterMetadataOnce(2).first() })
            io { db.novelDao().delete(requireNotNull(db.novelDao().getById(2))) }
            waitGone(sharedText)
            waitText("Integration book")
        } finally {
            io { hidden.clearPin() }
        }
    }

    @Test fun aFreshReaderRestoresTheTappedRowFromSavedNavigation() = journey("restored-copy") {
        sharedCopies(favorite = false)
        val nav = navigation()
        requireNotNull(activity).onActivity { nav.navigate(ROUTE_DOWNLOADS) }
        tapSavedCopy(sharedTitle)
        waitFor(hasText(sharedText) or hasText(siblingText))
        restoreNavigation(nav)
        expectCopy(sharedText)
        io { db.chapterDao().deleteContent(11) }
        waitText(sharedBook)
        compose.onNodeWithText(siblingText).assertDoesNotExist()
    }

    @Test fun imageOnlySharedCopyKeepsRetryAndWebsite() = journey("shared-images") {
        val images = listOf(NovelPage(0, PageContent.Image("https://example.test/only.png")))
        retrySharedCopy(ChapterContentEntity(11, encodeChapterContent(images)), R.string.error_no_readable_pages)
    }

    @Test fun damagedSharedCopyKeepsRetryAndWebsite() = journey("shared-damaged") {
        retrySharedCopy(ChapterContentEntity(11, "invalid", contentVersion = 999), R.string.reader_error_load)
    }

    private fun retrySharedCopy(copy: ChapterContentEntity, message: Int) {
        sharedCopies()
        io { db.chapterDao().upsertContent(copy) }
        val nav = navigation()
        compose.runOnIdle { nav.openReader(sharedRoute(11)) }
        waitText(context.getString(message))
        compose.onNodeWithText(siblingText).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.action_open_in_webview)).assertIsDisplayed()
        io { db.chapterDao().upsertContent(ChapterContentEntity(11, encodeChapterContent(pages))) }
        compose.onNodeWithText(context.getString(R.string.action_retry)).performClick()
        waitText("Integration paragraph", true)
        compose.onNodeWithText(context.getString(R.string.reader_place_on_device)).assertExists()
    }

    @Test fun restoredSharedCopyKeepsItsOwnerAfterSiblingRemoval() = journey("shared-restored-alone") {
        sharedCopies()
        val nav = navigation()
        compose.runOnIdle { nav.openReader(sharedRoute(11)) }
        expectCopy(sharedText)
        io { db.chapterDao().deleteByIds(listOf(10)) }
        val before = io { db.readingHistoryDao().latestForNovel(2).first()?.id }
        restoreNavigation(nav)
        expectCopy(sharedText)
        assertEquals(before, io { db.readingHistoryDao().latestForNovel(2).first()?.id })
    }

    @Test fun restoreAfterNextKeepsTheSharedRow() = journey("shared-restored-next") {
        addSharedThirdChapter()
        val nav = navigation()
        val first = first()
        compose.runOnIdle { nav.openReader(readerRoute(LOCAL_PKG, novelUrl, first)) }
        waitText("Integration paragraph", true)
        showReaderActions()
        val next = hasText(context.getString(R.string.reader_next_chapter)) and !hasAnyAncestor(hasScrollToIndexAction())
        compose.onNode(next).performClick()
        expectCopy("Second chapter saved offline.")
        restoreNavigation(nav)
        expectCopy("Second chapter saved offline.")
    }

    /** Gives the controller of the new screen: that of [nav] is gone with its Activity. */
    private fun restoreNavigation(nav: NavHostController): NavHostController {
        val screen = requireNotNull(activity)
        // Cross the saved-state boundary without keeping the Activity, ViewModel or any in-memory arguments.
        val parcel = android.os.Parcel.obtain()
        val saved = try {
            screen.onActivity { parcel.writeBundle(nav.saveState()) }
            parcel.setDataPosition(0)
            requireNotNull(parcel.readBundle(context.classLoader))
        } finally {
            parcel.recycle()
        }
        screen.close()
        activity = ActivityScenario.launch(Intent(context, MainActivity::class.java))
        waitText("Integration book")
        lateinit var restored: NavHostController
        requireNotNull(activity).onActivity { host ->
            host.setContent {
                GrimoireTheme {
                    restored = rememberNavController()
                    androidx.compose.runtime.remember(restored) { restored.restoreState(saved) }
                    AppNavigation(navController = restored, otherDialogVisible = true)
                }
            }
        }
        compose.waitForIdle()
        return restored
    }

    @Test fun beta423ReaderDestinationRestoresIntoTheCurrentGraph() = journey("legacy-reader") {
        // Build the old graph independently. Using today's route here would hide a changed destination ID.
        val legacy = "reader?pkg={pkg}&novelUrl={novelUrl}&chapterUrl={chapterUrl}&novelId={novelId}&continued={continued}"
        val screen = ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java))
        activity = screen
        waitText("Integration book")
        lateinit var old: NavHostController
        screen.onActivity { host ->
            host.setContent {
                old = rememberNavController()
                NavHost(old, startDestination = "library") {
                    composable("library") {}
                    composable(legacy, arguments = listOf(
                        navArgument("pkg") { type = NavType.StringType },
                        navArgument("novelUrl") { type = NavType.StringType },
                        navArgument("chapterUrl") { type = NavType.StringType },
                        navArgument("novelId") { type = NavType.LongType; defaultValue = -1L },
                        navArgument("continued") { type = NavType.BoolType; defaultValue = false },
                    )) {}
                }
            }
        }
        compose.waitForIdle()
        screen.onActivity {
            old.navigate("reader?pkg=$LOCAL_PKG&novelUrl=${Uri.encode(novelUrl)}&chapterUrl=%2Fintegration%2Fsecond&novelId=1")
            assertEquals(-1716671874, old.currentDestination?.id)
            assertFalse(requireNotNull(old.currentBackStackEntry?.arguments).containsKey("chapterId"))
        }
        restoreNavigation(old)
        waitText("Second chapter saved offline.")
    }

    @Test fun downloadsStillOpensALockedCopyAtItsOwnLink() = journey("unique-locked") {
        sharedCopies(firstSaved = false)
        io { db.chapterDao().updateChapterMeta(11, "/noon", sharedTitle, 0, 2f, null, locked = true) }
        openDownloads()
        tapSavedCopy()
        waitText(sharedText)
        compose.onNodeWithText(context.getString(R.string.reader_place_on_device)).assertDoesNotExist()
    }

    @Test fun anOrdinaryMissingChapterKeepsRetryAndOpenBook() = journey("unique-missing") {
        val chapter = first()
        io { db.chapterDao().deleteByIds(listOf(chapter.id)) }
        val nav = navigation()
        compose.runOnIdle { nav.openReader(readerRoute(LOCAL_PKG, novelUrl, chapter)) }
        waitText(context.getString(R.string.error_chapter_not_found))
        compose.onNodeWithText(context.getString(R.string.novel_quick_open)).assertIsDisplayed()
        io {
            db.chapterDao().insertAll(listOf(chapter))
            db.chapterDao().upsertContent(ChapterContentEntity(1, encodeChapterContent(pages)))
        }
        compose.onNodeWithText(context.getString(R.string.action_retry)).performClick()
        waitText("Integration paragraph", true)
    }

    private fun addSharedThirdChapter() = io {
        db.chapterDao().insertAll(listOf(ChapterEntity(id = 3, novelId = 1, url = "/integration/second",
            name = "Third", chapterNumber = 3f)))
        db.chapterDao().upsertContent(ChapterContentEntity(3, encodeChapterContent(
            listOf(NovelPage(0, PageContent.Text(siblingText))))))
    }

    @Test fun nextOpensSharedTextAndKeepsItWhenTheAddressChanges() = journey("shared-next") {
        addSharedThirdChapter()
        openFirst()
        showReaderActions()
        val next = hasText(context.getString(R.string.reader_next_chapter)) and !hasAnyAncestor(hasScrollToIndexAction())
        compose.onNode(next).performClick()
        val text = "Second chapter saved offline."
        expectCopy(text)
        io { db.chapterDao().setIdentity(2, "/now-unique", secondName, 2f) }
        compose.waitForIdle()
        expectCopy(text)
        // A later lock still closes the reader, even at its new address.
        io { db.chapterDao().updateChapterMeta(2, "/now-unique", secondName, 0, 2f, null, locked = true) }
        waitGone(text)
        waitText("Integration book")
    }

    @Test fun readAloudStopsBeforeLoadingASharedLink() = journey("shared-speech") {
        addSharedThirdChapter()
        val before = readingRows()
        val chapters = io { db.chapterDao().getChapterMetadataOnce(1) }
        val player = bindings.playback()
        compose.runOnIdle {
            player.prepare(LOCAL_PKG, 1, key.url, chapters, 0, null)
            // Exercise the actual skip without starting a speech engine or requiring a system voice.
            player.javaClass.getDeclaredField("engineInitialized").apply { isAccessible = true }.setBoolean(player, true)
            player.skipNext()
            assertEquals(io.grimoire.app.data.tts.TtsPlaybackState.IDLE, player.state.value)
            assertNull(player.nowPlaying.value)
            assertNull(player.chapterContent.value)
            assertNull(player.failure.value)
        }
        assertEquals(before, readingRows())
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun aSharedLinkNeverFetchesAReplacementForMissingText() = journey("shared-source") {
        val pkg = "io.grimoire.fixture.lantern"
        val prose = "In the morning light, Mara saw a sail on the horizon."
        val requests = java.util.concurrent.CopyOnWriteArrayList<Chapter>()
        val source = object : PageListSource {
            override val name = "Lantern"
            override val lang = Language.EN
            override suspend fun getNovelDetails(novel: Novel) = novel
            override suspend fun getPageList(chapter: Chapter): List<NovelPage> {
                requests.add(chapter)
                if (requests.size == 1) throw java.net.UnknownHostException("example.test")
                return listOf(NovelPage(0, PageContent.Text(prose)),
                    NovelPage(1, PageContent.Image("https://example.test/lantern.png")))
            }
        }
        val manager = bindings.extensionManager()
        io { manager.awaitReady() }
        val flow = manager.javaClass.getDeclaredField("_extensions").apply { isAccessible = true }
            .get(manager) as MutableStateFlow<List<LoadedExtension>>
        val extension = LoadedExtension(ExtensionInfo(pkg, source.name, "1", 1, source.javaClass.name, ""), source)
        sharedCopies(firstSaved = false, sourceId = extension.id)
        val first = io { db.chapterDao().getChapterMetadataOnce(2).single { it.id == 10L } }
        val nav = navigation()
        val before = readingRows()
        compose.runOnIdle { nav.openReader(readerRoute(pkg, "/lantern", first)) }
        val retry = context.getString(R.string.action_retry)
        val website = context.getString(R.string.action_open_in_webview)
        waitText(context.getString(R.string.reader_no_saved_text))
        compose.onNodeWithText(retry).assertIsDisplayed()
        compose.onNodeWithText(sharedText).assertDoesNotExist()
        snapshot("shared-missing-source")

        // Install the stand-in after startup has scanned the installed sources.
        val original = flow.value
        try {
            flow.value = original + extension
            compose.onNodeWithText(retry).performClick()
            waitText(context.getString(R.string.reader_no_saved_text))
            compose.onNodeWithText(website).assertIsDisplayed()
            compose.onNodeWithText(retry).performClick()
            waitText(context.getString(R.string.reader_no_saved_text))
            assertTrue(requests.isEmpty())
            compose.runOnIdle { nav.popBackStack() }
            waitText("Integration book")
            assertEquals(before, readingRows())
            assertNull(io { db.chapterDao().getContent(10) })
        } finally {
            flow.value = original
        }
    }

    /** Opened before the app came to move it, and once more from a screen that still knows the chapter by its number. */
    @Test fun aSourceBookOfAnEarlierVersionOpensAtItsChapter() = journey("numbered-book") {
        val shelf = SourceShelf(context, db, File(context.filesDir, "books"))
        val book = io { shelf.numbered(SourceShelf.epub(SourceShelf.PERSUASION)) }
        val before = io { shelf.rows(book) }
        io { db.chapterDao().setRead(before[2].id, true) }
        val nav = navigation()
        compose.runOnIdle { nav.openReader(readerRoute("missing.source", book.url, before[3])) }
        waitText("The Musgroves.")
        val after = io { shelf.listed(book) }
        assertTrue(after.all { hasLastingAddress(it.url) })
        assertEquals(before.map { it.id }, after.map { it.id })
        assertEquals(listOf("Kellynch"), io { shelf.read(book) })
        assertEquals(after[3].url, io { db.readingHistoryDao().latestForNovel(book.id).first()?.chapterUrl })
        snapshot("numbered-book-reader")
        val restored = restoreNavigation(nav)
        waitText("The Musgroves.")
        compose.runOnIdle { restored.popBackStack() }
        compose.runOnIdle { restored.openReader(readerRoute("missing.source", book.url, before[5].copy(id = -1))) }
        waitText("The Cobb.")
        assertEquals(after[5].url, io { db.readingHistoryDao().latestForNovel(book.id).first()?.chapterUrl })
    }

    @Test fun downloadsWaitForResumeAfterAFullDisk() = journey("downloads-space") {
        seedGroup(ChapterDownloadStatus.QUEUED)
        val manager = bindings.downloadManager()
        try {
            io {
                withDownloadSpace<Unit>(manager::pauseForSpace) { throw android.database.sqlite.SQLiteFullException() }
            }
            openDownloads()
            val warning = context.getString(R.string.downloads_storage_full)
            waitText(warning)
            assertTrue(manager.isPaused.value)
            assertEquals(listOf(1, 1, 1, 0), groupStatuses())
            snapshot("downloads-space-paused")
            // Resume removes this button. The test clock can dispose a touch ripple on the
            // download worker when it clears the warning, outside the Android UI thread.
            compose.onNodeWithText(context.getString(R.string.action_resume))
                .performSemanticsAction(SemanticsActions.OnClick) { it() }
            waitGone(warning)
            // No network needed. Each row reaches the missing-source check after resume.
            compose.waitUntil(30_000) { groupStatuses() == listOf(4, 4, 4, 0) }
            assertFalse(manager.isPaused.value)
        } finally {
            if (manager.isPaused.value) manager.resume()
        }
    }

    @Test fun downloadsShowsItsPartsAndWhyChaptersFailed() = journey("downloads-parts") {
        seedGroup(ChapterDownloadStatus.ERROR)
        io { db.chapterDao().setDownloadStatusBatch(listOf(1L, 2L), ChapterDownloadStatus.DOWNLOADED.ordinal) }
        openDownloads()

        waitText(context.getString(R.string.downloads_section_failed))
        compose.onNodeWithText(context.getString(R.string.downloads_section_downloading)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.downloads_section_downloaded)).assertExists()
        compose.onNode(hasText("Integration book") and hasText(context.resources.getQuantityString(R.plurals.history_chapter_count, 2, 2))).assertExists()

        // Trying again tells why, for the novel whose source is gone.
        compose.onNodeWithText(context.getString(R.string.action_retry)).performClick()
        val row = hasText("Group novel") and hasText(context.getString(R.string.log_chapter_range, "10", "12"))
        waitFor(row)
        compose.onNode(row).performClick()
        waitFor(hasText("Part 10") and hasText(context.getString(R.string.update_issue_source_missing)))
        logList().performScrollToNode(hasText("Part 12"))
        snapshot("downloads-parts-passed")
    }

    @Test fun historyLeavesOutHiddenNovelsWhileLockedAndClearErasesThem() = journey("hidden-history") {
        val hidden = bindings.hiddenCategories()
        val secretUrl = "https://hidden.example/novel"
        io {
            db.openHelper.writableDatabase.execSQL("INSERT INTO categories (id, name, `order`, isDefault, isHidden) VALUES (7, 'Private', 7, 0, 1)")
            db.novelDao().upsert(NovelEntity(id = 2, sourceId = 5, url = secretUrl, title = "Secret novel", favorite = true, categoryId = 7))
            db.readingHistoryDao().upsert(ReadingHistoryEntity(sourcePackage = LOCAL_PKG, novelId = 1, novelUrl = novelUrl, novelTitle = "Integration book", chapterUrl = key.url, chapterName = firstName, chapterNumber = 1f, openedAt = System.currentTimeMillis()))
            db.readingHistoryDao().upsert(ReadingHistoryEntity(sourcePackage = "a.source", novelId = 2, novelUrl = secretUrl, novelTitle = "Secret novel", chapterUrl = "/secret", chapterName = "Secret chapter", chapterNumber = 1f, openedAt = System.currentTimeMillis()))
            db.browsingHistoryDao().upsert(BrowsingHistoryEntity(sourcePackage = "b.source", novelId = null, novelUrl = secretUrl, novelTitle = "Secret novel", openedAt = System.currentTimeMillis()))
        }
        hidden.lock()
        try {
            openHistory()
            waitText("Integration book")
            compose.onNodeWithText("Secret novel").assertDoesNotExist()

            hidden.unlock()
            waitText("Secret novel")
            compose.onNodeWithText("Secret novel").performTouchInput { longClick() }
            val selected = context.getString(R.string.action_delete)
            waitText(selected)
            hidden.lock()
            waitGone("Secret novel")
            // What was selected left the page, and the selection with it.
            waitGone(selected)
            waitText("Integration book")

            compose.onNode(tab(R.string.history_browsing)).performClick()
            waitText(context.getString(R.string.history_browsing_empty))
            compose.onNode(tab(R.string.history_browsing)).assertIsSelected()
            clearHistory(R.string.history_clear_browsing, R.string.history_clear_browsing_title)
            compose.onNode(tab(R.string.history_reading)).performClick()
            waitText("Integration book")
            clearHistory(R.string.history_clear_reading, R.string.history_clear_reading_title)
            waitText(context.getString(R.string.history_reading_empty))
            compose.waitUntil(10_000) {
                io { db.readingHistoryDao().getAll(excludeHidden = false).first() + db.browsingHistoryDao().getAll(excludeHidden = false).first() }.isEmpty()
            }
            hidden.unlock()
            compose.waitForIdle()
            compose.onNodeWithText("Secret novel").assertDoesNotExist()
        } finally {
            hidden.lock()
        }
        snapshot("hidden-history-passed")
    }

    @Test fun aFullDiskCountsTheFailedBookAndPausesDownloads() = io {
        val manager = bindings.downloadManager()
        val book = NovelEntity(id = 2, sourceId = 5, url = "/one", title = "First", favorite = true)
        db.novelDao().upsert(book)
        db.novelDao().upsert(book.copy(id = 3, url = "/two", title = "Second"))
        try {
            val result = bindings.libraryUpdater().updateLibrary(null, onProgress = { _, _, title ->
                if (title == book.title) throw android.database.sqlite.SQLiteFullException()
            })
            assertEquals(2, result.novelsChecked)
            assertEquals(1, result.errors)
            assertEquals(1, result.warnings) // The next book still reached the missing-source check.
            assertTrue(manager.isPaused.value)
            assertTrue(manager.storageFull.value)
        } finally {
            if (manager.storageFull.value) manager.resume()
        }
    }

    @Test fun onlyLibraryUpdatesCountFailuresInARowAndDropProblemsOfFinishedNovels() = journey("update-problems") {
        val issues = db.updateIssueDao()
        val updater = bindings.libraryUpdater()
        io {
            db.novelDao().upsert(NovelEntity(id = 2, sourceId = 5, url = "/lost", title = "Source is gone", favorite = true))
            db.novelDao().upsert(NovelEntity(id = 3, sourceId = 5, url = "/done", title = "Finished", favorite = true, status = NovelStatus.COMPLETED.ordinal))
            issues.recordFailure(UpdateIssueEntity(novelId = 3, sourcePackage = "", novelUrl = "/done", novelTitle = "Finished", severity = 1, message = "NoConnection", occurredAt = 1))
            repeat(3) { run ->
                assertEquals(1, updater.updateLibrary(categoryId = null).warnings)
                assertEquals(run + 1, issues.getForNovel(2)?.failures)
            }
            assertNull(issues.getForNovel(3))
            updater.updateNovel(2)
            assertEquals(3, issues.getForNovel(2)?.failures)
        }
    }

    @Test fun failedCheckpointSaveCanBeDismissedAndRetriedWithoutLosingInput() = journey("retry") {
        openFirst()
        io { db.openHelper.writableDatabase.execSQL("CREATE TRIGGER integration_write_fault BEFORE UPDATE ON reading_checkpoints BEGIN SELECT RAISE(ABORT,'integration write failure'); END") }
        swipe()
        waitText(context.getString(R.string.reader_position_save_error))
        assertNull(checkpoint())
        snapshot("retry-error")
        compose.onNodeWithContentDescription(context.getString(R.string.action_close)).performClick()
        waitText("Integration paragraph", true)
        io { db.openHelper.writableDatabase.execSQL("DROP TRIGGER integration_write_fault") }
        back()
        assertNotNull(checkpoint()); assertTrue(first().readProgress > 0f); assertFalse(first().read)
        snapshot("retry-passed")
    }
}
