package io.grimoire.app.ui.screen.library

import io.grimoire.app.ui.component.ActionsMenu
import io.grimoire.app.ui.component.AppSearchField
import io.grimoire.app.ui.component.FilterBarButton
import io.grimoire.app.ui.component.FloatingToolbar
import io.grimoire.app.ui.component.MenuAction
import io.grimoire.app.ui.component.SearchBarButton
import io.grimoire.app.ui.tour.TourKey
import io.grimoire.app.ui.tour.tourTarget
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.icon.*
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import io.grimoire.app.R

/**
 * Library's top bar. The search field slides in over it while [searchActive]; its back arrow
 * closes the search. [currentCategory] is the open category tab, or null on the All tab, where
 * the update button has only one thing to do and does it directly.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryTopBar(
    isUnlocked: Boolean,
    currentCategory: String?,
    searchActive: Boolean,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    onCloseSearch: () -> Unit,
    onTitleLongPress: () -> Unit,
    onLock: () -> Unit,
    onUpdateLibrary: () -> Unit,
    onUpdateCategory: () -> Unit,
    onImportBook: () -> Unit,
    onManageCategories: () -> Unit,
    saveSearchState: Boolean = true,
    exitSearchImmediately: Boolean = false,
    privateSearchEpoch: Long? = null,
    onPrivateSearchQueryChange: ((String, Long?) -> Unit)? = null,
) {
    Box {
        TopAppBar(
            title = {
                Text(
                    stringResource(R.string.library_title),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    // Unlocks hidden categories. Without a ripple on purpose: it does not
                    // give away that there is anything to unlock.
                    modifier = Modifier.pointerInput(onTitleLongPress) {
                        detectTapGestures(onLongPress = { onTitleLongPress() })
                    },
                )
            },
            actions = {
                // The only sign that hidden novels are visible, so it stays out of the menu.
                if (isUnlocked) {
                    val lockLabel = stringResource(R.string.library_lock_hidden_categories)
                    PlainTooltipIconButton(onClick = onLock, tooltip = lockLabel) {
                        Icon(AppIcons.Lock, contentDescription = lockLabel)
                    }
                }
                UpdateButton(currentCategory, onUpdateLibrary, onUpdateCategory)
                ActionsMenu(
                    MenuAction(stringResource(R.string.library_import_epub), onClick = onImportBook),
                    MenuAction(stringResource(R.string.library_manage_categories), onClick = onManageCategories),
                    modifier = Modifier.tourTarget(TourKey.LibraryMenu),
                )
            },
        )
        AnimatedVisibility(
            visible = searchActive,
            enter = slideInVertically { -it } + fadeIn(),
            exit = if (exitSearchImmediately) ExitTransition.None else slideOutVertically { -it } + fadeOut(),
        ) {
            val focusRequester = remember { FocusRequester() }
            var fieldPrivateEpoch by remember { mutableStateOf(privateSearchEpoch) }
            if (privateSearchEpoch != null) fieldPrivateEpoch = privateSearchEpoch
            // Coming back to a search that is under way must not raise the keyboard again.
            LaunchedEffect(Unit) { if (searchQuery.isBlank()) focusRequester.requestFocus() }
            val closeLabel = stringResource(R.string.library_close_search)
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
                navigationIcon = {
                    PlainTooltipIconButton(onClick = onCloseSearch, tooltip = closeLabel) {
                        Icon(AppIcons.ArrowBack, contentDescription = closeLabel)
                    }
                },
                title = {
                    AppSearchField(
                        value = searchQuery,
                        onValueChange = { value ->
                            val tagged = onPrivateSearchQueryChange
                            if (tagged != null) tagged(value, fieldPrivateEpoch)
                            else onSearchQueryChange(value)
                        },
                        placeholder = stringResource(R.string.library_search_placeholder),
                        showLeadingIcon = false,
                        saveState = saveSearchState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester),
                    )
                },
            )
        }
    }
}

@Composable
private fun UpdateButton(
    currentCategory: String?,
    onUpdateLibrary: () -> Unit,
    onUpdateCategory: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val updateLibraryLabel = stringResource(R.string.library_update)
    Box {
        PlainTooltipIconButton(
            onClick = { if (currentCategory == null) onUpdateLibrary() else expanded = true },
            tooltip = updateLibraryLabel,
            modifier = Modifier.tourTarget(TourKey.LibraryRefresh),
        ) {
            Icon(AppIcons.Refresh, contentDescription = updateLibraryLabel)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(updateLibraryLabel) },
                onClick = {
                    expanded = false
                    onUpdateLibrary()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.library_update_category, currentCategory.orEmpty())) },
                onClick = {
                    expanded = false
                    onUpdateCategory()
                },
            )
        }
    }
}

/** Library's [FloatingToolbar]. Search opens the field in the top bar. */
@Composable
internal fun LibraryBottomToolbar(
    onSearch: () -> Unit,
    onFilter: () -> Unit,
    filterActive: Boolean,
    modifier: Modifier = Modifier,
) {
    FloatingToolbar(modifier) {
        FilterBarButton(
            active = filterActive,
            onClick = onFilter,
            label = stringResource(R.string.library_filter_and_sort),
            // A long label gives way before Search does.
            modifier = Modifier.weight(1f, fill = false),
        )
        SearchBarButton(onSearch)
    }
}
