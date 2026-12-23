package io.grimoire.app.ui.screen.updates

import io.grimoire.ui.icon.*
import androidx.compose.foundation.clickable
import io.grimoire.app.ui.component.AutoRetryOnReturn
import io.grimoire.app.ui.component.rememberDelayedVisibility
import io.grimoire.ui.component.PlainTooltipIconButton
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.data.local.entity.UpdateIssueEntity
import io.grimoire.app.data.local.entity.UpdateIssueSeverity
import io.grimoire.app.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpdateIssuesScreen(
    onNavigateBack: () -> Unit,
    onOpenNovel: (pkg: String, novelUrl: String) -> Unit,
    onOpenExtensions: () -> Unit,
    onOpenWebView: (url: String) -> Unit,
    viewModel: UpdateIssuesViewModel = hiltViewModel(),
) {
    val loadedIssues by viewModel.issues.collectAsState()
    val issues = loadedIssues.orEmpty()
    val showLoader = rememberDelayedVisibility(loadedIssues == null)
    val retrying by viewModel.retrying.collectAsState()

    // Coming back from the WebView after a Cloudflare block retries those
    // novels without waiting for the user to press Retry.
    AutoRetryOnReturn(blocked = { viewModel.hasCloudflareIssues() }) {
        viewModel.retryCloudflareIssues()
    }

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
                    if (issues.isNotEmpty()) {
                        PlainTooltipIconButton(
                            onClick = viewModel::retryAll,
                            tooltip = stringResource(R.string.update_issues_retry_all),
                        ) {
                            Icon(AppIcons.Refresh, contentDescription = stringResource(R.string.update_issues_retry_all))
                        }
                        PlainTooltipIconButton(
                            onClick = viewModel::dismissAll,
                            tooltip = stringResource(R.string.update_issues_dismiss_all),
                        ) {
                            Icon(AppIcons.DeleteSweep, contentDescription = stringResource(R.string.update_issues_dismiss_all))
                        }
                    }
                },
            )
        },
    ) { padding ->
        if (loadedIssues == null) {
            if (showLoader) {
                Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
        } else if (issues.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    stringResource(R.string.update_issues_empty),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(modifier = Modifier.padding(padding)) {
                items(issues, key = { it.novelId }) { issue ->
                    val webUrl = viewModel.webUrlFor(issue)
                    IssueRow(
                        issue = issue,
                        isRetrying = issue.novelId in retrying,
                        onClick = { onOpenNovel(issue.sourcePackage, issue.novelUrl) },
                        onRetry = { viewModel.retry(issue) },
                        onInstallSource = onOpenExtensions,
                        onOpenWebsite = webUrl?.let { url -> { onOpenWebView(url) } },
                        onDismiss = { viewModel.dismiss(issue) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun IssueRow(
    issue: UpdateIssueEntity,
    isRetrying: Boolean,
    onClick: () -> Unit,
    onRetry: () -> Unit,
    onInstallSource: () -> Unit,
    /** Null when the novel has no web address to open. */
    onOpenWebsite: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val isError = issue.severity == UpdateIssueSeverity.ERROR.ordinal
    val kind = issueKindFor(issue.message)
    ListItem(
        modifier = Modifier.clickable(onClick = onClick),
        leadingContent = {
            if (isError) {
                Icon(
                    AppIcons.ErrorOutline,
                    contentDescription = stringResource(R.string.status_error),
                    tint = MaterialTheme.colorScheme.error,
                )
            } else {
                Icon(
                    AppIcons.WarningAmber,
                    contentDescription = stringResource(R.string.status_warning),
                    tint = MaterialTheme.colorScheme.tertiary,
                )
            }
        },
        headlineContent = { Text(issue.novelTitle) },
        supportingContent = {
            Text(stringResource(issueTextFor(issue.message)), style = MaterialTheme.typography.bodySmall)
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // One visible fix per issue: install the missing source, open the website
                // to pass its check, or just try again. The menu has the rest.
                val fix = when {
                    kind == UpdateIssueKind.SOURCE_MISSING -> IssueFix.INSTALL
                    kind == UpdateIssueKind.CLOUDFLARE && onOpenWebsite != null -> IssueFix.WEBSITE
                    else -> IssueFix.RETRY
                }
                when {
                    isRetrying -> Box(
                        modifier = Modifier.size(48.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                    }
                    fix == IssueFix.INSTALL -> FixButton(
                        AppIcons.Extension, stringResource(R.string.update_issue_install_source), onInstallSource,
                    )
                    fix == IssueFix.WEBSITE -> FixButton(
                        AppIcons.Language, stringResource(R.string.update_issue_open_website), onOpenWebsite ?: {},
                    )
                    else -> FixButton(AppIcons.Refresh, stringResource(R.string.action_retry), onRetry)
                }
                var menuOpen by remember { mutableStateOf(false) }
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(AppIcons.MoreVert, contentDescription = stringResource(R.string.action_more_actions))
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        if (fix != IssueFix.RETRY) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_retry)) },
                                enabled = !isRetrying,
                                onClick = { menuOpen = false; onRetry() },
                            )
                        }
                        if (fix != IssueFix.WEBSITE && onOpenWebsite != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.update_issue_open_website)) },
                                onClick = { menuOpen = false; onOpenWebsite() },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.update_issue_dismiss)) },
                            onClick = { menuOpen = false; onDismiss() },
                        )
                    }
                }
            }
        },
    )
}

private enum class IssueFix { INSTALL, WEBSITE, RETRY }

@Composable
private fun FixButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    PlainTooltipIconButton(onClick = onClick, tooltip = label) { Icon(icon, contentDescription = label) }
}
