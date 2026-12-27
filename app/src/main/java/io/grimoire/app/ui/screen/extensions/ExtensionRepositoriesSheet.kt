package io.grimoire.app.ui.screen.extensions

import io.grimoire.app.ui.component.MenuAction
import io.grimoire.app.ui.component.ActionsMenu
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.grimoire.app.extension.repo.localAddresses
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
    sync: ExtensionSyncState? = null,
    onPage: (RepoPage) -> Unit,
    repos: List<RepoEntity>,
    onAdd: suspend (name: String, url: String) -> Boolean,
    onUpdate: suspend (repo: RepoEntity, name: String, url: String) -> Boolean,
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
                                TextButton(onClick = { onPage(RepoPage.Add()) }) {
                                    Text(stringResource(R.string.extensions_add_repository))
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
                            if (sync != null && sync.choices.enabled) {
                                if (sync.excessUrls.isNotEmpty()) item { LimitNote(R.string.extsync_limit) }
                                if (sync.extensionLimit) item { LimitNote(R.string.extsync_extension_limit) }
                            }
                            items(repos, key = { it.id }) { repo ->
                                RepoRow(
                                    repo = repo,
                                    note = when {
                                        sync == null || !sync.choices.enabled -> null
                                        repo.indexUrl in sync.localOnlyUrls -> R.string.extsync_local
                                        repo.indexUrl in sync.excessUrls -> R.string.extsync_stays
                                        else -> null
                                    },
                                    onToggle = { onToggle(repo) },
                                    onEdit = { onPage(RepoPage.Edit(repo)) },
                                    onRemove = { onPage(RepoPage.Remove(repo)) },
                                )
                            }
                        }
                    }
                }
                is RepoPage.Add -> RepoForm(
                    repos = repos,
                    title = stringResource(R.string.extensions_add_repository),
                    confirmLabel = stringResource(R.string.extensions_add_repository),
                    initialName = page.prefill?.name.orEmpty(),
                    initialUrl = page.prefill?.url.orEmpty(),
                    onBack = toList,
                    onConfirm = onAdd,
                )
                is RepoPage.Edit -> RepoForm(
                    repos = repos,
                    title = stringResource(R.string.extensions_edit_repository),
                    confirmLabel = stringResource(R.string.action_save),
                    initialName = page.repo.name,
                    initialUrl = page.repo.indexUrl,
                    editing = page.repo.id,
                    onBack = toList,
                    onConfirm = { name, url -> onUpdate(page.repo, name, url) },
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
private fun LimitNote(label: Int) {
    androidx.compose.material3.Surface(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shape = MaterialTheme.shapes.medium,
    ) { ExtensionInfoNote(label, Modifier.padding(12.dp)) }
}

@Composable
private fun RepoRow(repo: RepoEntity, note: Int?, onToggle: () -> Unit, onEdit: () -> Unit, onRemove: () -> Unit) {
    ListItem(
        colors = sheetListItemColors(),
        headlineContent = { Text(repo.name) },
        supportingContent = {
            Column {
                Text(repo.indexUrl, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (note != null) Text(stringResource(note), style = MaterialTheme.typography.bodySmall)
            }
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = repo.enabled,
                    onCheckedChange = { onToggle() },
                    modifier = Modifier.semantics { contentDescription = repo.name },
                )
                ActionsMenu(
                    MenuAction(stringResource(R.string.action_edit), onClick = onEdit),
                    MenuAction(stringResource(R.string.action_remove), onClick = onRemove),
                )
            }
        },
    )
}

@Composable
internal fun RepoForm(
    repos: List<RepoEntity>,
    editing: Long? = null,
    title: String,
    confirmLabel: String,
    initialName: String,
    initialUrl: String,
    onBack: () -> Unit,
    onConfirm: suspend (name: String, url: String) -> Boolean,
) {
    // Not saveable: the sheet closes on rotation, and the next repository opened would take the text.
    var name by remember(initialName, initialUrl) { mutableStateOf(initialName) }
    var url by remember(initialName, initialUrl) { mutableStateOf(initialUrl) }
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var rejected by remember(url) { mutableStateOf(false) }
    val trimmed = url.trim()
    val duplicate = rejected || (editing == null || initialUrl != url) && localAddresses.duplicate(repos, url.trim(), editing)
    val urlError = duplicate || trimmed.isNotEmpty() && (!trimmed.startsWith("http", true) || !trimmed.endsWith(".json", true))
    SheetPageHeader(title, onBack = onBack)
    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedTextField(
            value = name, enabled = !saving,
            onValueChange = { name = it },
            label = { Text(stringResource(R.string.extensions_repository_name)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = url, enabled = !saving,
            onValueChange = { url = it },
            label = { Text(stringResource(R.string.extensions_repository_index_url)) },
            placeholder = { Text("https://example.com/index.json") },
            singleLine = true,
            isError = urlError,
            supportingText = if (urlError) ({ Text(stringResource(if (duplicate) R.string.repository_exists else R.string.extensions_repository_url_error)) }) else null,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = {
                saving = true
                scope.launch {
                    if (onConfirm(name, url)) onBack() else rejected = true
                    saving = false
                }
            },
            enabled = !saving && name.isNotBlank() && url.isNotBlank() && !urlError,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(confirmLabel) }
    }
}
