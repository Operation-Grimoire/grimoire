package io.grimoire.app.ui.screen.updates

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.R
import io.grimoire.app.data.libraryupdate.UpdateProblem
import io.grimoire.app.ui.component.ActionsMenu
import io.grimoire.app.ui.component.MenuAction
import io.grimoire.app.ui.component.ShowMoreLine
import io.grimoire.app.ui.component.rememberDelayedVisibility
import io.grimoire.app.ui.component.rememberLogGroupState
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.ArrowBack

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpdateIssuesScreen(
    onNavigateBack: () -> Unit,
    /** The package is blank when it isn't known; the source id is enough to open the novel. */
    onOpenNovel: (pkg: String, novelUrl: String, sourceId: Long) -> Unit,
    /** Opens the extensions with the name of the source to find, which may be blank. */
    onOpenExtensions: (query: String) -> Unit,
    onOpenWebView: (url: String) -> Unit,
    viewModel: UpdateIssuesViewModel = hiltViewModel(),
) {
    val loadedSources by viewModel.sources.collectAsState()
    val sources = loadedSources.orEmpty()
    val showLoader = rememberDelayedVisibility(loadedSources == null)
    val retrying by viewModel.retrying.collectAsState()
    val groups = rememberLogGroupState()

    LaunchedEffect(viewModel) { viewModel.onShown() }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    PlainTooltipIconButton(onClick = onNavigateBack, tooltip = stringResource(R.string.action_back)) {
                        Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                title = { Text(stringResource(R.string.update_issues_title)) },
                actions = {
                    ActionsMenu(
                        MenuAction(stringResource(R.string.update_issues_retry_all), sources.isNotEmpty(), viewModel::retryAll),
                        MenuAction(stringResource(R.string.update_issues_dismiss_all), sources.isNotEmpty(), viewModel::dismissAll),
                    )
                },
            )
        },
    ) { padding ->
        if (sources.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                if (loadedSources != null) {
                    Text(
                        stringResource(R.string.update_issues_empty),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (showLoader) {
                    CircularProgressIndicator()
                }
            }
            return@Scaffold
        }
        LazyColumn(modifier = Modifier.padding(padding)) {
            sources.forEach { source ->
                val key = "${source.sourceId}"
                item(key = "source-$key") {
                    SourceHeader(
                        source = source,
                        retrying = source.novelIds.all { it in retrying },
                        onFix = {
                            when (val fix = source.fix) {
                                SourceFix.Install -> {
                                    viewModel.leaveToFix(source)
                                    onOpenExtensions(source.source?.name.orEmpty())
                                }
                                is SourceFix.OpenWebsite -> {
                                    viewModel.leaveToFix(source)
                                    onOpenWebView(fix.url)
                                }
                                SourceFix.Retry -> viewModel.retry(source.novelIds)
                            }
                        },
                    )
                }
                val shown = groups.visibleRows(key, source.novels.size)
                items(source.novels.take(shown), key = { it.issue.novelId }) { novel ->
                    val id = novel.issue.novelId
                    NovelRow(
                        title = novel.issue.novelTitle,
                        problem = novel.problem.takeIf { source.sharedProblem == null },
                        retrying = id in retrying,
                        onClick = { onOpenNovel(source.packageFor(novel).orEmpty(), novel.issue.novelUrl, source.sourceId) },
                        onRetry = { viewModel.retry(listOf(id)) },
                        onDismiss = { viewModel.dismiss(listOf(id)) },
                    )
                }
                if (shown < source.novels.size) {
                    item(key = "more-$key") { ShowMoreLine(onClick = { groups.showAll(key) }, start = 16.dp) }
                }
            }
        }
    }
}

/** The source, its problem if all its novels have the same one, and the one thing that helps. */
@Composable
private fun SourceHeader(source: SourceProblems, retrying: Boolean, onFix: () -> Unit) {
    // An unknown source is only known not to be installed, so that is its name too.
    val name = source.source?.name ?: stringResource(UpdateProblem.SOURCE_MISSING.text)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 16.dp),
    ) {
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) { heading() }) {
            Text(name, style = MaterialTheme.typography.titleMedium)
            source.sharedProblem?.takeIf { source.source != null || it != UpdateProblem.SOURCE_MISSING }?.let {
                Text(
                    stringResource(it.text),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        TextButton(onClick = onFix, enabled = !retrying) {
            Text(
                stringResource(
                    when (source.fix) {
                        SourceFix.Install -> R.string.update_issue_install_source
                        is SourceFix.OpenWebsite -> R.string.action_open_in_webview
                        SourceFix.Retry -> R.string.action_retry
                    },
                ),
            )
        }
    }
}

@Composable
private fun NovelRow(
    title: String,
    /** Null when the header of the source already says it. */
    problem: UpdateProblem?,
    retrying: Boolean,
    onClick: () -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    ListItem(
        modifier = Modifier.clickable(onClick = onClick),
        headlineContent = { Text(title, style = MaterialTheme.typography.bodyMedium) },
        supportingContent = problem?.let {
            { Text(stringResource(it.text), style = MaterialTheme.typography.bodySmall) }
        },
        trailingContent = {
            if (retrying) {
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                }
            } else {
                ActionsMenu(
                    MenuAction(stringResource(R.string.action_retry), onClick = onRetry),
                    MenuAction(stringResource(R.string.update_issue_dismiss), onClick = onDismiss),
                )
            }
        },
    )
}
