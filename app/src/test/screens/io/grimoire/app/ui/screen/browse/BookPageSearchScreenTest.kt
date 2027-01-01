package io.grimoire.app.ui.screen.browse

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import io.grimoire.api.model.filter.Filter
import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.source.feature.SearchSource
import io.grimoire.app.R
import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.preferences.ALL_TAB_CATEGORY_ID
import io.grimoire.app.data.preferences.LibraryDisplayMode
import io.grimoire.app.data.preferences.Preference
import io.grimoire.app.data.sync.BookFileView
import io.grimoire.app.data.sync.BookLockerUsage
import io.grimoire.app.testing.ScreenTest
import io.grimoire.app.ui.component.ChapterItem
import io.grimoire.app.ui.component.MoveToCategoryListDialog
import io.grimoire.app.ui.component.NewCategoryDialogContent
import io.grimoire.app.ui.screen.library.DownloadSnackbar
import io.grimoire.app.ui.screen.library.LibraryBadges
import io.grimoire.app.ui.screen.library.LibraryContent
import io.grimoire.app.ui.screen.library.LibrarySearchStore
import io.grimoire.app.ui.screen.library.LibrarySnackbarHost
import io.grimoire.app.ui.screen.library.LibraryTab
import io.grimoire.app.ui.screen.library.LibraryTopBar
import io.grimoire.app.ui.screen.library.PrivateSnackbar
import io.grimoire.app.ui.screen.reader.ReaderLoadError
import io.grimoire.app.ui.screen.reader.showsWebViewAction
import io.grimoire.app.ui.screen.settings.account.AccountSettingsContent
import io.grimoire.app.ui.theme.GrimoireTheme
import io.grimoire.ui.reader.ReaderColorTheme
import io.grimoire.ui.reader.ReaderError
import io.grimoire.ui.reader.ReaderNotice
import io.grimoire.ui.reader.ReaderTextButton
import io.grimoire.ui.reader.readerColors
import io.grimoire.ui.theme.ThemeMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneId

@Config(qualifiers = "en-rUS-w360dp-h640dp-xhdpi")
class BookPageSearchScreenTest : ScreenTest() {
    private val longChapterName =
        "CHAPTER XX: Jonathan Harker's Journal Continued At Extraordinary Length Across Many Pages"

    private fun assertContinueCutsOnOneLine() {
        val chapter = ChapterEntity(id = 29, novelId = 1, url = "/c/29", name = longChapterName, chapterNumber = 29f)
        val label = readButtonLabel(chapter, continuing = true, fromBook = true, bookTitle = "Dracula")
        compose.setContent {
            GrimoireTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                Column(Modifier.fillMaxWidth()) {
                    ChapterItem(
                        chapter = chapter,
                        note = context.getString(R.string.novel_chapter_part, 29),
                        selected = false,
                        selectionMode = false,
                        allowDownloadChanges = false,
                        onClick = {},
                        onLockedClick = {},
                        onToggleSelection = null,
                        onDownload = {},
                        onCancelDownload = {},
                        onDeleteDownload = {},
                        onRedownload = {},
                    )
                    NovelContinueButton(label = label, onClick = {})
                }
            }
        }
        for (expected in listOf(longChapterName, context.getString(R.string.novel_continue_named, longChapterName))) {
            val node = compose.onNodeWithText(expected)
            node.assertIsDisplayed()
            val layouts = mutableListOf<TextLayoutResult>()
            node.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
            assertEquals(1, layouts.single().lineCount)
            assertTrue(layouts.single().hasVisualOverflow)
            assertTrue(node.getUnclippedBoundsInRoot().right <= 360.dp)
        }
    }

    @Test fun continueButtonCutsLongNameOnOneLineAtDefaultFont() = assertContinueCutsOnOneLine()

    @Config(fontScale = 1.3f)
    @Test fun continueButtonCutsLongNameOnOneLineAtFont13() = assertContinueCutsOnOneLine()

    @Config(fontScale = 2.0f)
    @Test fun continueButtonCutsLongNameOnOneLineAtFont20() = assertContinueCutsOnOneLine()

    private fun assertContinueNeverCoversBookLockerCard() {
        val keptLocal = BookFileView(local = true, inCloud = false, syncing = true, keptLocal = true, source = true, canUpload = true)
        val continueText = context.getString(R.string.novel_continue_named, "CHAPTER XX")
        val uploadText = context.getString(R.string.book_locker_upload)
        val keptText = context.getString(R.string.book_locker_kept_local)
        val label = ReadButtonLabel(R.string.novel_continue_named, "CHAPTER XX")
        compose.setContent {
            GrimoireTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                Scaffold(
                    bottomBar = { NovelContinueButton(label = label, onClick = {}) },
                ) { padding ->
                    LazyColumn(
                        modifier = Modifier.fillMaxSize().padding(padding),
                        contentPadding = PaddingValues(bottom = 16.dp),
                    ) {
                        item(key = "header") { Box(Modifier.fillMaxWidth().height(260.dp)) { Text("Dracula") } }
                        item(key = "desc") { Box(Modifier.fillMaxWidth().height(160.dp)) { Text("Synopsis") } }
                        item(key = "locker") {
                            BookLockerCard(
                                view = keptLocal,
                                onDownload = {},
                                onRemove = {},
                                onUploadAgain = {},
                                onSignIn = {},
                            )
                        }
                        items((1..12).toList(), key = { "ch_$it" }) { i ->
                            ChapterItem(
                                chapter = ChapterEntity(id = i.toLong(), novelId = 1, url = "/c/$i", name = "CHAPTER $i", chapterNumber = i.toFloat()),
                                selected = false,
                                selectionMode = false,
                                allowDownloadChanges = false,
                                onClick = {},
                                onLockedClick = {},
                                onToggleSelection = null,
                                onDownload = {},
                                onCancelDownload = {},
                                onDeleteDownload = {},
                                onRedownload = {},
                            )
                        }
                    }
                }
            }
        }
        val continueButton = compose.onNodeWithText(continueText)
        val list = compose.onNode(hasScrollAction())
        fun assertListEndsAboveContinue() {
            assertTrue(list.getUnclippedBoundsInRoot().bottom <= continueButton.getUnclippedBoundsInRoot().top)
        }
        continueButton.assertIsDisplayed()
        assertListEndsAboveContinue()

        list.performScrollToKey("locker")
        compose.onNodeWithText(uploadText).assertIsDisplayed()
        assertListEndsAboveContinue()
        assertTrue(compose.onNodeWithText(uploadText).getUnclippedBoundsInRoot().bottom <= continueButton.getUnclippedBoundsInRoot().top)
        assertTrue(compose.onNodeWithText(keptText).getUnclippedBoundsInRoot().bottom <= continueButton.getUnclippedBoundsInRoot().top)

        list.performScrollToKey("ch_12")
        compose.onNodeWithText("CHAPTER 12").assertIsDisplayed()
        assertListEndsAboveContinue()
    }

    @Test fun continueButtonNeverCoversBookLockerCard() = assertContinueNeverCoversBookLockerCard()

    @Config(fontScale = 1.3f)
    @Test fun continueButtonNeverCoversBookLockerCardAtFont13() = assertContinueNeverCoversBookLockerCard()

    @Test fun duplicateChapterTitlesShowQuietPartNumberAndOtherDeviceNoteAppearsUnderDownload() {
        val chapters = listOf(
            ChapterEntity(id = 1, novelId = 1, url = "/c/1", name = "Cover", chapterNumber = 1f),
            ChapterEntity(id = 2, novelId = 1, url = "/c/2", name = "Dracula", chapterNumber = 2f),
            ChapterEntity(id = 3, novelId = 1, url = "/c/3", name = "Dracula", chapterNumber = 3f),
            ChapterEntity(id = 4, novelId = 1, url = "/c/4", name = "CHAPTER XX", chapterNumber = 4f),
        )
        val withPart = chaptersNeedingPartNumber(chapters, "Dracula: Includes the short story")
        val note = context.getString(R.string.book_locker_not_uploaded_other_device)
        compose.setContent {
            GrimoireTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                Column(Modifier.fillMaxSize()) {
                    EpubDownloadItem(
                        state = BookDownloadState.Idle,
                        hasBook = false,
                        primary = true,
                        onDownload = {},
                        note = note,
                    )
                    chapters.forEach { chapter ->
                        ChapterItem(
                            chapter = chapter,
                            note = if (chapter.id in withPart) context.getString(R.string.novel_chapter_part, chapter.chapterNumber.toInt()) else null,
                            selected = false,
                            selectionMode = false,
                            allowDownloadChanges = false,
                            onClick = {},
                            onLockedClick = {},
                            onToggleSelection = null,
                            onDownload = {},
                            onCancelDownload = {},
                            onDeleteDownload = {},
                            onRedownload = {},
                        )
                    }
                }
            }
        }
        compose.onNodeWithText(context.getString(R.string.novel_download_epub)).assertIsDisplayed()
        val noteNode = compose.onNodeWithText(note)
        noteNode.assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        noteNode.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        val layout = layouts.single()
        if (layout.lineCount == 2) {
            // Balanced wrapping avoids a 1-2 word orphan stub on the second line.
            val firstLineChars = layout.getLineEnd(0) - layout.getLineStart(0)
            val secondLineChars = layout.getLineEnd(1) - layout.getLineStart(1)
            assertTrue("Expected balanced lines, got $firstLineChars / $secondLineChars", secondLineChars >= firstLineChars / 2)
        }
        compose.onNodeWithText(context.getString(R.string.novel_chapter_part, 2)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.novel_chapter_part, 3)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.novel_chapter_part, 1)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.novel_chapter_part, 4)).assertDoesNotExist()
    }

    @Test fun continueButtonShowsDownloadingForCloudFetchAndKeepsLabelForLocalRepair() {
        var busy by mutableStateOf(true)
        var downloading by mutableStateOf(true)
        var clicks = 0
        val label = ReadButtonLabel(R.string.novel_continue_named, "CHAPTER XX")
        compose.setContent {
            GrimoireTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                NovelContinueButton(label = label, onClick = { clicks++ }, busy = busy, downloading = downloading)
            }
        }
        val downloadingNode = compose.onNodeWithText(context.getString(R.string.novel_downloading))
        downloadingNode.assertIsDisplayed().assertIsNotEnabled()
        downloadingNode.performClick()
        compose.runOnIdle { assertEquals(0, clicks) }

        // Local EPUB repair is busy/disabled without falsely claiming to be downloading.
        compose.runOnIdle { downloading = false }
        compose.onNodeWithText(context.getString(R.string.novel_downloading)).assertDoesNotExist()
        val repairNode = compose.onNodeWithText(context.getString(R.string.novel_continue_named, "CHAPTER XX"))
        repairNode.assertIsDisplayed().assertIsNotEnabled()
        repairNode.performClick()
        compose.runOnIdle { assertEquals(0, clicks) }

        compose.runOnIdle { busy = false }
        val continueBtn = compose.onNodeWithText(context.getString(R.string.novel_continue_named, "CHAPTER XX"))
        continueBtn.assertIsDisplayed().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, clicks) }
    }

    @Test fun pinnedSearchNeverWidensOnSwipeOrReturnFromResultAndSeedsEntryOnlyOnce() {
        val queried = mutableListOf<String>()
        val pinsFlow = MutableStateFlow(setOf("pkg.pin"))
        val pins = object : Preference<Set<String>> {
            override fun key() = "browse_pinned_sources"
            override fun defaultValue() = emptySet<String>()
            override fun changes() = pinsFlow
            override suspend fun set(value: Set<String>) { pinsFlow.value = value }
        }
        val targets = listOf(
            SearchTarget(
                name = "Pinned Shelf",
                packageName = "pkg.pin",
                source = object : SearchSource {
                    override val name = "Pinned Shelf"
                    override val lang = Language.EN
                    override suspend fun getNovelDetails(novel: Novel) = novel
                    override suspend fun searchNovels(query: String, page: Int, filters: List<Filter<*>>): List<Novel> {
                        queried += "pin:$query"
                        return listOf(Novel(url = "/pin", title = "Pinned Result", language = Language.EN))
                    }
                },
            ),
            SearchTarget(
                name = "Other Shelf",
                packageName = "pkg.other",
                source = object : SearchSource {
                    override val name = "Other Shelf"
                    override val lang = Language.EN
                    override suspend fun getNovelDetails(novel: Novel) = novel
                    override suspend fun searchNovels(query: String, page: Int, filters: List<Filter<*>>): List<Novel> {
                        queried += "other:$query"
                        return listOf(Novel(url = "/other", title = "Other Result", language = Language.EN))
                    }
                },
            ),
        )
        var showingSearch by mutableStateOf(true)
        val entryHandle = SavedStateHandle()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val search = GlobalSearch(scope, pins, {}, { targets }, { it.message.orEmpty() })
            compose.setContent {
                GrimoireTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                    if (showingSearch) {
                        LaunchedEffect("entry-1", "Seed A") {
                            search.attachEntry("entry-1", entryHandle, "Seed A", allowDraftSave = true)
                        }
                        GlobalSearchContent(
                            search = search,
                            libraryKeys = emptySet(),
                            pinned = setOf("pkg.pin"),
                            snackbarHostState = remember { SnackbarHostState() },
                            onNavigateBack = {},
                            savedStateHandle = entryHandle,
                            allowDraftSave = true,
                        )
                    }
                }
            }
            compose.waitForIdle()
            assertEquals(listOf("pin:Seed A"), queried)
            compose.onNodeWithText("Pinned Result").assertIsDisplayed()

            // Horizontal swiping across the results must not switch tabs or widen to unpinned sources.
            compose.onRoot().performTouchInput { swipeLeft() }
            compose.waitForIdle()
            assertEquals(listOf("pin:Seed A"), queried)
            assertEquals(SearchTab.PINNED, search.selectedTab.value)

            // Leave GlobalSearchContent (as when opening a result) and return: neither query nor tab changes.
            compose.runOnIdle {
                search.setQuery("Edited B")
                search.submitSearch(pinnedOnly = true)
            }
            compose.waitForIdle()
            compose.runOnIdle { showingSearch = false }
            compose.waitForIdle()
            compose.runOnIdle { showingSearch = true }
            compose.waitForIdle()
            assertEquals("Edited B", search.submittedQuery.value)
            assertEquals(SearchTab.PINNED, search.selectedTab.value)
            assertEquals(listOf("pin:Seed A", "pin:Edited B"), queried)

            // Explicitly tapping All widens only the current submission, then returning keeps All and Edited B.
            compose.onNodeWithText(context.getString(R.string.global_search_tab_all)).performClick()
            compose.waitForIdle()
            assertEquals(listOf("pin:Seed A", "pin:Edited B", "other:Edited B"), queried)
            compose.onNodeWithText("Other Result").assertIsDisplayed()

            compose.runOnIdle { showingSearch = false }
            compose.waitForIdle()
            compose.runOnIdle { showingSearch = true }
            compose.waitForIdle()
            assertEquals("Edited B", search.submittedQuery.value)
            assertEquals(SearchTab.ALL, search.selectedTab.value)
            assertEquals(listOf("pin:Seed A", "pin:Edited B", "other:Edited B"), queried)
        } finally {
            scope.cancel()
        }
    }

    @Test fun globalSearchTabsKeepIndependentScrollPositions() {
        val pinsFlow = MutableStateFlow(setOf("pkg.pin"))
        val pins = object : Preference<Set<String>> {
            override fun key() = "browse_pinned_sources"
            override fun defaultValue() = emptySet<String>()
            override fun changes() = pinsFlow
            override suspend fun set(value: Set<String>) { pinsFlow.value = value }
        }
        fun makeTarget(pkg: String, title: String) = SearchTarget(
            name = title,
            packageName = pkg,
            source = object : SearchSource {
                override val name = title
                override val lang = Language.EN
                override suspend fun getNovelDetails(novel: Novel) = novel
                override suspend fun searchNovels(query: String, page: Int, filters: List<Filter<*>>): List<Novel> =
                    listOf(Novel(url = "/$pkg", title = "$title Book", language = Language.EN))
            },
        )
        val targets = listOf(makeTarget("pkg.pin", "Pinned Source")) +
            (1..12).map { i -> makeTarget("pkg.s$i", "Shelf ${i.toString().padStart(2, '0')}") }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val search = GlobalSearch(scope, pins, {}, { targets }, { it.message.orEmpty() })
            compose.setContent {
                GrimoireTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                    GlobalSearchContent(
                        search = search,
                        libraryKeys = emptySet(),
                        pinned = setOf("pkg.pin"),
                        snackbarHostState = remember { SnackbarHostState() },
                        onNavigateBack = {},
                    )
                }
            }
            compose.runOnIdle {
                search.setQuery("Harbor")
                search.submitSearch(pinnedOnly = true)
            }
            compose.waitForIdle()

            // Open All and scroll deep into the long list.
            compose.onNodeWithText(context.getString(R.string.global_search_tab_all)).performClick()
            compose.waitForIdle()
            compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
                .performScrollToKey("header_pkg.s12")
            compose.waitForIdle()
            val scrolledIndex = search.listStates.getValue(SearchTab.ALL).firstVisibleItemIndex
            assertTrue("Expected All tab to scroll down, got index $scrolledIndex", scrolledIndex >= 8)

            // Switch to the 1-source Pinned tab, then return to All: All keeps its scrolled index.
            compose.onNodeWithText(context.getString(R.string.global_search_tab_pinned)).performClick()
            compose.waitForIdle()
            assertEquals(0, search.listStates.getValue(SearchTab.PINNED).firstVisibleItemIndex)

            compose.onNodeWithText(context.getString(R.string.global_search_tab_all)).performClick()
            compose.waitForIdle()
            assertEquals(scrolledIndex, search.listStates.getValue(SearchTab.ALL).firstVisibleItemIndex)
        } finally {
            scope.cancel()
        }
    }

    @Test fun pinnedSearchWithUnsearchablePinKeepsTabsAndExtendsOnlyWhenUserOpensWiderTab() {
        val queried = mutableListOf<String>()
        val pinsFlow = MutableStateFlow(setOf("pkg.unsearchable"))
        val pins = object : Preference<Set<String>> {
            override fun key() = "browse_pinned_sources"
            override fun defaultValue() = emptySet<String>()
            override fun changes() = pinsFlow
            override suspend fun set(value: Set<String>) { pinsFlow.value = value }
        }
        val otherTarget = SearchTarget(
            name = "Catalog Books",
            packageName = "pkg.catalog",
            source = object : SearchSource {
                override val name = "Catalog Books"
                override val lang = Language.EN
                override suspend fun getNovelDetails(novel: Novel) = novel
                override suspend fun searchNovels(query: String, page: Int, filters: List<Filter<*>>): List<Novel> {
                    queried += query
                    return listOf(Novel(url = "/harbor", title = "The Glass Harbor", language = Language.EN))
                }
            },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val search = GlobalSearch(scope, pins, {}, { listOf(otherTarget) }, { it.message.orEmpty() })
            compose.setContent {
                GrimoireTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                    GlobalSearchContent(
                        search = search,
                        libraryKeys = emptySet(),
                        pinned = setOf("pkg.unsearchable"),
                        snackbarHostState = remember { SnackbarHostState() },
                        onNavigateBack = {},
                    )
                }
            }
            compose.runOnIdle {
                search.setQuery("Private Title")
                search.submitSearch(pinnedOnly = true)
            }
            compose.waitForIdle()
            assertEquals(emptyList<String>(), queried)
            compose.onNodeWithText(context.getString(R.string.global_search_tab_pinned)).assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.global_search_tab_all)).assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.global_search_no_results_found)).assertIsDisplayed()

            compose.onNodeWithText(context.getString(R.string.global_search_tab_all)).performClick()
            compose.waitUntil(timeoutMillis = 2_000) { queried.isNotEmpty() }
            compose.waitForIdle()
            assertEquals(listOf("Private Title"), queried)
            compose.onNodeWithText("The Glass Harbor").assertIsDisplayed()
        } finally {
            scope.cancel()
        }
    }

    @Test fun systemBackDuringRetryCancelsInFlightRequestClearsSearchAndIgnoresLateReply() {
        val retryGate = CompletableDeferred<List<Novel>>()
        var attempts = 0
        val pinsFlow = MutableStateFlow(emptySet<String>())
        val pins = object : Preference<Set<String>> {
            override fun key() = "browse_pinned_sources"
            override fun defaultValue() = emptySet<String>()
            override fun changes() = pinsFlow
            override suspend fun set(value: Set<String>) { pinsFlow.value = value }
        }
        val flakyTarget = SearchTarget(
            name = "Catalog Books",
            packageName = "pkg.catalog",
            source = object : SearchSource {
                override val name = "Catalog Books"
                override val lang = Language.EN
                override suspend fun getNovelDetails(novel: Novel) = novel
                override suspend fun searchNovels(query: String, page: Int, filters: List<Filter<*>>): List<Novel> {
                    attempts++
                    if (attempts == 1) throw RuntimeException("timeout")
                    return withContext(NonCancellable) { retryGate.await() }
                }
            },
        )
        var navigatedBack = 0
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val search = GlobalSearch(scope, pins, {}, { listOf(flakyTarget) }, { "This took too long. Try again." })
            compose.setContent {
                GrimoireTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                    GlobalSearchContent(
                        search = search,
                        libraryKeys = emptySet(),
                        pinned = emptySet(),
                        snackbarHostState = remember { SnackbarHostState() },
                        onNavigateBack = { navigatedBack++ },
                    )
                }
            }
            compose.runOnIdle {
                search.setQuery("Harbor")
                search.submitSearch(pinnedOnly = false)
            }
            compose.waitForIdle()
            compose.onNodeWithText("This took too long. Try again.").assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.global_search_no_results_found)).assertDoesNotExist()

            val retryNode = compose.onNodeWithContentDescription(
                context.getString(R.string.global_search_retry_source_a11y, "Catalog Books"),
            ).assertIsDisplayed()
            val retryBounds = retryNode.getUnclippedBoundsInRoot()
            assertTrue("Retry touch height ${retryBounds.bottom - retryBounds.top} must be >= 48.dp", retryBounds.bottom - retryBounds.top >= 48.dp)
            assertTrue("Retry touch width ${retryBounds.right - retryBounds.left} must be >= 48.dp", retryBounds.right - retryBounds.left >= 48.dp)

            retryNode.performClick()
            compose.waitForIdle()
            assertEquals(2, attempts)
            assertTrue(search.isSearching.value)

            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            compose.waitForIdle()
            assertEquals(1, navigatedBack)
            assertNull(search.submittedQuery.value)
            assertEquals("", search.searchQuery.value)
            assertFalse(search.isSearching.value)
            assertTrue(search.searchResults.value.isEmpty())

            compose.runOnIdle {
                retryGate.complete(listOf(Novel(url = "/late", title = "Late Harbor", language = Language.EN)))
            }
            compose.waitForIdle()
            assertFalse(search.isSearching.value)
            assertTrue(search.searchResults.value.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test fun lookbackNoticeGoesBackOrDismisses() {
        var wentBack = 0
        var noticeVisible by mutableStateOf(true)
        compose.setContent {
            GrimoireTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                Box(Modifier.fillMaxSize()) {
                    if (noticeVisible) {
                        ReaderNotice(
                            message = context.getString(R.string.reader_return_previous, "V. In the Golden Age"),
                            colors = ReaderColorTheme.LIGHT.readerColors,
                            onDismiss = { noticeVisible = false },
                            actionLabel = context.getString(R.string.reader_return_go_back),
                            onAction = { wentBack++; noticeVisible = false },
                            modifier = Modifier.align(Alignment.BottomCenter),
                        )
                    }
                }
            }
        }
        compose.onNodeWithText(context.getString(R.string.reader_return_previous, "V. In the Golden Age")).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.reader_return_go_back)).performClick()
        compose.runOnIdle { assertEquals(1, wentBack) }
        compose.onNodeWithText(context.getString(R.string.reader_return_go_back)).assertDoesNotExist()
    }

    @Test fun offlineUndownloadedChapterExplainsAndOmitsOpenWebsite() {
        var retried = 0
        val offline = ReaderLoadError.OFFLINE
        val colors = ReaderColorTheme.LIGHT.readerColors
        compose.setContent {
            GrimoireTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                Box(Modifier.fillMaxSize()) {
                    ReaderError(
                        message = context.getString(offline.message),
                        colors = colors,
                        modifier = Modifier.align(Alignment.Center),
                        title = offline.title?.let(context::getString),
                    ) {
                        ReaderTextButton(context.getString(R.string.action_retry), colors) { retried++ }
                        if (offline.showsWebViewAction()) {
                            ReaderTextButton(context.getString(R.string.action_open_in_webview), colors) {}
                        }
                    }
                }
            }
        }
        compose.onNodeWithText(context.getString(R.string.reader_offline_not_downloaded_title)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.reader_offline_not_downloaded_body)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.action_open_in_webview)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.action_retry)).performClick()
        compose.runOnIdle { assertEquals(1, retried) }
    }

    @Test fun moveToCategoryCreatesAndPicksNewCategory() {
        val categories = listOf(
            CategoryEntity(id = 1L, name = "Default", order = 0, isDefault = true),
            CategoryEntity(id = 2L, name = "Reading", order = 1),
        )
        var openedNewCategory = 0
        compose.setContent {
            GrimoireTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                MoveToCategoryListDialog(
                    categories = categories,
                    count = 1,
                    onSelect = {},
                    onDismiss = {},
                    currentCategoryId = null,
                    showCurrent = true,
                    onNewCategoryClick = { openedNewCategory++ },
                )
            }
        }
        val readingBounds = compose.onNodeWithText("Reading").assertIsDisplayed().getUnclippedBoundsInRoot()
        val newCatNode = compose.onNodeWithText(context.getString(R.string.library_new_category)).assertIsDisplayed()
        assertTrue(newCatNode.getUnclippedBoundsInRoot().top >= readingBounds.bottom)

        // List step up to the tap without opening a second Dialog window with a focused text field.
        newCatNode.performClick()
        compose.runOnIdle { assertEquals(1, openedNewCategory) }
    }

    @Test fun newCategoryDialogContentValidatesTrimsSubmitsOnceAndGoesBack() {
        val created = mutableListOf<String>()
        var dismissed = 0
        var instance by mutableStateOf(0)
        compose.setContent {
            GrimoireTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                androidx.compose.runtime.key(instance) {
                    // The dialog's content without its window, where a text field never comes to rest here.
                    NewCategoryDialogContent(
                        onCreate = { created += it },
                        onDismiss = { dismissed++ },
                    )
                }
            }
        }
        val saveButton = compose.onNodeWithText(context.getString(R.string.action_save))
        val backButton = compose.onNodeWithText(context.getString(R.string.action_back))
        val field = compose.onNode(hasSetTextAction())

        // Empty and whitespace-only names keep Save disabled.
        compose.onNodeWithText(context.getString(R.string.library_new_category)).assertIsDisplayed()
        saveButton.assertIsNotEnabled()
        field.performTextInput("   ")
        saveButton.assertIsNotEnabled()

        // Save delivers the trimmed name once.
        field.performTextReplacement("  Sofa reads  ")
        saveButton.assertIsEnabled().performClick()
        saveButton.assertIsNotEnabled()
        compose.runOnIdle { assertEquals(listOf("Sofa reads"), created) }

        // IME Done delivers the trimmed name once.
        compose.runOnIdle { instance++ }
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).performTextInput("  Night shelf  ")
        compose.onNode(hasSetTextAction()).performImeAction()
        compose.onNodeWithText(context.getString(R.string.action_save)).assertIsNotEnabled()
        compose.runOnIdle { assertEquals(listOf("Sofa reads", "Night shelf"), created) }

        // Back leads back to the category list.
        backButton.performClick()
        compose.runOnIdle { assertEquals(1, dismissed) }
    }

    @Config(qualifiers = "en-rUS-w640dp-h320dp-xhdpi")
    @Test fun moveToCategoryKeepsNewCategoryVisibleOnShortLandscapeDisplay() {
        val categories = (1..15).map { i ->
            CategoryEntity(id = i.toLong(), name = "Shelf $i", order = i - 1, isDefault = i == 1)
        }
        var openedNewCategory = 0
        compose.setContent {
            GrimoireTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                MoveToCategoryListDialog(
                    categories = categories,
                    count = 3,
                    onSelect = {},
                    onDismiss = {},
                    currentCategoryId = null,
                    showCurrent = false,
                    onNewCategoryClick = { openedNewCategory++ },
                )
            }
        }
        val newCatNode = compose.onNodeWithText(context.getString(R.string.library_new_category)).assertIsDisplayed()
        val bounds = newCatNode.getUnclippedBoundsInRoot()
        assertTrue("New category row must keep non-zero height, got $bounds", bounds.bottom - bounds.top >= 24.dp)
        newCatNode.performClick()
        compose.runOnIdle { assertEquals(1, openedNewCategory) }
    }

    @Test fun lockedLibrarySnackbarHostSuppressesPrivateNoticesImmediately() {
        var unlocked by mutableStateOf(true)
        val hostState = SnackbarHostState()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            compose.setContent {
                GrimoireTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                    LibrarySnackbarHost(hostState = hostState, isUnlocked = unlocked)
                }
            }

            scope.launch { hostState.showSnackbar(PrivateSnackbar("Updating Secret…")) }
            compose.waitForIdle()
            compose.onNodeWithText("Updating Secret…").assertIsDisplayed()

            compose.runOnIdle { unlocked = false }
            compose.onNodeWithText("Updating Secret…").assertDoesNotExist()
            compose.runOnIdle { hostState.currentSnackbarData?.dismiss() }
            compose.waitForIdle()

            compose.runOnIdle { unlocked = true }
            scope.launch { hostState.showSnackbar(DownloadSnackbar("3 downloads queued", sensitive = true)) }
            compose.waitForIdle()
            compose.onNodeWithText("3 downloads queued").assertIsDisplayed()

            compose.runOnIdle { unlocked = false }
            compose.onNodeWithText("3 downloads queued").assertDoesNotExist()
            compose.runOnIdle { hostState.currentSnackbarData?.dismiss() }
            compose.waitForIdle()

            scope.launch { hostState.showSnackbar(DownloadSnackbar("2 downloads queued", sensitive = false)) }
            compose.waitForIdle()
            compose.onNodeWithText("2 downloads queued").assertIsDisplayed()
        } finally {
            scope.cancel()
        }
    }

    @Test fun privateLibrarySearchNeverSavesToRegistryAndVanishesOnFirstLockedFrame() {
        val unlockedFlow = MutableStateFlow(true)
        val savedHandle = SavedStateHandle()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var registry = SaveableStateRegistry(restoredValues = null) { true }
        var screenGeneration by mutableStateOf(0)
        try {
            val store = LibrarySearchStore(savedHandle, unlockedFlow, scope)
            compose.setContent {
                GrimoireTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                    androidx.compose.runtime.key(screenGeneration) {
                        CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                            val isUnlocked by unlockedFlow.collectAsState()
                            val searchState by store.state.collectAsState()
                            val visibleSearch = searchState.visible(isUnlocked)
                            var sawPrivate by remember { mutableStateOf(false) }
                            if (visibleSearch.isPrivate) sawPrivate = true
                            LibraryTopBar(
                                isUnlocked = isUnlocked,
                                currentCategory = null,
                                searchActive = visibleSearch.active,
                                searchQuery = visibleSearch.query,
                                onSearchQueryChange = store::set,
                                onCloseSearch = store::close,
                                onTitleLongPress = {},
                                onLock = {
                                    store.clearPrivateOnLock()
                                    unlockedFlow.value = false
                                },
                                onUpdateLibrary = {},
                                onUpdateCategory = {},
                                onImportBook = {},
                                onManageCategories = {},
                                saveSearchState = !isUnlocked && !visibleSearch.isPrivate,
                                exitSearchImmediately = !isUnlocked && sawPrivate,
                                privateSearchEpoch = visibleSearch.privateEpoch,
                                onPrivateSearchQueryChange = { value, epoch -> store.set(value, epoch) },
                            )
                        }
                    }
                }
            }

            compose.runOnIdle {
                store.open()
                store.set("Secret Hidden Book")
            }
            compose.waitForIdle()
            compose.onNodeWithText("Secret Hidden Book").assertIsDisplayed()

            // Saved state registry and SavedStateHandle must contain nothing of the private text.
            val savedMap = compose.runOnIdle { registry.performSave() }
            assertFalse("Private text must never enter Compose saved state: $savedMap", savedMap.toString().contains("Secret Hidden Book"))
            assertEquals("", savedHandle.get<String>("library_search_query").orEmpty())

            // Lock with autoAdvance disabled: zero exit-animation frames may show the private text.
            compose.mainClock.autoAdvance = false
            try {
                unlockedFlow.value = false
                store.clearPrivateOnLock()
                compose.mainClock.advanceTimeByFrame()
                compose.onNodeWithText("Secret Hidden Book").assertDoesNotExist()
            } finally {
                compose.mainClock.autoAdvance = true
            }

            // Recreating the screen from saved state while locked shows nothing for even one frame.
            compose.runOnIdle {
                registry = SaveableStateRegistry(restoredValues = savedMap) { true }
                screenGeneration++
            }
            compose.waitForIdle()
            compose.onNodeWithText("Secret Hidden Book").assertDoesNotExist()
        } finally {
            scope.cancel()
        }
    }

    @Test fun libraryDoesNotFlickerLoaderOnQuickStart() {
        var restored by mutableStateOf(false)
        var favoritesLoaded by mutableStateOf(false)
        var displayedTabs by mutableStateOf<List<LibraryTab>>(emptyList())
        var displayedNovels by mutableStateOf<List<NovelEntity>?>(null)

        compose.setContent {
            GrimoireTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                val pagerState = rememberPagerState(pageCount = { displayedTabs.size.coerceAtLeast(1) })
                LibraryContent(
                    padding = PaddingValues(0.dp),
                    restored = restored,
                    favoritesLoaded = favoritesLoaded,
                    libraryHasNovels = false,
                    tabs = listOf(context.getString(R.string.library_all)),
                    displayedTabs = displayedTabs,
                    displayedNovels = displayedNovels,
                    pagerState = pagerState,
                    chapterStats = emptyMap(),
                    badges = LibraryBadges(),
                    epubSourceIds = emptySet(),
                    cloudBooks = emptyMap(),
                    displayMode = LibraryDisplayMode.GRID,
                    gridColumns = 3,
                    selectedIds = emptySet(),
                    selectionMode = false,
                    searchActive = false,
                    searchQuery = "",
                    isFilterActive = false,
                    scrollToTopSignal = 0,
                    onOpenNovel = {},
                    onToggleSelection = {},
                    onClearSearch = {},
                    onClearFilters = {},
                    onBrowse = {},
                    onImportBook = {},
                    onOpenSearch = {},
                    onOpenFilter = {},
                    loaderDelayMillis = 1_500L,
                )
            }
        }

        // Before the delay elapses: neither spinner nor empty state appears.
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.library_empty_title)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.library_filter_and_sort)).assertDoesNotExist()

        // Fast DB answer clears loading before the delay fires, so no loader ever flashes.
        compose.runOnIdle {
            displayedTabs = listOf(LibraryTab(ALL_TAB_CATEGORY_ID, null, emptyList(), hasNovels = false))
            displayedNovels = emptyList()
            favoritesLoaded = true
            restored = true
        }
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.library_empty_title)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.library_filter_and_sort)).assertIsDisplayed()
    }

    @Test fun libraryShowsLoaderAfterDelayAndEmptyStateOnlyAfterDbAnswers() {
        var restored by mutableStateOf(false)
        var favoritesLoaded by mutableStateOf(false)
        var displayedTabs by mutableStateOf<List<LibraryTab>>(emptyList())
        var displayedNovels by mutableStateOf<List<NovelEntity>?>(null)

        compose.setContent {
            GrimoireTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                val pagerState = rememberPagerState(pageCount = { displayedTabs.size.coerceAtLeast(1) })
                LibraryContent(
                    padding = PaddingValues(0.dp),
                    restored = restored,
                    favoritesLoaded = favoritesLoaded,
                    libraryHasNovels = false,
                    tabs = listOf(context.getString(R.string.library_all)),
                    displayedTabs = displayedTabs,
                    displayedNovels = displayedNovels,
                    pagerState = pagerState,
                    chapterStats = emptyMap(),
                    badges = LibraryBadges(),
                    epubSourceIds = emptySet(),
                    cloudBooks = emptyMap(),
                    displayMode = LibraryDisplayMode.GRID,
                    gridColumns = 3,
                    selectedIds = emptySet(),
                    selectionMode = false,
                    searchActive = false,
                    searchQuery = "",
                    isFilterActive = false,
                    scrollToTopSignal = 0,
                    onOpenNovel = {},
                    onToggleSelection = {},
                    onClearSearch = {},
                    onClearFilters = {},
                    onBrowse = {},
                    onImportBook = {},
                    onOpenSearch = {},
                    onOpenFilter = {},
                )
            }
        }

        // Empty state never shows before the DB responds, even after the loader appears.
        compose.waitUntil(timeoutMillis = 2_000) {
            compose.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.library_empty_title)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.library_filter_and_sort)).assertDoesNotExist()

        // Once the first DB answer arrives empty, the spinner hides and the empty state shows.
        compose.runOnIdle {
            displayedTabs = listOf(LibraryTab(ALL_TAB_CATEGORY_ID, null, emptyList(), hasNovels = false))
            displayedNovels = emptyList()
            favoritesLoaded = true
            restored = true
        }
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.library_empty_title)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.library_filter_and_sort)).assertIsDisplayed()
    }

    @Test fun accountShowsLocalizedTrialEndDateEndedAndPlainFallback() {
        val account = AccountState.SignedIn(AccountInfo("Reader", "reader@example.org", null))
        var usage by mutableStateOf(BookLockerUsage(107_000L, 500_000_000L, trial = true, trialEndsAt = "2027-01-14T04:26:00Z"))
        var now by mutableStateOf(Instant.parse("2027-01-01T12:00:00Z"))
        var zone by mutableStateOf(ZoneId.of("UTC"))

        compose.setContent {
            GrimoireTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                AccountSettingsContent(
                    state = AccountSyncState(account),
                    bookLockerUsage = usage,
                    onNavigateBack = {},
                    onSignIn = {},
                    onSignOut = {},
                    onSyncNow = {},
                    onTakeLibrary = {},
                    onRetryRestore = {},
                    onForgetSavedSignIn = {},
                    onDismissProblem = {},
                    now = now,
                    zone = zone,
                )
            }
        }

        compose.onNodeWithContentDescription("Trial, ends January 14", substring = true)
            .performScrollTo().assertIsDisplayed()

        // Different timezone shifts UTC 04:26 back to Jan 13; different year includes 2027.
        compose.runOnIdle {
            now = Instant.parse("2026-12-31T20:00:00Z")
            zone = ZoneId.of("America/Los_Angeles")
        }
        compose.onNodeWithContentDescription("Trial, ends January 13, 2027", substring = true)
            .performScrollTo().assertIsDisplayed()

        // Passed trial moment shows Trial ended even while billingStatus is still trialing.
        compose.runOnIdle {
            now = Instant.parse("2027-01-15T00:00:00Z")
            zone = ZoneId.of("UTC")
        }
        compose.onNodeWithContentDescription(context.getString(R.string.book_locker_trial_ended), substring = true)
            .performScrollTo().assertIsDisplayed()

        // Missing or unreadable date falls back to "(Trial)".
        compose.runOnIdle {
            usage = BookLockerUsage(107_000L, 500_000_000L, trial = true, trialEndsAt = null)
        }
        compose.onNodeWithContentDescription("(Trial)", substring = true)
            .performScrollTo().assertIsDisplayed()

        // Active / non-trial state shows no trial text.
        compose.runOnIdle {
            usage = BookLockerUsage(107_000L, 500_000_000L, trial = false, trialEndsAt = "2027-01-14T04:26:00Z")
        }
        compose.onNodeWithContentDescription("Trial", substring = true).assertDoesNotExist()
    }
}
