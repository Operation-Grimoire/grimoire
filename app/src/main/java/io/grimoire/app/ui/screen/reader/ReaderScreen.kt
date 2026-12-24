package io.grimoire.app.ui.screen.reader

import io.grimoire.ui.reader.*
import io.grimoire.app.ui.tour.tourTarget
import io.grimoire.app.ui.tour.TourKey
import io.grimoire.ui.icon.*
import android.app.Activity
import io.grimoire.ui.component.PlainTooltipIconButton
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import io.grimoire.reading.state.AndroidViewportV1
import io.grimoire.ui.component.LabeledActionButton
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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

private data class ProgressSnapshot(
    val anchorIndex: Int,
    val anchorOffset: Int,
    val fraction: Float,
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ReaderScreen(
    onNavigateBack: () -> Unit,
    onOpenWebView: (url: String) -> Unit = {},
    onOpenTtsSettings: () -> Unit = {},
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
    val requestBack: () -> Unit = {
        if (!exiting) {
            exiting = true
            // Drain Room writes and update navigation on the Android main thread.
            exitScope.launch(Dispatchers.Main.immediate) {
                try { if (viewModel.flushForExit()) onNavigateBack() } finally { exiting = false }
            }
        }
    }
    BackHandler { requestBack() }
    if (exitBlocked) ReaderExitDialog(
        onLeave = {
            viewModel.stayInReader()
            onNavigateBack()
        },
        onRetry = requestBack,
        onDismiss = viewModel::stayInReader,
    )
    val currentChapter by viewModel.currentChapter.collectAsStateWithLifecycle()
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
    val ttsCurrentUrl by viewModel.ttsCurrentUrl.collectAsStateWithLifecycle()
    val ttsSpokenPageIndex by viewModel.ttsSpokenPageIndex.collectAsStateWithLifecycle()

    val ttsEnabled by viewModel.ttsEnabled.collectAsStateWithLifecycle()
    val ttsEngine by viewModel.ttsEngine.collectAsStateWithLifecycle()
    val ttsSpeechRate by viewModel.ttsSpeechRate.collectAsStateWithLifecycle()
    val ttsPitch by viewModel.ttsPitch.collectAsStateWithLifecycle()
    val ttsAutoAdvance by viewModel.ttsAutoAdvance.collectAsStateWithLifecycle()

    val ttsActiveForChapter = currentChapter?.url != null &&
        currentChapter?.url == ttsCurrentUrl &&
        ttsState != TtsPlaybackState.IDLE && ttsState != TtsPlaybackState.ERROR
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

    val listState = rememberLazyListState()
    // The heading on the page already names the chapter until it is scrolled away.
    val headingVisible by remember { derivedStateOf { listState.firstVisibleItemIndex == 0 } }
    val projectedPages = projection?.body.orEmpty()
    val visiblePages = remember(projectedPages) { projectedPages.map { it.page } }
    // Settings-sheet preview: a snippet of the actual chapter so the sample is in
    // the novel's language (and its content-derived direction matches the page).
    val chapterPreviewText = remember(visiblePages) {
        buildString {
            for (page in visiblePages) {
                if (page.isSeparator) continue
                val t = page.text.trim()
                if (t.isEmpty()) continue
                if (isNotEmpty()) append("\n")
                append(t)
                if (length >= 160) break
            }
        }.take(280).ifBlank { null }
    }
    var barsVisible by remember { mutableStateOf(false) }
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
        val total = snapshotFlow { listState.layoutInfo }
            .first { info -> info.visibleItemsInfo.any { it.key.toString().startsWith(prefix) } }
            .totalItemsCount
        val viewport = readerContent?.restoreViewport()
        val targetIndex = (viewport?.index ?: chapter.readAnchorItemIndex).coerceIn(0, total - 1)
        listState.scrollToItem(targetIndex, viewport?.offset ?: chapter.readAnchorItemOffset.coerceAtLeast(0))
        restoredScrollContent = readerContent
    }

    LaunchedEffect(listState, currentChapter?.id, pagesChapterId, restoredScrollContent, projection) {
        val chapterId = currentChapter?.id ?: return@LaunchedEffect
        val observedProjection = projection ?: return@LaunchedEffect
        if (pagesChapterId != chapterId || restoredScrollContent !== readerContent) return@LaunchedEffect
        snapshotFlow {
            val info = listState.layoutInfo
            val total = info.totalItemsCount
            if (total <= 0) return@snapshotFlow null
            val first = info.visibleItemsInfo.firstOrNull() ?: return@snapshotFlow null
            val last = info.visibleItemsInfo.lastOrNull() ?: return@snapshotFlow null
            if (!first.key.toString().startsWith(pageKeyPrefix)) return@snapshotFlow null
            // Fraction is last-visible-based so it matches the existing scrollbar percentage
            // (see ReaderScrollbar `readFraction`) — what the user has actually scrolled past.
            val fraction = ((last.index + 1).toFloat() / total).coerceIn(0f, 1f)
            ProgressSnapshot(
                anchorIndex = first.index,
                anchorOffset = listState.firstVisibleItemScrollOffset,
                fraction = fraction,
            )
        }
            .filterNotNull()
            .distinctUntilChanged()
            .collect {
                viewModel.updateProgress(
                    chapterId = chapterId,
                    fraction = it.fraction,
                    anchorIndex = it.anchorIndex,
                    anchorOffset = it.anchorOffset,
                    projection = observedProjection,
                )
            }
    }

    val positionInput = remember(projection, listState) {
        ReaderScrollInput(
            onUserInput = {
                if (restoredScrollContent === readerContent && projection != null) {
                    viewModel.userPosition(projection)
                    viewModel.visualAuthority(projection)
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
                            viewModel.completeFromVisualInput(writer, projection, it)
                        }
                    }
                }
            },
        )
    }

    // Follow TTS: scroll the paragraph being spoken into view, unless the user is scrolling.
    LaunchedEffect(ttsSpokenPageIndex, pagesChapterId, restoredScrollContent) {
        if (pagesChapterId != currentChapter?.id || restoredScrollContent !== readerContent) return@LaunchedEffect
        val pageIndex = ttsSpokenPageIndex ?: return@LaunchedEffect
        val target = visiblePages.indexOfFirst { it.index == pageIndex }
        if (target >= 0 && !listState.isScrollInProgress) {
            positionInput.resetVisualInput()
            listState.animateScrollToItem(target + 1) // +1 for the chapter-title item
        }
    }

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
                error != null -> ReaderError(
                    message = stringResource(error!!.message),
                    colors = colors,
                    modifier = Modifier.align(Alignment.Center),
                ) {
                    ReaderTextButton(stringResource(R.string.action_retry), colors, viewModel::loadPages)
                    chapterWebUrl?.let { url ->
                        ReaderTextButton(stringResource(R.string.action_open_in_webview), colors) { onOpenWebView(url) }
                    }
                }
                else -> SelectionContainer {
                LazyColumn(
                    state = listState,
                    contentPadding = ReaderPagePadding,
                    modifier = Modifier.fillMaxSize().nestedScroll(positionInput),
                ) {
                    item(key = "${pageKeyPrefix}title") {
                        ReaderChapterTitle(currentChapter?.name ?: "", colors, fontFamily, textLayout)
                    }
                    items(projectedPages, key = { "${pageKeyPrefix}page:${it.canonicalOrdinal}" }) { mapped ->
                        val page = mapped.page
                        val imageUrl = page.imageUrl
                        when {
                            page.isSeparator -> ReaderSeparator(colors, paragraphSpacing)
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
                                    )
                                }
                            }
                            else -> {
                                ReaderParagraph(
                                    formattedText = page.formattedText,
                                    plainText = page.text,
                                    highlighted = page.index == ttsSpokenPageIndex,
                                    textStyle = textStyle,
                                    foreground = colors.foreground,
                                    paragraphSpacing = paragraphSpacing,
                                    effectActive = grimoireEffectActive,
                                    wave = wave,
                                )
                            }
                        }
                    }
                    item(key = "${pageKeyPrefix}end") {
                        ReaderChapterEnd(hasNext, colors, viewModel::navigateNext)
                    }
                }
                }
            }
        }

        // Top bar — overlaid, slides in from top with its progress strip.
        ReaderTopBar(
            visible = barsVisible,
            title = currentChapter?.name.takeUnless { error == null && headingVisible }.orEmpty(),
            colors = colors,
            onBack = requestBack,
            modifier = Modifier.align(Alignment.TopCenter),
            chapterPercent = if (showChapterProgressPercent) ((currentChapter?.readProgress ?: 0f) * 100).toInt() else null,
            novelPercent = if (showNovelProgressPercent) (novelProgress * 100).toInt() else null,
        ) {
            val read = currentChapter?.read == true
            val markLabel = stringResource(if (read) R.string.reader_mark_unread else R.string.reader_mark_read)
            TextButton(
                onClick = viewModel::toggleRead,
                colors = ButtonDefaults.textButtonColors(contentColor = colors.foreground),
                modifier = Modifier
                    .tourTarget(TourKey.ReaderMarkRead)
                    .semantics { contentDescription = markLabel },
            ) { Text(stringResource(if (read) R.string.novel_mark_unread else R.string.novel_mark_read), maxLines = 1) }

            val chapterImageUrls = visiblePages.mapNotNull { it.imageUrl }
            val imagesHideable = hideInlineImages && chapterImageUrls.isNotEmpty()
            if (imagesHideable || chapterWebUrl != null) ReaderOverflowMenu(
                allImagesRevealed = if (imagesHideable) chapterImageUrls.all { it in revealedImageUrls } else null,
                onHideImages = viewModel::hideAllImagesInCurrentChapter,
                onRevealImages = viewModel::revealAllImagesInCurrentChapter,
                onOpenWebsite = chapterWebUrl?.let { url -> { onOpenWebView(url) } },
                modifier = Modifier.tourTarget(TourKey.ReaderWebView),
            )
        }

        // Notices and the bottom bar lie over the page, so neither ever moves the text.
        Column(Modifier.align(Alignment.BottomCenter)) {
            ReaderNotices(
                viewModel = viewModel,
                colors = colors,
                onOpenTtsSettings = onOpenTtsSettings,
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
                settingsModifier = Modifier.tourTarget(TourKey.ReaderSettings),
                nextModifier = Modifier.tourTarget(TourKey.ReaderNextChapter),
            ) {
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

/** Around the page. The bottom keeps the end of the chapter clear of the bar, whether it shows or not. */
internal val ReaderPagePadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = ReaderBottomBarHeight)

/** Stop is there while speech is playing or paused. While it starts, its own button cancels it. */
internal fun canStopReadAloud(state: TtsPlaybackState): Boolean =
    state == TtsPlaybackState.PLAYING || state == TtsPlaybackState.PAUSED

/** What the top bar has no room to name. [allImagesRevealed] is null when there are no images to hide. */
@Composable
private fun ReaderOverflowMenu(
    allImagesRevealed: Boolean?,
    onHideImages: () -> Unit,
    onRevealImages: () -> Unit,
    onOpenWebsite: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    val label = stringResource(R.string.action_more_actions)
    Box {
        PlainTooltipIconButton(onClick = { expanded = true }, tooltip = label, modifier = modifier) {
            Icon(AppIcons.MoreVert, contentDescription = label)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            if (allImagesRevealed != null) DropdownMenuItem(
                text = {
                    Text(stringResource(if (allImagesRevealed) R.string.reader_hide_images else R.string.reader_reveal_images))
                },
                onClick = {
                    expanded = false
                    if (allImagesRevealed) onHideImages() else onRevealImages()
                },
            )
            if (onOpenWebsite != null) DropdownMenuItem(
                text = { Text(stringResource(R.string.action_open_in_webview)) },
                onClick = { expanded = false; onOpenWebsite() },
            )
        }
    }
}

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
    viewModel: ReaderViewModel,
    colors: ReaderColors,
    onOpenTtsSettings: () -> Unit,
    modifier: Modifier,
) {
    val exitBlocked by viewModel.exitBlocked.collectAsStateWithLifecycle()
    val positionUnsaved by viewModel.positionUnsaved.collectAsStateWithLifecycle()
    val completion by viewModel.completionNotice.collectAsStateWithLifecycle()
    val ttsCompletion by viewModel.ttsCompletionNotice.collectAsStateWithLifecycle()
    val ttsFailure by viewModel.ttsFailure.collectAsStateWithLifecycle()
    val position by viewModel.positionMessage.collectAsStateWithLifecycle()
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
