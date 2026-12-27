package io.grimoire.app.ui.screen.search

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.grimoire.app.R
import io.grimoire.app.ui.screen.extensions.LocalExtensionSync
import io.grimoire.app.ui.component.AppSearchField
import io.grimoire.app.ui.settings.SettingEntry
import io.grimoire.app.ui.settings.titleText
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.ArrowBack
import io.grimoire.ui.icon.KeyboardArrowRight
import kotlinx.coroutines.flow.drop

/** Finds a page or setting by name. [onOpen] opens the result the user picked. */
@Composable
internal fun SettingsSearchScreen(
    onNavigateBack: () -> Unit,
    onOpen: (SettingEntry) -> Unit,
) {
    val viewModel: SettingsSearchViewModel = hiltViewModel()
    val query by viewModel.query.collectAsStateWithLifecycle()
    val results by viewModel.results.collectAsStateWithLifecycle()
    val keyboard = LocalSoftwareKeyboardController.current
    val context = LocalContext.current
    val extensionAccount = LocalExtensionSync.current?.state?.collectAsStateWithLifecycle()?.value?.account
    LaunchedEffect(extensionAccount) { viewModel.setExtensionAccount(extensionAccount) }
    LaunchedEffect(context) { viewModel.readNames(context) }

    Scaffold(
        topBar = { SearchBar(query, viewModel::search, onNavigateBack) },
    ) { padding ->
        Box(Modifier.padding(padding).consumeWindowInsets(padding).imePadding().fillMaxSize()) {
            val found = results
            if (found != null && found.isEmpty()) {
                Text(
                    stringResource(R.string.global_search_no_results),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
            } else {
                Results(
                    found.orEmpty(),
                    onOpen = {
                        keyboard?.hide()
                        onOpen(it)
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchBar(query: String, onQueryChange: (String) -> Unit, onNavigateBack: () -> Unit) {
    val focusRequester = remember { FocusRequester() }
    // Coming back to a search that is under way must not raise the keyboard again.
    LaunchedEffect(Unit) { if (query.isBlank()) focusRequester.requestFocus() }
    val backLabel = stringResource(R.string.action_back)
    TopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        navigationIcon = {
            PlainTooltipIconButton(onClick = onNavigateBack, tooltip = backLabel) {
                Icon(AppIcons.ArrowBack, contentDescription = backLabel)
            }
        },
        title = {
            AppSearchField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = stringResource(R.string.settings_search),
                showLeadingIcon = false,
                modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
            )
        },
    )
}

@Composable
private fun Results(results: List<SettingEntry>, onOpen: (SettingEntry) -> Unit) {
    val list = rememberLazyListState()
    // New results start at the best one. The first value is skipped, so coming back keeps the place.
    val shown by rememberUpdatedState(results)
    LaunchedEffect(list) { snapshotFlow { shown }.drop(1).collect { list.scrollToItem(0) } }
    LazyColumn(state = list, modifier = Modifier.fillMaxSize()) {
        items(results) { entry -> Result(entry, onClick = { onOpen(entry) }) }
    }
}

/** The name of [entry] over the page it is on, and the heading there if the name needs it. */
@Composable
private fun Result(entry: SettingEntry, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(entry.titleText) },
        supportingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(entry.page.title))
                if (entry.section != null) {
                    Icon(AppIcons.KeyboardArrowRight, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text(stringResource(entry.section))
                }
            }
        },
        modifier = Modifier.clickable(onClick = onClick),
    )
}
