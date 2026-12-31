package io.grimoire.app.integration

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import coil.Coil
import coil.imageLoader
import dagger.hilt.android.EntryPointAccessors
import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.PageContent
import io.grimoire.api.source.epub.EpubSource
import io.grimoire.api.source.sourceIdFor
import io.grimoire.app.MainActivity
import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.data.book.epubEdition
import io.grimoire.app.data.book.hasLastingAddress
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.ReadingHistoryEntity
import io.grimoire.app.data.local.entity.decodeChapterContent
import io.grimoire.app.data.sync.*
import io.grimoire.app.extension.ExtensionInfo
import io.grimoire.app.extension.LoadedExtension
import io.grimoire.app.testing.IntegrationTestEntryPoint
import io.grimoire.app.ui.cloud.CloudIntroBottomSheet
import io.grimoire.app.ui.screen.settings.account.AccountSettingsContent
import io.grimoire.app.ui.theme.GrimoireTheme
import io.grimoire.app.ui.tour.TourId
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncSession
import io.grimoire.ui.theme.ThemeMode
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Disposable installs share only a loopback account. The second has no extension or chapter rows. */
class SourceBookJourneyTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val api = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val review get() = args.getString("changedScreens") == "true"
    private val context = api.targetContext
    private val root = File(context.filesDir, "sync-test")
    private val out = File(context.cacheDir, "books")
    private val bindings by lazy { EntryPointAccessors.fromApplication(context, IntegrationTestEntryPoint::class.java) }
    private val db by lazy { bindings.database() }
    private val runner by lazy { bindings.syncRunner() }
    private val locker by lazy { bindings.bookLocker() }
    private val pkg = "io.grimoire.fixture.lantern"
    private val id = sourceIdFor(pkg)
    private val url = "/lantern"
    private val key = SyncIds.novelId(id, url)
    private val pref by lazy { bindings.libraryPreferences().autoUploadSourceBooks }
    private val book = File(root, "book.epub")

    /** Drawn for these tests, from the host's stand-in store. */
    private fun cover(name: String) = "http://127.0.0.1:18947/covers/$name.png"

    private suspend fun until(label: String, condition: suspend () -> Boolean) {
        repeat(240) {
            if (condition()) return
            delay(125)
        }
        fail("$label, ${runner.status.value}, ${locker.view(url, id)}, ${locker.transfers.value}")
    }

    private fun waitFor(label: String) {
        compose.waitUntil(25_000) { compose.onAllNodesWithText(label, substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun tap(label: String) {
        waitFor(label)
        compose.onNodeWithText(label).performClick()
    }

    /** A tap the screen recording shows. */
    private fun touch(label: String) {
        waitFor(label)
        val at = compose.onNodeWithText(label).fetchSemanticsNode().boundsInWindow.center
        val down = SystemClock.uptimeMillis()
        for ((action, time) in listOf(MotionEvent.ACTION_DOWN to down, MotionEvent.ACTION_UP to down + 120)) {
            SystemClock.sleep(time - down)
            val event = MotionEvent.obtain(down, time, action, at.x, at.y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            assertTrue(api.uiAutomation.injectInputEvent(event, true))
            event.recycle()
        }
    }

    private suspend fun record(name: String, scene: suspend () -> Unit) {
        val running = api.uiAutomation.executeShellCommand("screenrecord --size 720x1600 --bit-rate 8000000 --time-limit 90 /data/local/tmp/$name.mp4")
        delay(1_500)
        try {
            scene()
        } finally {
            api.uiAutomation.executeShellCommand("pkill -2 screenrecord").close()
            delay(3_000)
            running.close()
        }
    }

    /** The host drops the loopback connection on this airplane-mode emulator while [block] runs. */
    private suspend fun withoutConnection(block: suspend () -> Unit) {
        for (old in listOf("down", "up")) File(root, old).delete()
        File(root, "drop").createNewFile()
        until("offline") { File(root, "down").exists() }
        block()
        File(root, "restore").createNewFile()
        until("online") { File(root, "up").exists() }
    }

    private fun askToDelete() {
        compose.onNodeWithContentDescription("More actions").performClick()
        tap("Delete download")
    }

    private fun capture(name: String) {
        if (args.getString("pictures") != "true" && name != "failure") return
        out.mkdirs()
        Thread.sleep(400)
        val image = api.uiAutomation.takeScreenshot()
        File(out, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
    }

    private suspend fun pictures(name: String) {
        if (args.getString("pictures") != "true" || review && name < "11") return
        for (mode in listOf(ThemeMode.LIGHT, ThemeMode.DARK)) {
            bindings.uiPreferences().themeMode.set(mode)
            delay(275)
            compose.waitForIdle()
            capture("$name-${mode.name.lowercase()}")
        }
        bindings.uiPreferences().themeMode.set(ThemeMode.LIGHT)
    }

    private fun detail(installed: Boolean, address: String = url): ActivityScenario<MainActivity> {
        val route = "novel?pkg=${if (installed) pkg else ""}&url=${Uri.encode(address)}&sourceId=$id"
        return ActivityScenario.launch(Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_NAV_TARGET, route))
    }

    private suspend fun settings() {
        assertFalse(pref.changes().first())
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            activity.onActivity { host ->
                host.setContent {
                    val scope = rememberCoroutineScope()
                    val enabled by pref.changes().collectAsState(false)
                    val mode by bindings.uiPreferences().themeMode.changes().collectAsState(ThemeMode.LIGHT)
                    GrimoireTheme(themeMode = mode, dynamicColor = false) {
                        AccountSettingsContent(
                            AccountSyncState(AccountState.SignedIn(AccountInfo("sample-reader", "Reader", null)), runner.status.value),
                            locker.accountStorage.value?.usage, {}, {}, {}, {}, {}, {}, {}, {},
                            showSaveSourceBooks = true, autoUpload = enabled, onAutoUpload = { scope.launch { pref.set(it) } },
                        )
                    }
                }
            }
            waitFor("Books you import are always saved.")
            pictures("01-setting-off")
            tap("Save books from sources automatically")
            compose.waitUntil(25_000) { runBlocking { pref.changes().first() } }
            pictures("02-setting-on")
            tap("Save books from sources automatically")
            compose.waitUntil(25_000) { runBlocking { !pref.changes().first() } }
            compose.onNodeWithText("What syncs").performScrollTo().performClick()
            val books = "EPUB and TXT books in your Book Locker"
            waitFor(books)
            compose.onNodeWithText(books).performScrollTo().assertIsDisplayed()
            pictures("11-what-syncs")
        }
        if (args.getString("pictures") == "true") {
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                activity.onActivity { host ->
                    host.setContent {
                        val mode by bindings.uiPreferences().themeMode.changes().collectAsState(ThemeMode.LIGHT)
                        GrimoireTheme(themeMode = mode, dynamicColor = false) {
                            AccountSettingsContent(
                                AccountSyncState(AccountState.SignedOut), null, {}, {}, {}, {}, {}, {}, {}, {},
                            )
                            CloudIntroBottomSheet(onSignIn = {}, onDismiss = {})
                        }
                    }
                }
                waitFor("Keep EPUB and TXT books in your Book Locker")
                delay(1_500) // The sheet slides in.
                pictures("12-cloud-intro")
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun extension() {
        val manager = bindings.extensionManager()
        manager.awaitReady()
        val source = object : EpubSource {
            override val name = "Books"
            override val lang = Language.EN
            override suspend fun getNovelDetails(novel: Novel) = novel
            override suspend fun getEpub(novel: Novel): ByteArray {
                while (File(root, "slow").exists()) delay(50)
                return book.readBytes()
            }
        }
        val ext = LoadedExtension(ExtensionInfo(pkg, source.name, "1", 1, source.javaClass.name, ""), source)
        for (field in listOf("_extensions", "_installedExtensions")) {
            val flow = manager.javaClass.getDeclaredField(field).apply { isAccessible = true }.get(manager)
            (flow as MutableStateFlow<List<LoadedExtension>>).value = listOf(ext)
        }
    }

    private suspend fun sync() = coroutineScope {
        val done = async(start = CoroutineStart.UNDISPATCHED) { runner.synced.first() }
        check(runner.syncNow())
        withTimeout(30_000) { done.await() }
    }

    private suspend fun firstDevice() {
        settings()
        val category = db.categoryDao().upsert(CategoryEntity(name = "Fiction"))
        db.novelDao().upsert(NovelEntity(sourceId = id, url = url, title = "The Lantern Keeper",
            author = "Nora Bell", favorite = true, categoryId = category, userRating = 8, thumbnailUrl = cover("lantern")))
        db.novelDao().upsert(NovelEntity(sourceId = id, url = "/shore", title = "The Far Shore",
            author = "Nora Bell", favorite = true, thumbnailUrl = cover("shore")))
        sync()
        detail(true).use {
            delay(1000)
            extension()
            waitFor("Download EPUB")
            compose.onNodeWithText("0 chapters").assertDoesNotExist()
            pictures("03-first-source")
            tap("Download EPUB")
            waitFor("Kept on this device only")
            val row = checkNotNull(db.novelDao().getBySourceUrl(id, url))
            val original = checkNotNull(db.novelDao().original(row.id))
            assertEquals(LocalBooks.sha256(book), original.sha256)
            assertFalse(original.autoUpload)
            val chapters = db.chapterDao().getChaptersOnce(row.id).sortedBy { it.chapterNumber }
            assertEquals(18, chapters.size)
            chapters.take(3).forEach { chapter -> db.chapterDao().setRead(chapter.id, true) }
            val next = chapters[14]
            db.chapterDao().setReadProgress(next.id, .38f)
            db.readingHistoryDao().upsert(ReadingHistoryEntity(sourcePackage = pkg, novelId = row.id,
                novelUrl = url, novelTitle = row.title, chapterUrl = next.url, chapterName = next.name,
                chapterNumber = 15f, openedAt = System.currentTimeMillis()))
            pref.set(true)
            sync()
            assertFalse(checkNotNull(locker.view(url, id)).inCloud)
            pictures("04-local")
            askToDelete()
            waitFor("This is the only copy of the book.")
            pictures("13-last-copy")
            tap("Cancel")
            if (args.getString("offline") == "true") withoutConnection {
                askToDelete()
                waitFor("Couldn't check your Book Locker. This may be the only copy of the book.")
                pictures("15-delete-unknown")
                tap("Cancel")
            }
            assertEquals(original, db.novelDao().original(row.id))
            tap("Upload to Book Locker")
            until("upload") { locker.transfers.value[key] == BookTransfer.Uploading }
            waitFor("Uploading to your Book Locker")
            pictures("05-uploading")
            until("attachment") { locker.view(url, id)?.inCloud == true }
            waitFor("Saved in your Book Locker")
            pictures("06-saved")
            assertEquals(15.0, runner.resumeFor(id, url)?.chapterNumber)
            if (review) {
                db.chapterDao().setRead(next.id, true)
                sync()
            }
        }
    }

    private suspend fun secondDevice(checkOld: Boolean) {
        val row = checkNotNull(db.novelDao().getBySourceUrl(id, url))
        assertTrue(db.chapterDao().getChaptersOnce(row.id).isEmpty())
        assertEquals(if (checkOld) 9 else 8, row.userRating)
        assertEquals(if (checkOld) "Favorites" else "Fiction", db.categoryDao().getAllOnce().single { it.id == row.categoryId }.name)
        val number = if (checkOld || review) 16 else 15
        val button = if (review) "Continue" else "Continue chapter $number"
        detail(false).use {
            waitFor("This book is in your Book Locker.")
            waitFor(button)
            compose.onNodeWithText("Download").assertDoesNotExist()
            compose.onNodeWithText("0 chapters").assertDoesNotExist()
            if (review) {
                compose.onNodeWithText("Continue").assertIsDisplayed()
                pictures("14-finished-resume")
            } else pictures("07-before")
            if (args.getString("offline") == "true") withoutConnection {
                tap(button)
                waitFor("Couldn't reach the Book Locker")
                waitFor(button)
                pictures("08-offline")
            }
            tap(button)
            until("download") { locker.transfers.value[key] == BookTransfer.Downloading }
            pictures("09-loading")
            until("parsed") { locker.view(url, id)?.local == true }
            // Let the navigation transition settle before inspecting the reader or closing its host.
            delay(1200)
            waitFor("The light")
            pictures("10-opened")
            val chapters = db.chapterDao().getChaptersOnce(row.id).sortedBy { c -> c.chapterNumber }
            assertEquals(18, chapters.size)
            assertTrue(chapters.take(if (checkOld) 4 else 3).all { c -> c.read })
            until("opened at chapter $number") {
                db.readingHistoryDao().latestForNovel(row.id).first()?.chapterUrl == chapters[number - 1].url
            }
            assertEquals(locker.view(url, id)?.cloudHash, db.novelDao().original(row.id)?.sha256)
        }
    }

    private suspend fun leaveWhileFetching() {
        detail(false).use { activity ->
            tap("Continue chapter 15")
            until("downloading") { locker.transfers.value[key] == BookTransfer.Downloading }
            activity.moveToState(Lifecycle.State.CREATED)
            until("download completes in background") { locker.view(url, id)?.local == true }
            activity.moveToState(Lifecycle.State.RESUMED)
            waitFor("Saved in your Book Locker")
            compose.onAllNodesWithText("The light", substring = true).assertCountEquals(0)
            tap("Continue chapter 15")
            delay(1200)
            waitFor("The light")
        }
    }

    private suspend fun noFile() {
        extension()
        detail(true, "/shore").use {
            delay(1000)
            extension()
            waitFor("Download EPUB")
            pictures("03-other-no-file")
        }
    }

    private suspend fun earlierDownload() {
        val address = "/shore"
        val row = checkNotNull(db.novelDao().getBySourceUrl(id, address))
        bindings.bookImporter().importEpubBytes(book.readBytes(), id, address).getOrThrow()
        // Simulate a prior release, which saved extracted chapters and discarded the original.
        val original = checkNotNull(db.novelDao().original(row.id))
        db.novelDao().forgetOriginal(row.id)
        check(File(context.filesDir, "books/${original.storedAs}").delete())
        val prior = db.chapterDao().getChaptersOnce(row.id).sortedBy { it.chapterNumber }
        db.chapterDao().setRead(prior[0].id, true)
        db.chapterDao().setReadProgress(prior[1].id, .4f)
        pref.set(true)
        sync()
        detail(true, address).use {
            delay(1000)
            extension()
            waitFor("Download EPUB again")
            compose.onNodeWithContentDescription("More actions").performClick()
            waitFor("Export as EPUB")
            api.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            tap("Download EPUB again")
            until("auto-save new download") { locker.view(address, id)?.inCloud == true }
            val after = db.chapterDao().getChaptersOnce(row.id).sortedBy { c -> c.chapterNumber }
            assertEquals(prior.map { c -> c.id }, after.map { c -> c.id })
            assertTrue(after[0].read)
            assertEquals(.4f, after[1].readProgress, .001f)
            assertTrue(checkNotNull(db.novelDao().original(row.id)).autoUpload)
        }
    }

    /** Two files of one book. The second has a preface, the notes the other way round and no epilogue. */
    private fun edition(vararg chapters: String) = epubEdition(*chapters.map {
        it.substringBefore('/') to "The light of $it.\nMore of $it."
    }.toTypedArray())
    private val earlier = arrayOf("One", "Two", "Notes/a", "Notes/b", "Harbor", "Epilogue")
    private val winner = arrayOf("Preface", "One", "Two", "Notes/b", "Notes/a", "Harbor")

    private suspend fun textOf(row: Long): String = db.chapterDao().getContent(row)?.let(::decodeChapterContent).orEmpty()
        .joinToString("\n") { (it.content as? PageContent.Text)?.text.orEmpty() }

    /** Every chapter here with something read, by its own text, or by its title where the text is gone. */
    private suspend fun marks(novel: Long): Map<String, String> = db.chapterDao().getChaptersOnce(novel)
        .filter { it.read || it.readProgress > 0f }
        .associate { row ->
            val text = textOf(row.id)
            val name = (earlier + winner).firstOrNull { text.contains("The light of $it.") } ?: "${row.name} without text"
            name to "${row.read} ${row.readProgress} ${row.readAnchorItemIndex}"
        }

    /** The first install reads the earlier file, which stays on this device. */
    private suspend fun earlierEdition() {
        db.novelDao().upsert(NovelEntity(sourceId = id, url = url, title = "The Lantern Keeper", author = "Nora Bell", favorite = true,
            thumbnailUrl = cover("lantern")))
        sync()
        val novel = bindings.bookImporter().importEpubBytes(edition(*earlier), id, url).getOrThrow().novelId
        val rows = db.chapterDao().getChaptersOnce(novel)
        assertEquals(6, rows.size)
        for (index in listOf(0, 3, 5)) db.chapterDao().setRead(rows[index].id, true)
        db.chapterDao().setReadAnchor(rows[1].id, .4f, 2, 9)
        db.chapterDao().setReadAnchor(rows[4].id, .3f, 1, 5)
        db.readingHistoryDao().upsert(ReadingHistoryEntity(sourcePackage = pkg, novelId = novel, novelUrl = url, novelTitle = "The Lantern Keeper",
            chapterUrl = rows[4].url, chapterName = rows[4].name, chapterNumber = 5f, openedAt = System.currentTimeMillis()))
        sync()
        assertEquals("Harbor", runner.resumeFor(id, url)?.chapterTitle)
    }

    /** The second install knows only the marks. It gets the other file from the source, and uploads it. */
    private suspend fun winningEdition() {
        val row = checkNotNull(db.novelDao().getBySourceUrl(id, url))
        assertTrue(db.chapterDao().getChaptersOnce(row.id).isEmpty())
        val novel = bindings.bookImporter().importEpubBytes(edition(*winner), id, url, "sample-reader").getOrThrow().novelId
        assertEquals(row.id, novel)
        runner.chaptersArrived()
        sync()
        // The marks are of the other file, whose chapters have other addresses.
        assertEquals(emptyMap<String, String>(), marks(novel))
        val rows = db.chapterDao().getChapterMetadataOnce(novel)
        assertEquals(listOf("Preface", "One", "Two", "Notes", "Notes", "Harbor"), rows.map { it.name })
        assertTrue(rows.all { hasLastingAddress(it.url) })
        // Continue finds the chapter by its name, and says its number in this file.
        assertEquals(SyncIds.chapterId(key, rows.last().url), runner.resumeFor(id, url)?.chapterId)
        detail(false).use { waitFor("Continue chapter 6") }
        db.chapterDao().setRead(rows[0].id, true)
        sync()
        until("winner in the cloud") { locker.refreshStatus(); locker.view(url, id)?.inCloud == true }
    }

    /** The second install once more, after the first one took its file: now it has what was read there. */
    private suspend fun agreedEdition() {
        val novel = checkNotNull(db.novelDao().getBySourceUrl(id, url)).id
        sync()
        val marks = marks(novel)
        assertEquals(setOf("Preface", "One", "Two", "Notes/b", "Harbor"), marks.keys)
        for (read in listOf("Preface", "One", "Notes/b")) assertTrue(marks.getValue(read).startsWith("true"))
        assertEquals("false 0.4 0", marks["Two"])
        assertEquals("Harbor", runner.resumeFor(id, url)?.chapterTitle)
        detail(false).use { waitFor("Continue chapter 6") }
    }

    /** The first install again, with all it had. It deletes its own file and gets the winning one. */
    private suspend fun changedEdition() {
        val novel = checkNotNull(db.novelDao().getBySourceUrl(id, url)).id
        val before = db.chapterDao().getChaptersOnce(novel)
        val mine = mapOf("One" to "true 0.0 0", "Two" to "false 0.4 2", "Notes/b" to "true 0.0 0", "Harbor" to "false 0.3 1", "Epilogue" to "true 0.0 0")
        sync()
        assertEquals("The other install's marks change nothing here", mine, marks(novel))
        val own = checkNotNull(db.novelDao().original(novel)).sha256
        assertFalse(own == locker.view(url, id)?.cloudHash)
        val copies = locker.copyChecks { it == "sample-reader" }
        detail(false).use {
            askToDelete()
            waitFor("Your Book Locker has another edition of this book.")
            pictures("16-delete-other-edition")
            tap("Cancel")
        }
        assertEquals("Another file in the cloud is no copy of this one", BookLockerSync.DeleteWarning.OTHER_EDITION,
            bindings.bookImporter().deleteSourceDownload(id, url, own, copies = copies))
        assertNull(bindings.bookImporter().deleteSourceDownload(id, url, own, confirmed = true, copies = copies))
        sync()
        assertEquals(mine.values.toList(), marks(novel).values.toList())
        assertTrue(locker.download(key))
        assertEquals(locker.view(url, id)?.cloudHash, db.novelDao().original(novel)?.sha256)
        sync()
        // The preface was read on the other install. The epilogue keeps its mark, and no list has it.
        val now = marks(novel)
        assertEquals(mine - "Epilogue" + ("Epilogue without text" to "true 0.0 0") + ("Preface" to "true 0.0 0"), now)
        val listed = db.chapterDao().getChapterMetadataOnce(novel)
        assertEquals(winner.toList(), listed.map { row -> textOf(row.id).let { text -> winner.single { text.contains("The light of $it.") } } })
        assertEquals(listOf(null, before[0].id, before[1].id, before[3].id, before[2].id, before[4].id), listed.map { row -> row.id.takeIf { before.any { old -> old.id == row.id } } })
        assertEquals("Harbor", runner.resumeFor(id, url)?.chapterTitle)
        detail(false).use {
            waitFor("Continue chapter 6")
            tap("Continue chapter 6")
            delay(1200)
            waitFor("The light of Harbor.")
        }
        sync()
        assertEquals(now - "Harbor", marks(novel) - "Harbor")
    }

    /** The source has another file of a book that is here and in the Book Locker, with automatic saving on. */
    private suspend fun redownload() {
        val again = "Download EPUB again"
        val slow = File(root, "slow")
        fun menu() {
            compose.onNodeWithContentDescription("More actions").performClick()
            waitFor("Delete download")
        }
        val novel = db.novelDao().upsert(NovelEntity(sourceId = id, url = url, title = "The Lantern Keeper", author = "Nora Bell", favorite = true,
            thumbnailUrl = cover("lantern")))
        sync()
        pref.set(true)
        book.writeBytes(edition(*earlier))
        detail(true).use {
            delay(1000)
            extension()
            waitFor("Download EPUB")
            compose.onNodeWithContentDescription("More actions").performClick()
            waitFor("Edit details")
            compose.onNodeWithText(again).assertDoesNotExist()
            api.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            tap("Download EPUB")
            until("saved by itself") { locker.view(url, id)?.inCloud == true }
            waitFor("Saved in your Book Locker")
            compose.onNodeWithText(again).assertDoesNotExist()
        }
        val rows = db.chapterDao().getChaptersOnce(novel)
        for (index in listOf(0, 3)) db.chapterDao().setRead(rows[index].id, true)
        db.chapterDao().setReadAnchor(rows[4].id, .3f, 1, 5)
        sync()
        val file = checkNotNull(db.novelDao().original(novel))
        val cloud = checkNotNull(locker.view(url, id)?.cloudHash)
        val marks = marks(novel)
        assertEquals(file.sha256, cloud)
        suspend fun unchanged() {
            assertEquals(file, db.novelDao().original(novel))
            assertEquals(cloud, LocalBooks.sha256(File(context.filesDir, "books/${file.storedAs}")))
            assertEquals(marks, marks(novel))
            assertEquals(rows.map { it.id }, db.chapterDao().getChapterMetadataOnce(novel).map { it.id })
        }

        // The page is left while the new file is on its way.
        book.writeBytes(edition(*winner))
        slow.createNewFile()
        detail(true).use {
            delay(1000)
            extension()
            waitFor("Saved in your Book Locker")
            menu()
            pictures("17-menu")
            tap(again)
            waitFor("Downloading")
        }
        slow.delete()
        delay(1000)
        unchanged()

        detail(true).use {
            delay(1000)
            extension()
            waitFor("Saved in your Book Locker")
            // What comes is no book.
            book.writeText("no book")
            menu()
            tap(again)
            waitFor("Try again.")
            unchanged()
            waitFor("Saved in your Book Locker")

            // Then it is another edition of this one.
            book.writeBytes(edition(*winner))
            tap(again)
            until("another edition") { db.novelDao().original(novel)?.sha256 == LocalBooks.sha256(book) }
            assertFalse(File(context.filesDir, "books/${file.storedAs}").exists())
            assertEquals(marks, marks(novel))
            assertEquals(listOf(null, rows[0].id, rows[1].id, rows[3].id, rows[2].id, rows[4].id),
                db.chapterDao().getChapterMetadataOnce(novel).map { row -> row.id.takeIf { rows.any { old -> old.id == row.id } } })
            compose.onNodeWithText(again).assertDoesNotExist()

            // The Book Locker keeps its file until the reader takes it out.
            sync()
            assertEquals(cloud, locker.view(url, id)?.cloudHash)
            waitFor("Saved in your Book Locker")
            compose.onNodeWithText("Remove from Book Locker").assertIsDisplayed()
            compose.onNodeWithText("Upload to Book Locker").assertDoesNotExist()
        }
    }

    /** The two halves of a short film: this one saves the book, the other opens it with one tap. */
    private suspend fun filmFirst() {
        val category = db.categoryDao().upsert(CategoryEntity(name = "Fiction"))
        val novel = db.novelDao().upsert(NovelEntity(sourceId = id, url = url, title = "The Lantern Keeper",
            author = "Nora Bell", favorite = true, categoryId = category, userRating = 8, thumbnailUrl = cover("lantern")))
        sync()
        detail(true).use {
            delay(1000)
            extension()
            waitFor("Download EPUB")
            delay(1500)
            record("film-first") {
                delay(1500)
                touch("Download EPUB")
                waitFor("Kept on this device only")
                delay(3000)
                touch("Upload to Book Locker")
                waitFor("Saved in your Book Locker")
                delay(3000)
            }
        }
        val chapters = db.chapterDao().getChaptersOnce(novel).sortedBy { it.chapterNumber }
        chapters.take(14).forEach { db.chapterDao().setRead(it.id, true) }
        db.chapterDao().setReadProgress(chapters[14].id, .38f)
        db.readingHistoryDao().upsert(ReadingHistoryEntity(sourcePackage = pkg, novelId = novel, novelUrl = url, novelTitle = "The Lantern Keeper",
            chapterUrl = chapters[14].url, chapterName = chapters[14].name, chapterNumber = 15f, openedAt = System.currentTimeMillis()))
        sync()
    }

    private suspend fun filmSecond() {
        detail(false).use {
            waitFor("Continue chapter 15")
            delay(1500)
            record("film-second") {
                delay(2000)
                touch("Continue chapter 15")
                // Only a wait of the rule draws the page, so nothing else may wait here.
                waitFor("The light")
                delay(4500)
            }
        }
    }

    @Test fun sourceBooks() = runBlocking {
        val role = args.getString("bookDevice")
        assumeTrue(role in listOf("first", "second", "away", "legacy", "after416", "earlier", "winner", "changed", "agreed", "again", "film-first", "film-second"))
        check(Build.HARDWARE in setOf("goldfish", "ranchu"))
        bindings.onboarding().done.set(true)
        bindings.appPreferences().defaultReposSeeded.set(true)
        bindings.uiPreferences().useDynamicColor.set(false)
        // The device is in airplane mode, where the image loader does not try the loopback connection.
        Coil.setImageLoader(context.imageLoader.newBuilder().networkObserverEnabled(false).build())
        bindings.uiPreferences().themeMode.set(ThemeMode.LIGHT)
        TourId.entries.forEach { bindings.tours().completedVersion(it.key).set(Int.MAX_VALUE) }
        bindings.reader().grimoireEasterEggEnabled.set(false)
        bindings.analytics().crashReportsEnabled.set(false)
        bindings.analytics().usageAnalyticsEnabled.set(false)
        val token = File(root, "session").readText().trim()
        // Airplane mode prevents all external traffic. Only adb reverse reaches this test account.
        runner.javaClass.getDeclaredField("network").apply { isAccessible = true }.set(runner, SyncNetwork.AlwaysUsable)
        // The fixture supplies the local account as well as its connection, without a browser sign-in.
        val owner = locker.javaClass.getDeclaredField("signedInAccount").apply { isAccessible = true }
        val previous = owner.get(locker)
        owner.set(locker, { "sample-reader" })
        try {
            runner.start(SyncConnection(SyncSession("sample-reader", "http://127.0.0.1:18946") { token }))
            until("first sync") { runner.status.value is SyncStatus.Synced }
            assertTrue(locker.refreshStatus())
            if (role == "first") firstDevice()
            else if (role == "away") leaveWhileFetching()
            else if (role == "legacy") earlierDownload()
            else if (role == "earlier") earlierEdition()
            else if (role == "winner") winningEdition()
            else if (role == "changed") changedEdition()
            else if (role == "agreed") agreedEdition()
            else if (role == "again") redownload()
            else if (role == "film-first") filmFirst()
            else if (role == "film-second") filmSecond()
            else {
                secondDevice(role == "after416")
                if (role == "second") noFile()
            }
        } catch (failure: Throwable) {
            capture("failure")
            throw failure
        } finally {
            owner.set(locker, previous)
            runner.stop()
        }
    }
}
