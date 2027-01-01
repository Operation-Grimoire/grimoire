package io.grimoire.app.ui.screen.reader

import io.grimoire.app.ui.component.MenuAction
import io.grimoire.app.ui.component.ActionsMenu
import io.grimoire.ui.reader.*
import io.grimoire.app.ui.tour.tourTarget
import io.grimoire.app.ui.tour.TourKey
import io.grimoire.ui.icon.*
import android.app.Activity
import android.widget.Toast
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.compose.material3.Icon
import androidx.compose.material3.AlertDialog
import io.grimoire.reading.state.AndroidViewportV1
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.component.LabeledActionButton
import io.grimoire.ui.component.LabeledBottomBarHeight
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import io.grimoire.app.data.preferences.resolveReaderColorTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.systemBarsIgnoringVisibility
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.collectAsState
import io.grimoire.app.ui.screen.settings.hidden.HiddenBookDialog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.data.preferences.ReaderOrientation
import io.grimoire.app.util.formattedText
import io.grimoire.app.util.imageUrl
import io.grimoire.app.util.isSeparator
import io.grimoire.app.util.text
import io.grimoire.app.data.tts.TtsPlaybackState
import io.grimoire.app.data.tts.activeFor
import io.grimoire.app.ui.component.PrivacyImage
import io.grimoire.app.ui.component.ZoomableInlineImage
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import io.grimoire.app.R
import io.grimoire.app.data.reading.CompletionSaveNotice
import io.grimoire.app.data.tts.TtsRemedy

private fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

/** Where the list is, and what that is in the chapter. */
private data class PageSnapshot(val index: Int, val offset: Int, val position: PagePosition)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ReaderScreen(
    onNavigateBack: () -> Unit,
    onOpenBook: (pkg: String, url: String, sourceId: Long) -> Unit,
    onOpenWebView: (url: String) -> Unit = {},
    onOpenTtsSettings: () -> Unit = {},
    /** The PIN prompt of a hidden book was closed without unlocking. */
    onCancelLocked: () -> Unit = onNavigateBack,
    modifier: Modifier = Modifier,
    viewModel: ReaderViewModel = hiltViewModel(),
) {
    val readerContent by viewModel.content.collectAsStateWithLifecycle()
    val pagesChapterId = readerContent?.chapterId
    val projection = readerContent?.projection
    val pageKeyPrefix = "$pagesChapterId:${readerContent?.loadKey}:"
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val exitBlocked by viewModel.exitBlocked.collectAsStateWithLifecycle()
    val chapterWebUrl by viewModel.chapterWebUrl.collectAsStateWithLifecycle()
    val exitScope = rememberCoroutineScope()
    var exiting by remember { mutableStateOf(false) }
    fun leaveBy(navigate: () -> Unit) {
        if (!exiting) {
            exiting = true
            // Drain Room writes and update navigation on the Android main thread.
            exitScope.launch(Dispatchers.Main.immediate) {
                try { if (viewModel.flushForExit()) navigate() } finally { exiting = false }
            }
        }
    }
    val requestBack: () -> Unit = { leaveBy(onNavigateBack) }
    BackHandler { requestBack() }
    if (exitBlocked) ReaderExitDialog(
        onLeave = {
            viewModel.stayInReader()
            onNavigateBack()
        },
        onRetry = requestBack,
        onDismiss = viewModel::stayInReader,
    )
    val hidden by viewModel.hiddenShelf.collectAsState()
    val auth = viewModel.hiddenCategories
    val unlocked by auth.isUnlocked.collectAsState()
    // A deleted row no longer identifies a shelf. Leave without showing stale text or asking for a PIN.
    if (hidden == null) {
        if (!exitBlocked) LeaveWhenShown(requestBack)
        return
    }
    if (hidden == true && !unlocked) {
        if (!exitBlocked) HiddenBookDialog(hidden, onDismiss = { if (!auth.isUnlocked.value) leaveBy(onCancelLocked) })
        return
    }
    val missing by viewModel.copyMissing.collectAsStateWithLifecycle()
    if (missing) {
        val context = LocalContext.current
        if (!exitBlocked) LeaveWhenShown {
            Toast.makeText(context, R.string.error_chapter_not_found, Toast.LENGTH_SHORT).show()
            requestBack()
        }
        return
    }
    val readOnlyChapter by viewModel.readOnlyChapter.collectAsStateWithLifecycle()
    val activeChapter by viewModel.currentChapter.collectAsStateWithLifecycle()
    val currentChapter = activeChapter ?: readOnlyChapter
    val chapterPercent by viewModel.chapterPercent.collectAsStateWithLifecycle()
    val hasPrev by viewModel.hasPrev.collectAsStateWithLifecycle()
    val hasNext by viewModel.hasNext.collectAsStateWithLifecycle()

    val fontSize by viewModel.fontSize.collectAsStateWithLifecycle()
    val lineHeightTimes10 by viewModel.lineHeightTimes10.collectAsStateWithLifecycle()
    val paragraphSpacing by viewModel.paragraphSpacing.collectAsStateWithLifecycle()
    val readerFont by viewModel.readerFont.collectAsStateWithLifecycle()
    val savedColorTheme by viewModel.colorTheme.collectAsStateWithLifecycle()
    val colorTheme = resolveReaderColorTheme(savedColorTheme, isSystemInDarkTheme())
    val orientation by viewModel.orientation.collectAsStateWithLifecycle()
    val hideNotificationBar by viewModel.hideNotificationBar.collectAsStateWithLifecycle()
    val hideInlineImages by viewModel.hideInlineImages.collectAsStateWithLifecycle()
    val showChapterProgressPercent by viewModel.showChapterProgressPercent.collectAsStateWithLifecycle()
    val showNovelProgressPercent by viewModel.showNovelProgressPercent.collectAsStateWithLifecycle()
    val grimoireEasterEggEnabled by viewModel.grimoireEasterEggEnabled.collectAsStateWithLifecycle()
    val novelProgress by viewModel.novelProgress.collectAsStateWithLifecycle()
    val revealedImageUrls by viewModel.revealedImageUrls.collectAsStateWithLifecycle()

    val ttsState by viewModel.ttsState.collectAsStateWithLifecycle()
    val ttsNowPlaying by viewModel.ttsNowPlaying.collectAsStateWithLifecycle()
    val ttsSpokenPageIndex by viewModel.ttsSpokenPageIndex.collectAsStateWithLifecycle()

    val ttsEnabled by viewModel.ttsEnabled.collectAsStateWithLifecycle()
    val ttsEngine by viewModel.ttsEngine.collectAsStateWithLifecycle()
    val ttsSpeechRate by viewModel.ttsSpeechRate.collectAsStateWithLifecycle()
    val ttsPitch by viewModel.ttsPitch.collectAsStateWithLifecycle()
    val ttsAutoAdvance by viewModel.ttsAutoAdvance.collectAsStateWithLifecycle()

    val ttsActiveForChapter = ttsNowPlaying.activeFor(viewModel.pkg, activeChapter, ttsState)
    val ttsStarting = ttsActiveForChapter && ttsState == TtsPlaybackState.LOADING
    val ttsPlayingThisChapter = ttsActiveForChapter && ttsState == TtsPlaybackState.PLAYING
    val ttsCanStop = ttsActiveForChapter && canStopReadAloud(ttsState)

    val textAlign by viewModel.textAlign.collectAsStateWithLifecycle()
    val novelLanguage by viewModel.novelLanguage.collectAsStateWithLifecycle()

    val colors = colorTheme.readerColors
    ReaderSystemBarAppearance(colors.background.luminance() > 0.5f)
    val fontFamily = readerFont.fontFamily
    val textLayout = resolveReaderTextLayout(textAlign, novelLanguage)
    val textStyle = readerTextStyle(fontSize, lineHeightTimes10, readerFont, colors, textLayout)

    val context = LocalContext.current
    val view = LocalView.current

    DisposableEffect(orientation) {
        val activity = context.findActivity()
        val original = activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        activity?.requestedOrientation = when (orientation) {
            ReaderOrientation.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            ReaderOrientation.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            ReaderOrientation.FREE -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        onDispose {
            activity?.requestedOrientation = original
        }
    }

    DisposableEffect(hideNotificationBar) {
        val window = context.findActivity()?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        if (hideNotificationBar) {
            controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller?.hide(WindowInsetsCompat.Type.statusBars())
        } else {
            controller?.show(WindowInsetsCompat.Type.statusBars())
        }
        onDispose {
            controller?.show(WindowInsetsCompat.Type.statusBars())
        }
    }

    // ReaderContent owns restoration. Never put a private viewport in saved instance state.
    val listState = remember { LazyListState() }
    val projectedPages = projection?.body.orEmpty()
    val visiblePages = remember(projectedPages) { projectedPages.map { it.page } }
    // Settings-sheet preview: a snippet of the actual chapter so the sample is in
    // the novel's language (and its content-derived direction matches the page).
    val chapterPreviewText = remember(visiblePages) {
        buildString {
            for (block in projectedPages) {
                val t = readerContent?.textOf(block)?.trim().orEmpty()
                if (t.isEmpty()) continue
                if (isNotEmpty()) append("\n")
                append(t)
                if (length >= 160) break
            }
        }.take(280).ifBlank { null }
    }
    var barsVisible by remember { mutableStateOf(false) }
    val incognito by viewModel.incognito.collectAsStateWithLifecycle()
    var showSettings by remember { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState()
    var restoredScrollContent by remember { mutableStateOf<ReaderContent?>(null) }

    // Pause the easter-egg colour animation when the reader leaves the foreground —
    // avoids waking the recomposer for off-screen frames.
    val lifecycleOwner = LocalLifecycleOwner.current
    var isResumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> isResumed = true
                Lifecycle.Event.ON_PAUSE -> {
                    isResumed = false
                    viewModel.flushProgress()
                }
                Lifecycle.Event.ON_STOP -> if (context.findActivity()?.isChangingConfigurations != true) {
                    viewModel.leaveShownWhole()
                    viewModel.flushProgress()
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.flushProgress()
        }
    }

    val grimoireEffectActive = grimoireEasterEggEnabled && isResumed
    val wave = remember { GrimoireWaveClock() }
    GrimoireWaveTicker(wave, grimoireEffectActive)

    // The layout of every paragraph that is on the screen. Read after each layout of the list.
    val paragraphs = remember(projection) { HashMap<Int, TextLayoutResult>() }
    val page = remember(projection) { projection?.let { ReaderPage(it) { ordinal -> paragraphs[ordinal]?.let(::LaidOutLines) } } }
    /** Puts [target] at the top edge. The item has to be laid out before its lines are known. */
    suspend fun ReaderPage.open(target: PageTarget) {
        val index = target.index.coerceIn(0, (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0))
        listState.scrollToItem(index)
        val size = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.size ?: return
        val offset = offset(target, size)
        if (offset > 0) listState.scrollToItem(index, offset)
    }

    // Restore only after the new chapter has been laid out; old list measurements
    // must never become the new chapter's saved anchor or mark it read.
    LaunchedEffect(currentChapter?.id, pagesChapterId, isLoading, projection) {
        val chapter = currentChapter ?: return@LaunchedEffect
        if (isLoading || pagesChapterId != chapter.id) {
            restoredScrollContent = null
            return@LaunchedEffect
        }
        if (restoredScrollContent === readerContent) return@LaunchedEffect
        restoredScrollContent = null
        val prefix = pageKeyPrefix
        snapshotFlow { listState.layoutInfo }.first { info -> info.visibleItemsInfo.any { it.key.toString().startsWith(prefix) } }
        page?.open(readerContent?.target() ?: PageTarget(0))
        restoredScrollContent = readerContent
    }

    // A new font size or width lays the page out again, with the same text at the top.
    val configuration = LocalConfiguration.current
    val layoutKey = listOf(fontSize, lineHeightTimes10, readerFont, textLayout, paragraphSpacing, configuration.screenWidthDp, LocalDensity.current)
    val laidOut = remember(projection) { arrayOf<Any?>(null) }
    val jump by viewModel.jump.collectAsStateWithLifecycle()
    val jumped = remember(projection) { booleanArrayOf(false) }
    // Read-aloud moved the page last. The place is where the voice is then, and read-aloud keeps it.
    val followed = remember(projection) { booleanArrayOf(false) }
    LaunchedEffect(listState, currentChapter?.id, pagesChapterId, restoredScrollContent, projection, layoutKey, jump) {
        val chapterId = currentChapter?.id ?: return@LaunchedEffect
        val observedProjection = projection ?: return@LaunchedEffect
        val content = readerContent ?: return@LaunchedEffect
        if (page == null || jump != null || pagesChapterId != chapterId || restoredScrollContent !== readerContent) return@LaunchedEffect
        if (laidOut[0] != null && laidOut[0] != layoutKey) {
            withFrameNanos { }
            page.open(content.target())
        }
        laidOut[0] = layoutKey
        // Opening a page and laying it out anew is no move of the reader, so neither changes their place.
        // After a jump the page can also move by itself, when it gets back the room of the offer.
        if (jumped[0]) snapshotFlow { listState.isScrollInProgress }.first { it }
        jumped[0] = false
        val start = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }.first { it != start }
        snapshotFlow {
            val info = listState.layoutInfo
            if (info.visibleItemsInfo.firstOrNull()?.key?.toString()?.startsWith(pageKeyPrefix) != true) return@snapshotFlow null
            page.position(info.pageItems(), info.viewportStartOffset, info.viewportEndOffset)
                ?.let { PageSnapshot(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, it) }
        }
            .filterNotNull()
            // An offer that takes room from the page is no step back in the chapter.
            .distinctUntilChanged { old, new -> old.index == new.index && old.offset == new.offset && new.position.place <= old.position.place }
            .collect { (_, _, position) ->
                content.shown = PageTarget(position.index, position.offset, position.top)
                if (!followed[0]) viewModel.updateProgress(
                    chapterId = chapterId,
                    fraction = position.place.toFloat(),
                    anchorIndex = position.index,
                    anchorOffset = position.offset,
                    projection = observedProjection,
                )
            }
    }

    val positionInput = remember(projection, listState) {
        ReaderScrollInput(
            onUserInput = {
                if (restoredScrollContent === readerContent && projection != null) {
                    followed[0] = false
                    viewModel.userPosition(projection)
                    viewModel.visualInput(projection)
                } else null
            },
            onConsumedInput = { writer ->
                if (projection != null && restoredScrollContent === readerContent) {
                    val info = listState.layoutInfo
                    val first = info.visibleItemsInfo.firstOrNull()
                    val last = info.visibleItemsInfo.lastOrNull()
                    if (first != null && last != null && first.key.toString().startsWith(pageKeyPrefix) &&
                        last.key.toString().startsWith(pageKeyPrefix)) {
                        val fraction = (last.index + 1).toFloat() / info.totalItemsCount
                        AndroidViewportV1.create(first.index, last.index, info.totalItemsCount, fraction)?.let {
                            writer(it)
                        }
                    }
                }
            },
        )
    }

    // The reader took an offer. They are at that place then, also when the page ends before it is at the
    // top: the end of the chapter that shows then was not read.
    LaunchedEffect(jump, restoredScrollContent, projection) {
        val (target, place) = jump ?: return@LaunchedEffect
        val content = readerContent ?: return@LaunchedEffect
        if (projection == null || page == null || restoredScrollContent !== content) return@LaunchedEffect
        positionInput.resetVisualInput()
        followed[0] = false
        viewModel.userPosition(projection)
        try {
            page.open(target)
            jumped[0] = true
            content.shown = target
            pagesChapterId?.let { viewModel.updateProgress(it, place.toFloat(), target.index, 0, projection) }
        } finally {
            viewModel.jumped()
        }
    }

    // A chapter that fits on the screen cannot be scrolled to its end, so it is read by being shown.
    var shownImages by remember(projection) { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(listState, projection, restoredScrollContent, isResumed, hideInlineImages) {
        if (projection == null || restoredScrollContent !== readerContent) return@LaunchedEffect
        val images = if (hideInlineImages) emptyList() else visiblePages.mapNotNull { it.imageUrl }
        snapshotFlow {
            isResumed && listState.layoutInfo.visibleItemsInfo.firstOrNull()?.key.toString().startsWith(pageKeyPrefix) &&
                !listState.canScrollForward && !listState.canScrollBackward && shownImages.containsAll(images)
        }.collect { viewModel.chapterShownWhole(projection, it) }
    }

    // Follow TTS: scroll the paragraph being spoken into view, unless the user is scrolling.
    LaunchedEffect(ttsSpokenPageIndex, pagesChapterId, restoredScrollContent) {
        if (pagesChapterId != currentChapter?.id || restoredScrollContent !== readerContent) return@LaunchedEffect
        val pageIndex = ttsSpokenPageIndex ?: return@LaunchedEffect
        val target = visiblePages.indexOfFirst { it.index == pageIndex }
        if (target >= 0 && !listState.isScrollInProgress) {
            positionInput.resetVisualInput()
            followed[0] = true
            listState.animateScrollToItem(target + 1) // +1 for the chapter-title item
        }
    }

    val density = LocalDensity.current
    // Higher than this once it is measured with a large text size.
    var bottomBarHeight by remember { mutableStateOf(LabeledBottomBarHeight) }
    // An offer waits for an answer, so the page makes room for it instead of running under it.
    var offerHeight by remember { mutableStateOf(0.dp) }
    val offerSpace = if (offerHeight > 0.dp && barsVisible) offerHeight + bottomBarHeight else offerHeight
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        // Content — keep a gap at the top/bottom for the system bars even while
        // they're hidden, so text isn't drawn under the notch / status bar area.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.systemBarsIgnoringVisibility)
                .pointerInput(Unit) {
                    detectTapGestures { barsVisible = !barsVisible }
                },
        ) {
            when {
                isLoading -> CircularProgressIndicator(Modifier.align(Alignment.Center), color = colors.foreground)
                error != null -> {
                    val loadError = error!!
                    ReaderError(
                        message = stringResource(loadError.message),
                        colors = colors,
                        modifier = Modifier.align(Alignment.Center),
                        title = loadError.title?.let { stringResource(it) },
                    ) {
                        ReaderTextButton(stringResource(R.string.action_retry), colors, viewModel::retryLoad)
                        if (loadError == ReaderLoadError.CHAPTER_MISSING) {
                            ReaderTextButton(stringResource(R.string.novel_quick_open), colors) {
                                onOpenBook(viewModel.pkg, viewModel.bookUrl, viewModel.bookSourceId)
                            }
                        } else if (loadError.showsWebViewAction()) {
                            chapterWebUrl?.let { url ->
                                ReaderTextButton(stringResource(R.string.action_open_in_webview), colors) { onOpenWebView(url) }
                            }
                        }
                    }
                }
                else -> SelectionContainer {
                LazyColumn(
                    state = listState,
                    // The end of the chapter stays clear of the bar, whether it shows or not.
                    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = bottomBarHeight),
                    modifier = Modifier.fillMaxSize().padding(bottom = offerSpace).nestedScroll(positionInput),
                ) {
                    item(key = "${pageKeyPrefix}title") {
                        ReaderChapterTitle(currentChapter?.name ?: "", colors, fontFamily, textLayout)
                    }
                    items(projectedPages, key = { "${pageKeyPrefix}page:${it.canonicalOrdinal}" }) { mapped ->
                        val paragraph = mapped.page
                        val imageUrl = paragraph.imageUrl
                        when {
                            paragraph.isSeparator -> ReaderSeparator(colors, paragraphSpacing)
                            imageUrl != null -> {
                                val imageModifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = paragraphSpacing.dp)
                                if (hideInlineImages) {
                                    PrivacyImage(
                                        model = imageUrl,
                                        contentDescription = null,
                                        revealed = imageUrl in revealedImageUrls,
                                        onTapToggle = { viewModel.toggleImageReveal(imageUrl) },
                                        modifier = imageModifier,
                                    )
                                } else CompositionLocalProvider(LocalContentColor provides colors.foreground) {
                                    ZoomableInlineImage(
                                        model = imageUrl,
                                        contentDescription = null,
                                        modifier = imageModifier,
                                        onShown = { shownImages += imageUrl },
                                    )
                                }
                            }
                            else -> {
                                ReaderParagraph(
                                    formattedText = paragraph.formattedText,
                                    plainText = readerContent?.textOf(mapped) ?: paragraph.text,
                                    highlighted = paragraph.index == ttsSpokenPageIndex,
                                    textStyle = textStyle,
                                    foreground = colors.foreground,
                                    paragraphSpacing = paragraphSpacing,
                                    effectActive = grimoireEffectActive,
                                    wave = wave,
                                    onTextLayout = { paragraphs[mapped.canonicalOrdinal] = it },
                                )
                            }
                        }
                    }
                    if (readOnlyChapter == null) item(key = "${pageKeyPrefix}end") {
                        ReaderChapterEnd(hasNext, colors, viewModel::navigateNext)
                    }
                }
                }
            }
        }

        // Top bar — overlaid, slides in from top with its progress strip.
        ReaderTopBar(
            visible = barsVisible,
            title = currentChapter?.name.orEmpty(),
            colors = colors,
            onBack = requestBack,
            modifier = Modifier.align(Alignment.TopCenter),
            chapterPercent = if (readOnlyChapter == null && showChapterProgressPercent) chapterPercent else null,
            novelPercent = if (readOnlyChapter == null && showNovelProgressPercent) (novelProgress * 100).toInt() else null,
            incognito = if (incognito) stringResource(R.string.more_incognito) else null,
        ) {
            val read = currentChapter?.read == true
            val markLabel = stringResource(if (read) R.string.reader_mark_unread else R.string.reader_mark_read)
            // Used in every chapter, so it is not in the menu.
            PlainTooltipIconButton(
                onClick = viewModel::toggleRead,
                tooltip = markLabel,
                modifier = Modifier.tourTarget(TourKey.ReaderMarkRead),
            ) {
                Icon(if (read) AppIcons.CheckCircle else AppIcons.CheckCircleOutlined, contentDescription = markLabel)
            }
            if (readOnlyChapter != null) return@ReaderTopBar
            val chapterImageUrls = visiblePages.mapNotNull { it.imageUrl }
            val imagesShown = chapterImageUrls.all { it in revealedImageUrls }
            ActionsMenu(
                if (hideInlineImages && chapterImageUrls.isNotEmpty()) {
                    MenuAction(
                        stringResource(if (imagesShown) R.string.reader_hide_images else R.string.reader_reveal_images),
                        onClick = if (imagesShown) viewModel::hideAllImagesInCurrentChapter else viewModel::revealAllImagesInCurrentChapter,
                    )
                } else {
                    null
                },
                chapterWebUrl?.let { url -> MenuAction(stringResource(R.string.action_open_in_webview)) { onOpenWebView(url) } },
                modifier = if (chapterWebUrl != null) Modifier.tourTarget(TourKey.ReaderWebView) else Modifier,
            )
        }

        // Notices and the bottom bar lie over the page, so neither ever moves the text.
        Column(Modifier.align(Alignment.BottomCenter)) {
            ReaderNotices(
                readOnlyChapterId = readOnlyChapter?.id,
                hasContent = readerContent != null,
                viewModel = viewModel,
                colors = colors,
                onOpenTtsSettings = onOpenTtsSettings,
                onOfferHeight = { offerHeight = with(density) { it.toDp() } },
                modifier = if (barsVisible) Modifier else Modifier.navigationBarsPadding(),
            )
            ReaderBottomBar(
                visible = barsVisible,
                colors = colors,
                hasPrevious = hasPrev,
                hasNext = hasNext,
                onPrevious = viewModel::navigatePrev,
                onSettings = { showSettings = true },
                onNext = viewModel::navigateNext,
                barModifier = Modifier.onSizeChanged { bottomBarHeight = with(density) { it.height.toDp() } },
                settingsModifier = Modifier.tourTarget(TourKey.ReaderSettings),
                nextModifier = Modifier.tourTarget(TourKey.ReaderNextChapter),
            ) {
                if (readOnlyChapter != null) return@ReaderBottomBar
                if (ttsEnabled && ttsStarting) ReaderStartingButton(
                    label = stringResource(R.string.reader_starting),
                    colors = colors,
                    onClick = viewModel::toggleTts,
                    modifier = Modifier.tourTarget(TourKey.ReaderReadAloud),
                ) else if (ttsEnabled) LabeledActionButton(
                    icon = if (ttsPlayingThisChapter) AppIcons.Pause else AppIcons.PlayArrow,
                    label = stringResource(
                        if (ttsPlayingThisChapter) R.string.reader_pause else R.string.reader_read_aloud,
                    ),
                    onClick = viewModel::toggleTts,
                    modifier = Modifier.tourTarget(TourKey.ReaderReadAloud),
                )
                // Its place stays free while it is hidden, so the other buttons never move.
                if (ttsCanStop) LabeledActionButton(
                    icon = AppIcons.Stop,
                    label = stringResource(R.string.action_stop),
                    onClick = viewModel::stopTts,
                ) else if (ttsEnabled) Spacer(Modifier.weight(1f))
            }
        }
    }

    if (showSettings) {
        ReaderSettingsSheet(
            sheetState = sheetState,
            colors = colors,
            textStyle = textStyle,
            previewText = chapterPreviewText,
            fontSize = fontSize,
            lineHeightTimes10 = lineHeightTimes10,
            paragraphSpacing = paragraphSpacing,
            readerFont = readerFont,
            colorTheme = colorTheme,
            textAlign = textAlign,
            onDismiss = { showSettings = false },
            onFontSize = viewModel::setFontSize,
            onLineHeight = viewModel::setLineHeight,
            onParagraphSpacing = viewModel::setParagraphSpacing,
            onFont = viewModel::setReaderFont,
            onColorTheme = viewModel::setColorTheme,
            onTextAlign = viewModel::setTextAlign,
            ttsTab = {
                ReaderTtsSettings(
                    enabled = ttsEnabled,
                    engine = ttsEngine,
                    speechRate = ttsSpeechRate,
                    pitch = ttsPitch,
                    autoAdvance = ttsAutoAdvance,
                    onEnabled = viewModel::setTtsEnabled,
                    onEngine = viewModel::setTtsEngine,
                    onSpeechRate = viewModel::setTtsSpeechRate,
                    onPitch = viewModel::setTtsPitch,
                    onAutoAdvance = viewModel::setTtsAutoAdvance,
                    onOpenVoices = {
                        showSettings = false
                        onOpenTtsSettings()
                    },
                )
            },
        )
    }
}

/** Stop is there while speech is playing or paused. While it starts, its own button cancels it. */
internal fun canStopReadAloud(state: TtsPlaybackState): Boolean =
    state == TtsPlaybackState.PLAYING || state == TtsPlaybackState.PAUSED

@Composable
private fun ReaderSystemBarAppearance(lightReader: Boolean) {
    val view = LocalView.current
    val appLight = MaterialTheme.colorScheme.background.luminance() > 0.5f
    val window = LocalContext.current.findActivity()?.window ?: return
    val controller = remember(window, view) { WindowCompat.getInsetsController(window, view) }
    DisposableEffect(controller, appLight) {
        onDispose {
            controller.isAppearanceLightStatusBars = appLight
            controller.isAppearanceLightNavigationBars = appLight
        }
    }
    SideEffect {
        controller.isAppearanceLightStatusBars = lightReader
        controller.isAppearanceLightNavigationBars = lightReader
    }
}

/** What needs saying over the page. One at a time, and what could be lost comes first. */
@Composable
private fun ReaderNotices(
    readOnlyChapterId: Long?,
    hasContent: Boolean,
    viewModel: ReaderViewModel,
    colors: ReaderColors,
    onOpenTtsSettings: () -> Unit,
    onOfferHeight: (Int) -> Unit,
    modifier: Modifier,
) {
    val exitBlocked by viewModel.exitBlocked.collectAsStateWithLifecycle()
    val positionUnsaved by viewModel.positionUnsaved.collectAsStateWithLifecycle()
    val completion by viewModel.completionNotice.collectAsStateWithLifecycle()
    val ttsCompletion by viewModel.ttsCompletionNotice.collectAsStateWithLifecycle()
    val ttsFailure by viewModel.ttsFailure.collectAsStateWithLifecycle()
    val position by viewModel.positionMessage.collectAsStateWithLifecycle()
    val offer by viewModel.offer.collectAsStateWithLifecycle()
    // The dialog about leaving says the same thing.
    if (exitBlocked) return

    val tryAgain = stringResource(R.string.action_retry)
    val readNotice = completion ?: ttsCompletion
    when {
        readNotice != null -> {
            val saveFailed = readNotice != CompletionSaveNotice.CHANGED
            ReaderNotice(
                message = stringResource(
                    if (saveFailed) R.string.reader_completion_save_error else R.string.reader_completion_changed_error,
                ),
                colors = colors,
                onDismiss = if (completion != null) viewModel::dismissCompletionError else viewModel::dismissTtsCompletionError,
                modifier = modifier,
                actionLabel = tryAgain.takeIf { saveFailed },
                onAction = { if (completion != null) viewModel.retryCompletionSave() else viewModel.retryTtsCompletionSave() },
            )
        }
        positionUnsaved -> ReaderNotice(
            message = stringResource(R.string.reader_position_save_error),
            colors = colors,
            onDismiss = viewModel::dismissPositionSaveError,
            modifier = modifier,
            actionLabel = tryAgain,
            onAction = viewModel::retryPositionSave,
        )
        // A save on the preceding chapter can fail after Next opens a shared link.
        readOnlyChapterId != null -> {
            var dismissed by remember(readOnlyChapterId) { mutableStateOf(false) }
            if (!dismissed && hasContent) ReaderNotice(
                message = stringResource(R.string.reader_place_on_device),
                colors = colors,
                onDismiss = { dismissed = true },
                modifier = modifier,
            )
        }
        ttsFailure != null -> ttsFailure?.let { failure ->
            ReaderNotice(
                message = stringResource(failure.message),
                colors = colors,
                onDismiss = viewModel::clearTtsFailure,
                modifier = modifier,
                actionLabel = when (failure.remedy) {
                    TtsRemedy.OPEN_SETTINGS -> stringResource(R.string.tts_open_settings)
                    TtsRemedy.TRY_AGAIN -> tryAgain
                    TtsRemedy.NONE -> null
                },
                onAction = {
                    viewModel.clearTtsFailure()
                    if (failure.remedy == TtsRemedy.OPEN_SETTINGS) onOpenTtsSettings() else viewModel.toggleTts()
                },
            )
        }
        position != null -> position?.let { message ->
            ReaderNotice(
                message = stringResource(message.message),
                colors = colors,
                onDismiss = viewModel::dismissPositionMessage,
                modifier = modifier,
                actionLabel = if (message == ReaderPositionMessage.RELOAD) stringResource(R.string.reader_reload_chapter) else null,
                onAction = viewModel::loadPages,
            )
        }
        offer != null -> offer?.let {
            DisposableEffect(Unit) { onDispose { onOfferHeight(0) } }
            ReaderNotice(
                message = when (it) {
                    is ReaderOffer.Further -> stringResource(R.string.reader_offer_further, it.percent)
                    is ReaderOffer.Finished -> stringResource(R.string.reader_offer_finished)
                    is ReaderOffer.OtherChapter -> stringResource(R.string.reader_offer_chapter, it.name)
                    is ReaderOffer.ReturnChapter -> stringResource(R.string.reader_return_previous, it.name)
                    ReaderOffer.Opened -> stringResource(R.string.reader_offer_opened)
                },
                colors = colors,
                onDismiss = viewModel::dismissOffer,
                // Its own height, without what the system bar takes: the page already ends above that.
                modifier = modifier.onSizeChanged { size -> onOfferHeight(size.height) },
                actionLabel = when (it) {
                    is ReaderOffer.Further, is ReaderOffer.OtherChapter -> stringResource(R.string.reader_offer_go_there)
                    is ReaderOffer.ReturnChapter -> stringResource(R.string.reader_return_go_back)
                    is ReaderOffer.Finished -> stringResource(
                        if (it.isImmediateNext) R.string.reader_next_chapter else R.string.novel_continue,
                    )
                    ReaderOffer.Opened -> null
                },
                onAction = viewModel::acceptOffer,
                maxLines = if (it is ReaderOffer.ReturnChapter) 2 else Int.MAX_VALUE,
            )
        }
    }
}

/** Closing the reader would lose something that is not saved. */
@Composable
private fun ReaderExitDialog(onLeave: () -> Unit, onRetry: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.reader_exit_unsaved)) },
        confirmButton = { TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) } },
        dismissButton = { TextButton(onClick = onLeave) { Text(stringResource(R.string.reader_leave_without_saving)) } },
    )
}
