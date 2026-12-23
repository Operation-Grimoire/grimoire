package io.grimoire.app.ui.screen.extensions

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.ui.PendingAddRepo
import io.grimoire.app.ui.component.ListEmptyState
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.component.sheet.sheetListItemColors
import io.grimoire.ui.icon.*

/** What the repositories sheet is showing. Pages replace each other; nothing stacks. */
internal sealed interface RepoPage {
    data object List : RepoPage
    data class Add(val prefill: PendingAddRepo? = null) : RepoPage
    data class Edit(val repo: RepoEntity) : RepoPage
    data class Remove(val repo: RepoEntity) : RepoPage
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ExtensionRepositoriesSheet(
    page: RepoPage,
    onPage: (RepoPage) -> Unit,
    repos: List<RepoEntity>,
    onAdd: (name: String, url: String) -> Unit,
    onUpdate: (repo: RepoEntity, name: String, url: String) -> Unit,
    onToggle: (RepoEntity) -> Unit,
    onRemove: (RepoEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    val toList = { onPage(RepoPage.List) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        BackHandler(enabled = page != RepoPage.List, onBack = toList)
        Column(Modifier.navigationBarsPadding().imePadding().padding(bottom = 16.dp)) {
            when (page) {
                RepoPage.List -> {
                    SheetPageHeader(
                        title = stringResource(R.string.extensions_repositories),
                        action = if (repos.isEmpty()) null else {
                            {
                                val label = stringResource(R.string.extensions_add_repository)
                                PlainTooltipIconButton(onClick = { onPage(RepoPage.Add()) }, tooltip = label) {
                                    Icon(AppIcons.Add, contentDescription = label)
                                }
                            }
                        },
                    )
                    if (repos.isEmpty()) {
                        ListEmptyState(
                            text = stringResource(R.string.extensions_no_repositories),
                            actionLabel = stringResource(R.string.extensions_add_repository),
                            onAction = { onPage(RepoPage.Add()) },
                        )
                    } else {
                        LazyColumn {
                            items(repos, key = { it.id }) { repo ->
                                RepoRow(
                                    repo = repo,
                                    onToggle = { onToggle(repo) },
                                    onEdit = { onPage(RepoPage.Edit(repo)) },
                                    onRemove = { onPage(RepoPage.Remove(repo)) },
                                )
                            }
                        }
                    }
                }
                is RepoPage.Add -> RepoForm(
                    title = stringResource(R.string.extensions_add_repository),
                    confirmLabel = stringResource(R.string.extensions_add_repository),
                    initialName = page.prefill?.name.orEmpty(),
                    initialUrl = page.prefill?.url.orEmpty(),
                    onBack = toList,
                    onConfirm = { name, url -> onAdd(name, url); toList() },
                )
                is RepoPage.Edit -> RepoForm(
                    title = stringResource(R.string.extensions_edit_repository),
                    confirmLabel = stringResource(R.string.action_save),
                    initialName = page.repo.name,
                    initialUrl = page.repo.indexUrl,
                    onBack = toList,
                    onConfirm = { name, url -> onUpdate(page.repo, name, url); toList() },
                )
                is RepoPage.Remove -> {
                    SheetPageHeader(stringResource(R.string.extensions_repo_remove_title, page.repo.name), onBack = toList)
                    Column(
                        Modifier.padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Text(
                            stringResource(R.string.extensions_repo_remove_description),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Button(
                            onClick = { onRemove(page.repo); toList() },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.action_remove)) }
                    }
                }
            }
        }
    }
}

/** Title of a sheet page, with a back arrow on every page but the first. */
@Composable
internal fun SheetPageHeader(
    title: String,
    onBack: (() -> Unit)? = null,
    action: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = if (onBack != null) 4.dp else 16.dp, end = 4.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) {
            val label = stringResource(R.string.action_back)
            PlainTooltipIconButton(onClick = onBack, tooltip = label) {
                Icon(AppIcons.ArrowBack, contentDescription = label)
            }
        }
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f).padding(vertical = 8.dp),
        )
        action?.invoke()
    }
}

@Composable
private fun RepoRow(repo: RepoEntity, onToggle: () -> Unit, onEdit: () -> Unit, onRemove: () -> Unit) {
    var menuExpanded by remember { mutableStateOf(false) }
    ListItem(
        colors = sheetListItemColors(),
        headlineContent = { Text(repo.name) },
        supportingContent = { Text(repo.indexUrl, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = repo.enabled, onCheckedChange = { onToggle() })
                Box {
                    val label = stringResource(R.string.extensions_options)
                    PlainTooltipIconButton(onClick = { menuExpanded = true }, tooltip = label) {
                        Icon(AppIcons.MoreVert, contentDescription = label)
                    }
                    DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_edit)) },
                            onClick = { menuExpanded = false; onEdit() },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_remove)) },
                            onClick = { menuExpanded = false; onRemove() },
                        )
                    }
                }
            }
        },
    )
}

@Composable
private fun RepoForm(
    title: String,
    confirmLabel: String,
    initialName: String,
    initialUrl: String,
    onBack: () -> Unit,
    onConfirm: (name: String, url: String) -> Unit,
) {
    // Not saveable: the sheet closes on rotation, and the next repository opened would take the text.
    var name by remember(initialName, initialUrl) { mutableStateOf(initialName) }
    var url by remember(initialName, initialUrl) { mutableStateOf(initialUrl) }
    val urlError = url.isNotEmpty() && (!url.startsWith("http") || !url.endsWith(".json"))
    SheetPageHeader(title, onBack = onBack)
    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text(stringResource(R.string.extensions_repository_name)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = url,
            onValueChange = { url = it },
            label = { Text(stringResource(R.string.extensions_repository_index_url)) },
            placeholder = { Text("https://example.com/index.json") },
            singleLine = true,
            isError = urlError,
            supportingText = if (urlError) ({ Text(stringResource(R.string.extensions_repository_url_error)) }) else null,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = { onConfirm(name, url) },
            enabled = name.isNotBlank() && url.isNotBlank() && !urlError,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(confirmLabel) }
    }
}
