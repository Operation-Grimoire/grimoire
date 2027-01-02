package io.grimoire.app.ui.screen.browse

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.inspector.WindowInspector
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.app.R
import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.preferences.LibraryDisplayMode
import io.grimoire.app.data.sync.BookFileProblem
import io.grimoire.app.data.sync.BookFileView
import io.grimoire.app.data.sync.BookLockerUsage
import io.grimoire.app.data.sync.SyncStatus
import io.grimoire.reading.sync.SyncReport
import io.grimoire.app.testing.ScreenTest
import io.grimoire.app.ui.TopLevelDestination
import io.grimoire.app.ui.component.ActionsMenu
import io.grimoire.app.ui.component.AppSearchField
import io.grimoire.app.ui.component.ChapterItem
import io.grimoire.app.ui.component.MenuAction
import io.grimoire.app.ui.component.MoveToCategorySheet
import io.grimoire.app.ui.component.NewCategoryDialogContent
import io.grimoire.app.ui.screen.library.LibraryBadges
import io.grimoire.app.ui.screen.library.LibraryContent
import io.grimoire.app.ui.screen.library.LibraryTopBar
import io.grimoire.app.ui.screen.reader.ReaderLoadError
import io.grimoire.app.ui.screen.settings.account.AccountSettingsContent
import io.grimoire.app.ui.theme.GrimoireTheme
import io.grimoire.ui.component.ExpandableText
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.component.SwipeTabRow
import io.grimoire.ui.component.SwipeTabStyle
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.ArrowBack
import io.grimoire.ui.novel.NovelActionRow
import io.grimoire.ui.novel.NovelHeaderContent
import io.grimoire.ui.reader.GrimoireWaveClock
import io.grimoire.ui.reader.ReaderChapterTitle
import io.grimoire.ui.reader.ReaderColorTheme
import io.grimoire.ui.reader.ReaderError
import io.grimoire.ui.reader.ReaderFont
import io.grimoire.ui.reader.ReaderNotice
import io.grimoire.ui.reader.ReaderParagraph
import io.grimoire.ui.reader.ReaderTextButton
import io.grimoire.ui.reader.ReaderTextLayout
import io.grimoire.ui.reader.fontFamily
import io.grimoire.ui.reader.readerColors
import io.grimoire.ui.reader.readerTextStyle
import io.grimoire.ui.theme.ThemeMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.time.ZoneId

/**
 * Renders full real screens for review at 360 x 640 dp (light at font 1.0, dark at font 1.3)
 * using neutral Library book and source names. PNGs are written under `build/book-page-search-scenes`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Config(qualifiers = "en-rUS-w360dp-h640dp-xhdpi")
class BookPageSearchScenesTest : ScreenTest() {
    private val outDir = File("build/book-page-search-scenes")

    private val bookTitle = "The Glass Harbor"
    private val sourceName = "Catalog Books"
    private val sampleNovel = Novel(
        url = "/books/glass-harbor",
        title = bookTitle,
        author = "M. Holloway",
        description = "A surveyor maps the flooded quays of Glass Harbor while tracing the logbook of a vanished ferry.",
        status = NovelStatus.COMPLETED,
        language = Language.EN,
    )
    private val sampleChapters = listOf(
        ChapterEntity(id = 1, novelId = 1, url = "/c/1", name = "Cover", chapterNumber = 1f, read = true),
        ChapterEntity(id = 2, novelId = 1, url = "/c/2", name = bookTitle, chapterNumber = 2f, read = true),
        ChapterEntity(id = 3, novelId = 1, url = "/c/3", name = bookTitle, chapterNumber = 3f),
        ChapterEntity(id = 4, novelId = 1, url = "/c/4", name = "Contents", chapterNumber = 4f),
        ChapterEntity(id = 5, novelId = 1, url = "/c/5", name = "Chapter XII", chapterNumber = 29f, readProgress = 0.25f),
        ChapterEntity(id = 6, novelId = 1, url = "/c/6", name = "Chapter XIII", chapterNumber = 30f),
    )

    private fun paintedCover(): Bitmap {
        val bmp = Bitmap.createBitmap(240, 360, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(0xFF1F3B4D.toInt())
        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFD4B483.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 6f
        }
        c.drawRoundRect(RectF(18f, 18f, 222f, 342f), 10f, 10f, border)
        val band = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x33FFFFFF }
        c.drawRect(36f, 220f, 204f, 224f, band)
        val title = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF4EFE6.toInt()
            textSize = 28f
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        c.drawText("THE GLASS", 120f, 128f, title)
        c.drawText("HARBOR", 120f, 166f, title)
        val author = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFD4B483.toInt()
            textSize = 18f
            textAlign = Paint.Align.CENTER
        }
        c.drawText("M. HOLLOWAY", 120f, 276f, author)
        return bmp
    }

    private fun captureAllWindows(name: String) {
        compose.waitForIdle()
        val main = compose.activity.window.decorView.rootView
        assertTrue("Non-empty scene bounds", main.width > 0 && main.height > 0)
        val bitmap = Bitmap.createBitmap(main.width, main.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val mainOrigin = IntArray(2).also(main::getLocationOnScreen)
        val windows = runCatching { WindowInspector.getGlobalWindowViews() }.getOrDefault(listOf(main))
        for (window in windows) {
            if (!window.isShown || window.width <= 0 || window.height <= 0) continue
            val origin = IntArray(2).also(window::getLocationOnScreen)
            canvas.save()
            canvas.translate((origin[0] - mainOrigin[0]).toFloat(), (origin[1] - mainOrigin[1]).toFloat())
            window.draw(canvas)
            canvas.restore()
        }
        val file = File(outDir, "$name.png")
        file.parentFile?.mkdirs()
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue(file.length() > 0)
    }

    @Composable
    private fun BookPageScene(
        downloaded: Boolean,
        listState: LazyListState,
        imported: Boolean = false,
        notHere: BookNotHere? = null,
        problem: String? = null,
        message: String? = null,
    ) {
        val cover = remember { paintedCover().asImageBitmap() }
        val kept = BookFileView(local = true, inCloud = false, syncing = true, keptLocal = true, source = true, canUpload = true)
        val withPart = remember { chaptersNeedingPartNumber(sampleChapters, bookTitle) }
        val continueLabel = remember { readButtonLabel(sampleChapters[4], continuing = true, fromBook = true, bookTitle = bookTitle) }
        Scaffold(
            topBar = {
                NovelDetailTopBar(title = bookTitle, showTitle = false, onNavigateBack = {}) {
                    ActionsMenu(
                        groups = listOf(
                            listOf(
                                MenuAction(stringResource(R.string.novel_mark_all_read)) {},
                                MenuAction(stringResource(R.string.novel_mark_all_unread)) {},
                            ),
                            buildList {
                                add(MenuAction(stringResource(R.string.novel_edit_details)) {})
                                if (downloaded) {
                                    add(MenuAction(stringResource(R.string.novel_redownload_epub)) {})
                                    add(MenuAction(stringResource(R.string.downloads_delete_download)) {})
                                    if (canUploadToBookLocker(kept)) {
                                        add(MenuAction(stringResource(R.string.book_locker_upload)) {})
                                    }
                                }
                            },
                        ),
                    )
                }
            },
            bottomBar = {
                if (downloaded) NovelContinueButton(label = continueLabel, onClick = {})
            },
            snackbarHost = { message?.let { Snackbar(Modifier.padding(12.dp)) { Text(it) } } },
        ) { padding ->
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                item(key = "header") {
                    NovelHeaderContent(
                        novel = sampleNovel,
                        cover = { coverMod ->
                            Image(
                                bitmap = cover,
                                contentDescription = bookTitle,
                                contentScale = ContentScale.Crop,
                                modifier = coverMod,
                            )
                        },
                        sourceName = if (imported) stringResource(R.string.library_local_source) else sourceName,
                    )
                }
                item(key = "actions") {
                    NovelActionRow(
                        inLibrary = true,
                        onToggleLibrary = {},
                        showWebView = !imported,
                        onOpenWebView = {},
                        categoryName = "Library",
                        onEditCategory = {},
                        userRating = null,
                        onRate = {},
                    )
                }
                item(key = "description") {
                    ExpandableText(
                        text = sampleNovel.description.orEmpty(),
                        collapsedMaxLines = 2,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
                if (notHere != null) {
                    item(key = "not here") { BookNotHereCard(notHere, problem, importing = false, onSignIn = {}, onImport = {}, onDownload = {}) }
                    item(key = "controls") {
                        ChapterControls(
                            summary = stringResource(R.string.novel_read_progress, 2, 24),
                            readFraction = 2f / 24f,
                            downloads = null,
                            onDownloads = null,
                            showTools = false,
                            toolsEnabled = true,
                            sort = ChapterSort.NUMBER_ASC,
                            hasUploadDates = false,
                            onJump = {},
                            onSearch = {},
                            onSort = {},
                        )
                    }
                } else if (downloaded) {
                    if (!imported) item(key = "locker") {
                        BookLockerCard(view = kept, onDownload = {}, onRemove = {}, onUploadAgain = {}, onSignIn = {})
                    }
                    item(key = "controls") {
                        ChapterControls(
                            summary = stringResource(R.string.novel_read_progress, 2, 24),
                            readFraction = 2f / 24f,
                            downloads = null,
                            onDownloads = null,
                            showTools = true,
                            toolsEnabled = true,
                            sort = ChapterSort.NUMBER_ASC,
                            hasUploadDates = false,
                            onJump = {},
                            onSearch = {},
                            onSort = {},
                        )
                    }
                    items(sampleChapters, key = { it.id }) { chapter ->
                        ChapterItem(
                            chapter = chapter,
                            note = if (chapter.id in withPart) stringResource(R.string.novel_chapter_part, chapter.chapterNumber.toInt()) else null,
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
                } else {
                    item(key = "download") {
                        EpubDownloadItem(
                            state = BookDownloadState.Idle,
                            hasBook = false,
                            primary = true,
                            onDownload = {},
                            note = stringResource(R.string.book_locker_not_uploaded_other_device),
                        )
                    }
                }
            }
        }
    }

    private fun runBookPage(theme: ThemeMode, suffix: String) {
        lateinit var listState: LazyListState
        compose.setContent {
            GrimoireTheme(themeMode = theme, dynamicColor = false) {
                listState = rememberLazyListState()
                BookPageScene(downloaded = true, listState = listState)
            }
        }
        compose.onNodeWithText(context.getString(R.string.novel_continue_named, "Chapter XII")).assertIsDisplayed()
        captureAllWindows("01-book-page-$suffix")
    }

    private fun runBookChapters(theme: ThemeMode, suffix: String) {
        lateinit var listState: LazyListState
        compose.setContent {
            GrimoireTheme(themeMode = theme, dynamicColor = false) {
                listState = rememberLazyListState()
                BookPageScene(downloaded = true, listState = listState)
            }
        }
        compose.runOnIdle { runBlocking { listState.scrollToItem(3) } }
        compose.onNodeWithText(context.getString(R.string.book_locker_upload)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.novel_chapter_part, 2)).assertIsDisplayed()
        captureAllWindows("02-book-chapters-$suffix")
    }

    private fun runBookMenu(theme: ThemeMode, suffix: String) {
        lateinit var listState: LazyListState
        compose.setContent {
            GrimoireTheme(themeMode = theme, dynamicColor = false) {
                listState = rememberLazyListState()
                BookPageScene(downloaded = true, listState = listState)
            }
        }
        compose.onNodeWithContentDescription(context.getString(R.string.action_more_actions)).performClick()
        compose.onNodeWithText(context.getString(R.string.novel_redownload_epub)).assertIsDisplayed()
        captureAllWindows("03-book-menu-$suffix")
    }

    private fun runOtherDevice(theme: ThemeMode, suffix: String) {
        lateinit var listState: LazyListState
        compose.setContent {
            GrimoireTheme(themeMode = theme, dynamicColor = false) {
                listState = rememberLazyListState()
                BookPageScene(downloaded = false, listState = listState)
            }
        }
        compose.onNodeWithText(context.getString(R.string.book_locker_not_uploaded_other_device)).assertIsDisplayed()
        captureAllWindows("04-other-device-$suffix")
    }

    /** An imported book without its file, in each state, and the reasons that "Delete download" can give. */
    private fun runNotHere(theme: ThemeMode, suffix: String) {
        var scene by mutableStateOf<@Composable () -> Unit>({})
        compose.setContent { GrimoireTheme(themeMode = theme, dynamicColor = false) { scene() } }
        fun take(name: String, text: Int, content: @Composable () -> Unit) {
            compose.runOnIdle { scene = content }
            compose.onNodeWithText(context.getString(text)).assertIsDisplayed()
            captureAllWindows("$name-$suffix")
        }
        take("13-not-here-signed-out", R.string.book_not_here) {
            BookPageScene(false, rememberLazyListState(), imported = true, notHere = BookNotHere.SIGN_IN)
        }
        // One with large text is enough: no other state has more on it.
        if (theme == ThemeMode.DARK) return
        take("14-not-here-no-file", R.string.book_not_here) {
            BookPageScene(false, rememberLazyListState(), imported = true, notHere = BookNotHere.IMPORT)
        }
        for ((what, problem) in listOf(BookNotHere.IMPORT to BookFileProblem.NOT_FOUND, BookNotHere.DOWNLOAD to BookFileProblem.FAILED)) {
            take("15-not-here-after-a-tap-${what.name.lowercase()}", problem.messageRes) {
                BookPageScene(false, rememberLazyListState(), imported = true, notHere = what, problem = stringResource(problem.messageRes))
            }
        }
        for (problem in listOf(BookFileProblem.UNAVAILABLE, BookFileProblem.DAMAGED, BookFileProblem.NOT_DELETED)) {
            take("16-delete-download-${problem.name.lowercase()}", problem.messageRes) {
                BookPageScene(true, rememberLazyListState(), imported = true, message = stringResource(problem.messageRes))
            }
        }
    }

    private fun runSearchSourceTyping(theme: ThemeMode, suffix: String) {
        val prompt = context.getString(R.string.source_browse_type_to_search, sourceName)
        compose.setContent {
            GrimoireTheme(themeMode = theme, dynamicColor = false) {
                Scaffold(
                    topBar = {
                        TopAppBar(
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            ),
                            navigationIcon = {
                                PlainTooltipIconButton(onClick = {}, tooltip = stringResource(R.string.action_back)) {
                                    Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                                }
                            },
                            title = {
                                AppSearchField(
                                    value = "Glass Harbor",
                                    onValueChange = {},
                                    placeholder = stringResource(R.string.source_browse_search_placeholder, sourceName),
                                    showLeadingIcon = false,
                                )
                            },
                        )
                    },
                ) { padding ->
                    // Shows the typing prompt positioned above a 240 dp keyboard region on 360 x 640 dp.
                    Column(Modifier.fillMaxSize().padding(padding)) {
                        Box(
                            Modifier.weight(1f).fillMaxWidth().padding(24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                prompt,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(240.dp)
                                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                "Keyboard",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
        compose.onNodeWithText(prompt).assertIsDisplayed()
        captureAllWindows("05-search-source-typing-$suffix")
    }

    private fun runSearchAllFailed(theme: ThemeMode, suffix: String) {
        val error = context.getString(R.string.load_error_timeout)
        val allResults = listOf(
            GlobalSearchResult(sourceName, "pkg.catalog", 1L, isLoading = false, error = error),
            GlobalSearchResult("Archive Shelf", "pkg.archive", 2L, isLoading = false),
        )
        val tab = resolveGlobalSearchTab(emptyList(), allResults, withResultsTab = true, searching = false) as GlobalSearchTabContent.ListContent
        compose.setContent {
            GrimoireTheme(themeMode = theme, dynamicColor = false) {
                val pagerState = rememberPagerState(pageCount = { 2 })
                Scaffold(
                    topBar = {
                        TopAppBar(
                            navigationIcon = {
                                PlainTooltipIconButton(onClick = {}, tooltip = stringResource(R.string.action_back)) {
                                    Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                                }
                            },
                            title = {
                                AppSearchField(
                                    value = "Glass Harbor",
                                    onValueChange = {},
                                    placeholder = stringResource(R.string.global_search_all_placeholder),
                                )
                            },
                        )
                    },
                ) { padding ->
                    SwipeTabRow(
                        tabs = listOf(
                            stringResource(R.string.global_search_tab_results),
                            stringResource(R.string.global_search_tab_all),
                        ),
                        pagerState = pagerState,
                        style = SwipeTabStyle.Secondary,
                        modifier = Modifier.padding(padding),
                    ) { page ->
                        val shown = if (page == 0) tab.results else allResults
                        GlobalSearchResults(
                            results = shown,
                            searching = false,
                            libraryKeys = emptySet(),
                            onNovelClick = { _, _ -> },
                            onRetrySource = {},
                        )
                    }
                }
            }
        }
        compose.onNodeWithText(error).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.action_retry)).assertIsDisplayed()
        captureAllWindows("06-search-all-failed-$suffix")
    }

    private fun runReaderLookback(theme: ThemeMode, suffix: String) {
        val dark = theme == ThemeMode.DARK
        val message = context.getString(R.string.reader_return_previous, "Chapter XII")
        val paragraphs = listOf(
            "Low mist hung along the stone breakwater as the bell at the harbor gate struck six. Lanterns flickered along the timber pilings, doubling themselves in the dark swell.",
            "Holloway spread the linen chart across the bollard and weighed its corners with two brass soundings. Every mark from the previous winter was still clear in the margin, except for the narrow channel behind the salt warehouse.",
            "He folded the corner back and checked the tide table once more. If the ferry had crossed before the lock closed, its logbook would still be waiting in the customs house at the head of the quay.",
        )
        compose.setContent {
            GrimoireTheme(themeMode = theme, dynamicColor = false) {
                val colors = (if (dark) ReaderColorTheme.DARK else ReaderColorTheme.LIGHT).readerColors
                val layout = ReaderTextLayout(TextAlign.Start, TextDirection.Ltr)
                val style = readerTextStyle(18, 16, ReaderFont.SERIF, colors, layout)
                val wave = remember { GrimoireWaveClock() }
                Box(Modifier.fillMaxSize().background(colors.background)) {
                    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 28.dp)) {
                        ReaderChapterTitle("Chapter IV: The Quay", colors, ReaderFont.SERIF.fontFamily, layout)
                        for (p in paragraphs) {
                            ReaderParagraph(
                                formattedText = null,
                                plainText = p,
                                highlighted = false,
                                textStyle = style,
                                foreground = colors.foreground,
                                paragraphSpacing = 14,
                                effectActive = false,
                                wave = wave,
                            )
                        }
                    }
                    ReaderNotice(
                        message = message,
                        colors = colors,
                        onDismiss = {},
                        actionLabel = stringResource(R.string.reader_return_go_back),
                        onAction = {},
                        maxLines = 2,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
                    )
                }
            }
        }
        compose.onNodeWithText(message).assertIsDisplayed()
        captureAllWindows("07-reader-lookback-$suffix")
    }

    private fun runReaderOffline(theme: ThemeMode, suffix: String) {
        val dark = theme == ThemeMode.DARK
        val offline = ReaderLoadError.OFFLINE
        val title = context.getString(requireNotNull(offline.title))
        compose.setContent {
            GrimoireTheme(themeMode = theme, dynamicColor = false) {
                val colors = (if (dark) ReaderColorTheme.DARK else ReaderColorTheme.LIGHT).readerColors
                Box(Modifier.fillMaxSize().background(colors.background)) {
                    ReaderError(
                        message = stringResource(offline.message),
                        colors = colors,
                        modifier = Modifier.align(Alignment.Center),
                        title = title,
                    ) {
                        ReaderTextButton(stringResource(R.string.action_retry), colors) {}
                    }
                }
            }
        }
        compose.onNodeWithText(title).assertIsDisplayed()
        captureAllWindows("08-reader-offline-$suffix")
    }

    private fun runMoveCategory(theme: ThemeMode, suffix: String, openNewStep: Boolean) {
        val categories = listOf(
            CategoryEntity(id = 1L, name = "Default", order = 0, isDefault = true),
            CategoryEntity(id = 2L, name = "Library", order = 1),
        )
        compose.setContent {
            GrimoireTheme(themeMode = theme, dynamicColor = false) {
                val listState = rememberLazyListState()
                Box(Modifier.fillMaxSize()) {
                    BookPageScene(downloaded = true, listState = listState)
                    if (openNewStep) {
                        // Draw the dialog's content without its own Android window, where a focused
                        // text field never comes to rest in Robolectric.
                        Box(
                            Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.32f))
                                .padding(horizontal = 24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            NewCategoryDialogContent(onCreate = {}, onDismiss = {})
                        }
                    } else {
                        MoveToCategorySheet(
                            categories = categories,
                            count = 1,
                            onSelect = {},
                            onCreateCategory = {},
                            onDismiss = {},
                            currentCategoryId = null,
                            showCurrent = true,
                        )
                    }
                }
            }
        }
        val newCategory = context.getString(R.string.library_new_category)
        if (openNewStep) {
            compose.onNodeWithText(newCategory).assertIsDisplayed()
            compose.onNode(hasSetTextAction()).assertIsDisplayed()
            captureAllWindows("10-move-category-new-$suffix")
        } else {
            compose.onNodeWithText(newCategory).assertIsDisplayed()
            captureAllWindows("09-move-category-$suffix")
        }
    }

    private fun runLibraryLoading(theme: ThemeMode, suffix: String) {
        compose.setContent {
            GrimoireTheme(themeMode = theme, dynamicColor = false) {
                val pagerState = rememberPagerState(pageCount = { 1 })
                Scaffold(
                    topBar = {
                        LibraryTopBar(
                            isUnlocked = false,
                            currentCategory = null,
                            searchActive = false,
                            searchQuery = "",
                            onSearchQueryChange = {},
                            onCloseSearch = {},
                            onTitleLongPress = {},
                            onLock = {},
                            onUpdateLibrary = {},
                            onUpdateCategory = {},
                            onImportBook = {},
                            onManageCategories = {},
                        )
                    },
                    bottomBar = {
                        NavigationBar {
                            TopLevelDestination.entries.forEach { dest ->
                                val selected = dest == TopLevelDestination.Library
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = {},
                                    icon = {
                                        Icon(
                                            if (selected) dest.selectedIcon else dest.icon,
                                            contentDescription = null,
                                        )
                                    },
                                    label = { Text(stringResource(dest.labelRes)) },
                                )
                            }
                        }
                    },
                ) { padding ->
                    LibraryContent(
                        padding = padding,
                        restored = false,
                        favoritesLoaded = false,
                        libraryHasNovels = false,
                        tabs = emptyList(),
                        displayedTabs = emptyList(),
                        displayedNovels = null,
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
        }
        compose.waitUntil(timeoutMillis = 2_000) {
            compose.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        captureAllWindows("11-library-loading-$suffix")
    }

    private fun runAccountTrial(theme: ThemeMode, suffix: String) {
        val account = AccountState.SignedIn(AccountInfo("Reader", "reader@example.org", null))
        val syncedAt = Instant.parse("2027-01-01T11:55:00Z").toEpochMilli()
        compose.setContent {
            GrimoireTheme(themeMode = theme, dynamicColor = false) {
                AccountSettingsContent(
                    state = AccountSyncState(
                        account,
                        sync = SyncStatus.Synced(SyncReport(), at = syncedAt, next = syncedAt + 60_000L),
                    ),
                    bookLockerUsage = BookLockerUsage(
                        usedBytes = 107_000L,
                        limitBytes = 500_000_000L,
                        trial = true,
                        trialEndsAt = "2027-01-14T04:26:00Z",
                    ),
                    onNavigateBack = {},
                    onSignIn = {},
                    onSignOut = {},
                    onSyncNow = {},
                    onTakeLibrary = {},
                    onRetryRestore = {},
                    onForgetSavedSignIn = {},
                    onDismissProblem = {},
                    showSaveSourceBooks = true,
                    now = Instant.parse("2027-01-01T12:00:00Z"),
                    zone = ZoneId.of("UTC"),
                )
            }
        }
        compose.onNodeWithContentDescription("Trial, ends January 14", substring = true)
            .performScrollTo().assertIsDisplayed()
        captureAllWindows("12-account-trial-$suffix")
    }

    @Test fun bookPageLight10() = runBookPage(ThemeMode.LIGHT, "light-1.0")
    @Test fun bookChaptersLight10() = runBookChapters(ThemeMode.LIGHT, "light-1.0")
    @Test fun bookMenuLight10() = runBookMenu(ThemeMode.LIGHT, "light-1.0")
    @Test fun otherDeviceLight10() = runOtherDevice(ThemeMode.LIGHT, "light-1.0")
    @Config(qualifiers = "en-rUS-w360dp-h800dp-xhdpi") @Test fun notHereLight10() = runNotHere(ThemeMode.LIGHT, "light-1.0")
    @Test fun searchSourceTypingLight10() = runSearchSourceTyping(ThemeMode.LIGHT, "light-1.0")
    @Test fun searchAllFailedLight10() = runSearchAllFailed(ThemeMode.LIGHT, "light-1.0")
    @Test fun readerLookbackLight10() = runReaderLookback(ThemeMode.LIGHT, "light-1.0")
    @Test fun readerOfflineLight10() = runReaderOffline(ThemeMode.LIGHT, "light-1.0")
    @Test fun moveCategoryLight10() = runMoveCategory(ThemeMode.LIGHT, "light-1.0", openNewStep = false)
    @Test fun moveCategoryNewLight10() = runMoveCategory(ThemeMode.LIGHT, "light-1.0", openNewStep = true)
    @Test fun libraryLoadingLight10() = runLibraryLoading(ThemeMode.LIGHT, "light-1.0")
    @Test fun accountTrialLight10() = runAccountTrial(ThemeMode.LIGHT, "light-1.0")

    @Config(fontScale = 1.3f) @Test fun bookPageDark13() = runBookPage(ThemeMode.DARK, "dark-1.3")
    @Config(fontScale = 1.3f) @Test fun bookChaptersDark13() = runBookChapters(ThemeMode.DARK, "dark-1.3")
    @Config(fontScale = 1.3f) @Test fun bookMenuDark13() = runBookMenu(ThemeMode.DARK, "dark-1.3")
    @Config(fontScale = 1.3f) @Test fun otherDeviceDark13() = runOtherDevice(ThemeMode.DARK, "dark-1.3")
    @Config(fontScale = 1.3f, qualifiers = "en-rUS-w360dp-h800dp-xhdpi") @Test fun notHereDark13() = runNotHere(ThemeMode.DARK, "dark-1.3")
    @Config(fontScale = 1.3f) @Test fun searchSourceTypingDark13() = runSearchSourceTyping(ThemeMode.DARK, "dark-1.3")
    @Config(fontScale = 1.3f) @Test fun searchAllFailedDark13() = runSearchAllFailed(ThemeMode.DARK, "dark-1.3")
    @Config(fontScale = 1.3f) @Test fun readerLookbackDark13() = runReaderLookback(ThemeMode.DARK, "dark-1.3")
    @Config(fontScale = 1.3f) @Test fun readerOfflineDark13() = runReaderOffline(ThemeMode.DARK, "dark-1.3")
    @Config(fontScale = 1.3f) @Test fun moveCategoryDark13() = runMoveCategory(ThemeMode.DARK, "dark-1.3", openNewStep = false)
    @Config(fontScale = 1.3f) @Test fun moveCategoryNewDark13() = runMoveCategory(ThemeMode.DARK, "dark-1.3", openNewStep = true)
    @Config(fontScale = 1.3f) @Test fun libraryLoadingDark13() = runLibraryLoading(ThemeMode.DARK, "dark-1.3")
    @Config(fontScale = 1.3f) @Test fun accountTrialDark13() = runAccountTrial(ThemeMode.DARK, "dark-1.3")
}
