package io.grimoire.app.ui.screen.novelupdates

import io.grimoire.ui.icon.*
import android.content.Intent
import io.grimoire.ui.component.PlainTooltipIconButton
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.data.novelupdates.NovelUpdatesEndpoints
import io.grimoire.app.data.novelupdates.NuRelease
import io.grimoire.app.data.novelupdates.NuReview
import io.grimoire.app.data.novelupdates.NuSeries
import io.grimoire.app.extension.repo.ExtensionItem
import io.grimoire.ui.component.ExpandableText
import io.grimoire.ui.novel.novelRatingText
import io.grimoire.app.ui.component.CatalogNovelCard
import io.grimoire.app.ui.component.GenreChips
import io.grimoire.app.ui.component.ListEmptyState
import io.grimoire.app.ui.component.ZoomableCoverImage
import io.grimoire.app.extension.InstallState
import io.grimoire.app.ui.screen.extensions.TofuTrustDialog
import io.grimoire.app.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NovelUpdatesSeriesScreen(
    onNavigateBack: () -> Unit,
    onFindInSources: (title: String) -> Unit,
    onOpenSeries: (slug: String) -> Unit,
    onOpenWebView: (url: String) -> Unit,
    onOpenSource: (pkg: String, query: String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: NovelUpdatesSeriesViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    val sourceLinks by viewModel.sourceLinks.collectAsState()
    val installStates by viewModel.installStates.collectAsState()
    val isBookmarked by viewModel.isBookmarked.collectAsState()

    val context = LocalContext.current
    val pendingSystemInstall by viewModel.pendingSystemInstall.collectAsState()
    val pendingTofu by viewModel.pendingTofu.collectAsState()
    val installLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { viewModel.onInstallResult() }
    LaunchedEffect(pendingSystemInstall) {
        val file = pendingSystemInstall ?: return@LaunchedEffect
        if (viewModel.claimPendingSystemInstall(file)) {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            installLauncher.launch(intent)
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                navigationIcon = {
                    PlainTooltipIconButton(onClick = onNavigateBack, tooltip = stringResource(R.string.action_back)) {
                        Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                title = { Text(stringResource(R.string.nu_title)) },
                actions = {
                    val s = state
                    if (s is NuSeriesState.Loaded) {
                        val bookmarkLabel = stringResource(
                            if (isBookmarked) R.string.nu_remove_from_saved else R.string.nu_save,
                        )
                        PlainTooltipIconButton(onClick = viewModel::toggleBookmark, tooltip = bookmarkLabel) {
                            Icon(
                                if (isBookmarked) AppIcons.Bookmark else AppIcons.BookmarkBorder,
                                contentDescription = bookmarkLabel,
                            )
                        }
                        PlainTooltipIconButton(onClick = { onOpenWebView(s.series.url) }, tooltip = stringResource(R.string.action_open_in_webview)) {
                            Icon(
                                AppIcons.Language,
                                contentDescription = stringResource(R.string.action_open_in_webview),
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when (val s = state) {
                is NuSeriesState.Loading -> Box(
                    Modifier.fillMaxSize(),
                    Alignment.Center,
                ) { CircularProgressIndicator() }

                is NuSeriesState.Error -> ListEmptyState(
                    s.message,
                    Modifier.align(Alignment.Center),
                    actionLabel = stringResource(R.string.action_retry),
                    onAction = viewModel::retry,
                )

                is NuSeriesState.Loaded -> SeriesContent(
                    series = s.series,
                    sourceLinks = sourceLinks,
                    installStates = installStates,
                    onFindInSources = { onFindInSources(s.series.title) },
                    onOpenSource = { pkg -> onOpenSource(pkg, s.series.title) },
                    onInstall = viewModel::install,
                    onOpenSeries = onOpenSeries,
                )
            }
        }
    }

    pendingTofu?.let { request ->
        TofuTrustDialog(
            request = request,
            onApprove = viewModel::approveTofu,
            onDecline = viewModel::declineTofu,
        )
    }
}

@Composable
private fun SeriesContent(
    series: NuSeries,
    sourceLinks: List<ExtensionItem>,
    installStates: Map<String, InstallState>,
    onFindInSources: () -> Unit,
    onOpenSource: (pkg: String) -> Unit,
    onInstall: (ExtensionItem.Available) -> Unit,
    onOpenSeries: (slug: String) -> Unit,
) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        SeriesHeader(series)
        WhereToRead(sourceLinks, installStates, onFindInSources, onOpenSource, onInstall)
        series.description?.let { ExpandableText(text = it) }
        if (series.genres.isNotEmpty()) {
            GenreChips(genres = series.genres.map { localizedNuGenre(it) })
        }
        if (series.recommendations.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.nu_recommended), style = MaterialTheme.typography.titleSmall)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(series.recommendations, key = { it.url }) { rec ->
                        CatalogNovelCard(
                            title = rec.title,
                            coverUrl = rec.coverUrl,
                            onClick = { onOpenSeries(NovelUpdatesEndpoints.slugFromUrl(rec.url)) },
                            modifier = Modifier.width(104.dp),
                        )
                    }
                }
            }
        }
        Column {
            val details = seriesDetails(series)
            if (details.isNotEmpty()) {
                CollapsibleSection(stringResource(R.string.nu_details)) { DetailRows(details) }
            }
            if (series.releases.isNotEmpty()) {
                CollapsibleSection(stringResource(R.string.nu_latest_releases)) { Releases(series.releases) }
            }
            if (series.reviews.isNotEmpty()) {
                CollapsibleSection(
                    series.reviewCount?.let { stringResource(R.string.nu_reviews_count, it) }
                        ?: stringResource(R.string.nu_reviews),
                ) { Reviews(series.reviews) }
            }
        }
    }
}

@Composable
private fun SeriesHeader(series: NuSeries) {
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    val small = MaterialTheme.typography.bodySmall
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        ZoomableCoverImage(
            model = series.coverUrl,
            contentDescription = series.title,
            modifier = Modifier
                .width(112.dp)
                .aspectRatio(2f / 3f)
                .clip(MaterialTheme.shapes.small),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(series.title, style = MaterialTheme.typography.titleLarge)
            if (series.authors.isNotEmpty()) {
                Text(series.authors.joinToString(), style = MaterialTheme.typography.bodyMedium, color = secondary)
            }
            if (series.artists.isNotEmpty()) {
                Text(stringResource(R.string.nu_artists, series.artists.joinToString()), style = small, color = secondary)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                listOfNotNull(series.type, series.language, series.year).distinct().forEach {
                    Text(it, style = small, color = secondary)
                }
            }
            series.rating?.let {
                Text(novelRatingText(it, stringResource(R.string.nu_title)), style = small, color = secondary)
            }
            series.status?.split("\n", " -")?.map(String::trim)?.filter(String::isNotEmpty)?.forEach {
                Text(it, style = small, color = secondary)
            }
        }
    }
}

/**
 * The way from this listing to a readable novel. [links] are the extensions that
 * translate this series: an installed one is the main action, the others can be
 * opened or installed from their card.
 */
@Composable
private fun WhereToRead(
    links: List<ExtensionItem>,
    installStates: Map<String, InstallState>,
    onFindInSources: () -> Unit,
    onOpen: (pkg: String) -> Unit,
    onInstall: (ExtensionItem.Available) -> Unit,
) {
    val main = links.firstOrNull { it !is ExtensionItem.Available }
    val others = links.filter { it != main }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (main != null) {
            Button(onClick = { onOpen(main.packageName) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.nu_open_in_source, main.name))
            }
            TextButton(onClick = onFindInSources, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.nu_find_sources))
            }
        } else {
            Button(onClick = onFindInSources, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.nu_find_sources))
            }
        }
        if (others.isNotEmpty()) {
            Text(stringResource(R.string.nu_read_with), style = MaterialTheme.typography.titleSmall)
        }
        others.forEach { item ->
            SourceCard(
                item = item,
                install = installStates[item.packageName],
                onClick = { if (item is ExtensionItem.Available) onInstall(item) else onOpen(item.packageName) },
            )
        }
    }
}

@Composable
private fun SourceCard(item: ExtensionItem, install: InstallState?, onClick: () -> Unit) {
    val failure = (install as? InstallState.Error)?.message
    val busy = install is InstallState.Queued || install is InstallState.Downloading ||
        install is InstallState.Verifying || install is InstallState.Installing
    Card(onClick = onClick, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(item.name, style = MaterialTheme.typography.bodyLarge)
                if (failure != null) {
                    Text(
                        failure,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            if (busy) {
                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            } else {
                Text(
                    stringResource(
                        when {
                            item !is ExtensionItem.Available -> R.string.action_open
                            failure != null -> R.string.action_retry
                            else -> R.string.action_install
                        },
                    ),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun CollapsibleSection(title: String, content: @Composable () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val label = stringResource(if (expanded) R.string.novel_collapse else R.string.novel_expand)
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = label) { expanded = !expanded }
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        Icon(if (expanded) AppIcons.ExpandLess else AppIcons.ExpandMore, contentDescription = null)
    }
    if (expanded) {
        Box(Modifier.padding(bottom = 16.dp)) { content() }
    }
}

/** Label and value of each known fact about [series], for the Details section. */
@Composable
private fun seriesDetails(series: NuSeries): List<Pair<String, String>> {
    @Composable
    fun yesNo(value: Boolean) = stringResource(if (value) R.string.nu_yes else R.string.nu_no)
    return listOfNotNull(
        series.associatedNames.takeIf { it.isNotEmpty() }
            ?.let { stringResource(R.string.nu_also_known_as) to it.joinToString("\n") },
        series.releaseFrequency?.let { stringResource(R.string.nu_release_frequency) to it },
        series.licensed?.let { stringResource(R.string.nu_licensed) to yesNo(it) },
        series.completelyTranslated?.let { stringResource(R.string.nu_completely_translated) to yesNo(it) },
        series.originalPublishers.takeIf { it.isNotEmpty() }
            ?.let { stringResource(R.string.nu_original_publisher) to it.joinToString() },
        series.englishPublishers.takeIf { it.isNotEmpty() }
            ?.let { stringResource(R.string.nu_english_publisher) to it.joinToString() },
    )
}

@Composable
private fun DetailRows(rows: List<Pair<String, String>>) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        rows.forEach { (label, value) ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(2f),
                )
                Text(value, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(3f))
            }
        }
    }
}

@Composable
private fun Releases(releases: List<NuRelease>) {
    var showAll by rememberSaveable { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        (if (showAll) releases else releases.take(COLLAPSED_RELEASES)).forEach { release ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(release.chapter, style = MaterialTheme.typography.bodyMedium)
                Text(
                    release.group,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    release.date,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (releases.size > COLLAPSED_RELEASES) {
            TextButton(onClick = { showAll = !showAll }) {
                Text(
                    if (showAll) stringResource(R.string.nu_show_less)
                    else stringResource(R.string.nu_show_all, releases.size),
                )
            }
        }
    }
}

private const val COLLAPSED_RELEASES = 5

@Composable
private fun Reviews(reviews: List<NuReview>) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        reviews.forEachIndexed { index, review ->
            if (index > 0) HorizontalDivider()
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(review.author, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    review.rating?.let { stars ->
                        Icon(
                            AppIcons.Star,
                            contentDescription = stringResource(R.string.content_description_rating),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("$stars/5", style = MaterialTheme.typography.bodySmall)
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    listOfNotNull(
                        review.date,
                        review.progress?.let { stringResource(R.string.nu_review_progress, it) },
                        review.likes?.let { pluralStringResource(R.plurals.nu_review_likes, it, it) },
                    ).forEach {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                ExpandableText(text = review.body, collapsedMaxLines = 4)
            }
        }
    }
}
