package io.grimoire.app.ui.screen.library

import io.grimoire.app.ui.component.AppSearchField
import io.grimoire.app.ui.tour.TourKey
import io.grimoire.app.ui.tour.tourTarget
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.icon.*
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
                UpdateButton(
                    currentCategory = currentCategory,
                    // Next to the padlock the label does not fit a narrow phone in every language.
                    showLabel = !isUnlocked,
                    onUpdateLibrary = onUpdateLibrary,
                    onUpdateCategory = onUpdateCategory,
                )
                LibraryMenu(onImportBook, onManageCategories)
            },
        )
        AnimatedVisibility(
            visible = searchActive,
            enter = slideInVertically { -it } + fadeIn(),
            exit = slideOutVertically { -it } + fadeOut(),
        ) {
            val focusRequester = remember { FocusRequester() }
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
                        onValueChange = onSearchQueryChange,
                        placeholder = stringResource(R.string.library_search_placeholder),
                        showLeadingIcon = false,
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
    showLabel: Boolean,
    onUpdateLibrary: () -> Unit,
    onUpdateCategory: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val updateLibraryLabel = stringResource(R.string.library_update)
    val onClick = { if (currentCategory == null) onUpdateLibrary() else expanded = true }
    val tourModifier = Modifier.tourTarget(TourKey.LibraryRefresh)
    Box {
        if (showLabel) {
            LabeledBarButton(
                icon = { Icon(AppIcons.Refresh, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize)) },
                label = stringResource(R.string.action_update),
                onClick = onClick,
                modifier = tourModifier,
            )
        } else {
            PlainTooltipIconButton(onClick = onClick, tooltip = updateLibraryLabel, modifier = tourModifier) {
                Icon(AppIcons.Refresh, contentDescription = updateLibraryLabel)
            }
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

@Composable
private fun LibraryMenu(onImportBook: () -> Unit, onManageCategories: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val label = stringResource(R.string.library_more_actions)
    Box {
        PlainTooltipIconButton(
            onClick = { expanded = true },
            tooltip = label,
            modifier = Modifier.tourTarget(TourKey.LibraryMenu),
        ) {
            Icon(AppIcons.MoreVert, contentDescription = label)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.library_import_epub)) },
                onClick = {
                    expanded = false
                    onImportBook()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.library_manage_categories)) },
                onClick = {
                    expanded = false
                    onManageCategories()
                },
            )
        }
    }
}

/** An action of the bars whose icon alone would not say what it does. */
@Composable
private fun LabeledBarButton(
    icon: @Composable () -> Unit,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    TextButton(
        onClick = onClick,
        modifier = modifier,
        colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current),
        contentPadding = ButtonDefaults.TextButtonWithIconContentPadding,
    ) {
        icon()
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * Floating toolbar pill anchored bottom-centre on Library, mirroring Browse: Filter opens the
 * filter/sort sheet and carries a dot while a filter is on, Search opens the top-bar field.
 */
@Composable
internal fun LibraryBottomToolbar(
    onSearch: () -> Unit,
    onFilter: () -> Unit,
    filterActive: Boolean,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainer,
        shadowElevation = 3.dp,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            LabeledBarButton(
                icon = {
                    BadgedBox(badge = { if (filterActive) Badge() }) {
                        Icon(AppIcons.FilterList, contentDescription = null)
                    }
                },
                label = stringResource(R.string.library_filter_and_sort),
                onClick = onFilter,
                // A long label gives way before Search does.
                modifier = Modifier.weight(1f, fill = false),
            )
            val searchLabel = stringResource(R.string.library_search)
            PlainTooltipIconButton(onClick = onSearch, tooltip = searchLabel) {
                Icon(AppIcons.Search, contentDescription = searchLabel)
            }
        }
    }
}
