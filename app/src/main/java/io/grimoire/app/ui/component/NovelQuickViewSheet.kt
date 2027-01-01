package io.grimoire.app.ui.component

import io.grimoire.app.ui.screen.browse.DeleteDownloadsDialog
import io.grimoire.ui.component.*
import io.grimoire.ui.icon.*
import io.grimoire.ui.novel.NovelActionRow
import io.grimoire.ui.novel.novelRatingText
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.app.ui.screen.browse.NovelQuickViewViewModel
import io.grimoire.app.ui.screen.library.HiddenCategoriesUnlock
import io.grimoire.app.ui.screen.settings.hidden.HiddenBookDialog
import io.grimoire.app.ui.screen.browse.catalogChapter
import androidx.compose.runtime.key
import kotlinx.coroutines.launch
import io.grimoire.app.R

/**
 * Long-press preview that reuses the detail screen's load path, so opening
 * the full screen from here is instant. The caller owns navigation; sheet
 * just dismisses first.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NovelQuickViewSheet(
    packageName: String,
    novelUrl: String,
    onOpenDetails: () -> Unit,
    onChapterClick: (ChapterEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    val vm = hiltViewModel<NovelQuickViewViewModel, NovelQuickViewViewModel.Factory>(
        key = "quickview::$packageName::$novelUrl",
    ) { factory -> factory.create(packageName, novelUrl) }

    val book by vm.book.collectAsState()
    val unlocked by vm.isUnlocked.collectAsState()
    val locked = book?.locked(unlocked) == true
    val hiddenId = book?.takeIf { it.hidden && it.novel.favorite }?.novel?.id
    if (hiddenId != null) LaunchedEffect(vm, hiddenId) { vm.loadHiddenChapters(hiddenId) }
    key(locked) {
        QuickViewContent(vm, book, locked, packageName, onOpenDetails, onChapterClick, onDismiss)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuickViewContent(
    vm: NovelQuickViewViewModel,
    book: io.grimoire.app.data.local.dao.CatalogBook?,
    locked: Boolean,
    packageName: String,
    onOpenDetails: () -> Unit,
    onChapterClick: (ChapterEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val removal = hiltViewModel<LibraryRemovalViewModel>()
    val snackbarHostState = remember { SnackbarHostState() }

    val deletion = DeleteDownloadsDialog(vm.downloadManager)
    val novel by vm.novel.collectAsState()
    val novelId by vm.novelId.collectAsState()
    val isLoading by vm.isLoading.collectAsState()
    val isLoadingChapters by vm.isLoadingChapters.collectAsState()
    val error by vm.error.collectAsState()
    val isFavorite = !locked && book?.novel?.favorite == true
    val latestChapters by vm.latestChapters.collectAsState()
    val chapterCount by vm.chapterCount.collectAsState()
    val categories by vm.categories.collectAsState()
    val categoryId = book?.novel?.categoryId.takeIf { isFavorite }
    val biometricEnabled by vm.biometricEnabled.collectAsState()
    val canUnlockHidden by vm.canUnlockHidden.collectAsState()

    var prompt by remember { mutableStateOf(false) }
    if (prompt && locked) HiddenBookDialog(book?.hidden, onDismiss = { prompt = false })
    var chaptersExpanded by remember { mutableStateOf(false) }
    var showCategorySheet by remember { mutableStateOf(false) }

    fun dismissAndRun(action: () -> Unit) {
        scope.launch {
            sheetState.hide()
            onDismiss()
            action()
        }
    }

    // One surface at a time: the sheet comes back once the category is picked.
    if (!showCategorySheet) ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        // In the sheet, which would cover a message behind it.
        LibraryRemovalHost(snackbarHostState, viewModel = removal)
        Box {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(bottom = 16.dp),
            ) {
                if (novel.title.isBlank() && isLoading) {
                    Box(
                        Modifier.fillMaxWidth().padding(48.dp),
                        contentAlignment = Alignment.Center,
                    ) { CircularProgressIndicator() }
                } else {
                    if (novel.title.isNotBlank()) {
                        NovelQuickHero(
                            title = novel.title,
                            author = novel.author,
                            sourceName = vm.sourceName,
                            thumbnailUrl = novel.thumbnailUrl?.takeIf { !locked || it.startsWith("http") },
                            status = novel.status,
                            rating = novel.rating,
                        )
                    }

                    if (error != null) {
                        Text(
                            error!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }

                    if (!isLoading && error == null && book != null) {
                        NovelActionRow(
                            inLibrary = isFavorite,
                            onToggleLibrary = { if (isFavorite) removal.remove(setOf(novelId)) else vm.addToLibrary { prompt = true } },
                            showWebView = false,
                            onOpenWebView = {},
                            categoryName = categories.firstOrNull { cat ->
                                if (cat.isDefault) categoryId == null else cat.id == categoryId
                            }?.shownName().takeIf { isFavorite },
                            onEditCategory = { showCategorySheet = true },
                            userRating = null,
                            onRate = {},
                            showCategory = categories.isNotEmpty(),
                            showRating = false,
                        )
                    }
                    Button(
                        onClick = { dismissAndRun(onOpenDetails) },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    ) { Text(stringResource(R.string.novel_quick_open)) }

                    if (novel.genres.isNotEmpty()) {
                        GenreChips(
                            genres = novel.genres,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }

                    if (!novel.description.isNullOrBlank()) {
                        ExpandableText(
                            text = novel.description!!,
                            collapsedMaxLines = 4,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }

                    if ((!locked || !vm.isEpubSource) && (chapterCount > 0 || isLoadingChapters)) {
                        ChapterSection(
                            chapterCount = chapterCount,
                            latestChapters = if (locked) latestChapters.map { it.catalogChapter() } else latestChapters,
                            allowDownloadChanges = packageName != LOCAL_PKG,
                            expanded = chaptersExpanded,
                            loading = isLoadingChapters,
                            onToggle = { chaptersExpanded = !chaptersExpanded },
                            onChapterClick = { chapter ->
                                if (locked) prompt = true else dismissAndRun { onChapterClick(chapter) }
                            },
                            onDownload = { if (locked) prompt = true else vm.downloadChapter(it) },
                            onCancelDownload = vm::cancelDownload,
                            onDeleteDownload = { deletion.request(listOf(it)) },
                            onRedownload = vm::redownloadChapter,
                            // Locked rows route through full detail so its unlock dialog handles them.
                            onLockedClick = { dismissAndRun(onOpenDetails) },
                        )
                    }
                }
            }
            SnackbarHost(snackbarHostState, Modifier.align(Alignment.BottomCenter).navigationBarsPadding())
        }
    }

    if (showCategorySheet) {
        MoveToCategorySheet(
            categories = categories,
            count = 1,
            onSelect = { target ->
                vm.setCategory(target)
                showCategorySheet = false
            },
            onCreateCategory = { name ->
                vm.createCategoryAndMove(name)
                showCategorySheet = false
            },
            onDismiss = { showCategorySheet = false },
            currentCategoryId = categoryId,
            showCurrent = true,
            unlock = if (canUnlockHidden) {
                HiddenCategoriesUnlock(
                    biometricEnabled = biometricEnabled,
                    onVerifyPin = vm::verifyAndUnlock,
                    onUnlockedByBiometric = vm::unlockFromBiometric,
                )
            } else null,
        )
    }
}

@Composable
private fun NovelQuickHero(
    title: String,
    author: String?,
    sourceName: String,
    thumbnailUrl: String?,
    status: NovelStatus,
    rating: Float?,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        ZoomableCoverImage(
            model = thumbnailUrl,
            contentDescription = title,
            modifier = Modifier
                .width(96.dp)
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(8.dp)),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 3)
            if (!author.isNullOrBlank()) {
                Text(
                    author,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (status != NovelStatus.UNKNOWN) QuickFact(status.localizedDisplayName())
            if (rating != null) {
                QuickFact(novelRatingText(rating, sourceName))
            } else if (sourceName.isNotBlank()) {
                QuickFact(sourceName)
            }
        }
    }
}

@Composable
private fun QuickFact(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun ChapterSection(
    chapterCount: Int,
    latestChapters: List<ChapterEntity>,
    allowDownloadChanges: Boolean,
    expanded: Boolean,
    loading: Boolean,
    onToggle: () -> Unit,
    onChapterClick: (ChapterEntity) -> Unit,
    onDownload: (ChapterEntity) -> Unit,
    onCancelDownload: (ChapterEntity) -> Unit,
    onDeleteDownload: (ChapterEntity) -> Unit,
    onRedownload: (ChapterEntity) -> Unit,
    onLockedClick: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = when {
                    loading && chapterCount == 0 -> stringResource(R.string.novel_chapters_title)
                    else -> pluralStringResource(R.plurals.novel_chapter_total, chapterCount, chapterCount)
                },
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            if (loading && chapterCount == 0) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            } else if (chapterCount > 0) {
                Icon(
                    if (expanded) AppIcons.ExpandLess else AppIcons.ExpandMore,
                    contentDescription = stringResource(
                        if (expanded) R.string.novel_collapse else R.string.novel_expand,
                    ),
                )
            }
        }
        if (expanded) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
            )
            latestChapters.forEach { chapter ->
                ChapterItem(
                    chapter = chapter,
                    allowDownloadChanges = allowDownloadChanges,
                    selected = false,
                    selectionMode = false,
                    containerColor = androidx.compose.ui.graphics.Color.Transparent,
                    onClick = { onChapterClick(chapter) },
                    onLockedClick = onLockedClick,
                    onToggleSelection = null,
                    onDownload = { onDownload(chapter) },
                    onCancelDownload = { onCancelDownload(chapter) },
                    onDeleteDownload = { onDeleteDownload(chapter) },
                    onRedownload = { onRedownload(chapter) },
                )
            }
        }
    }
}
