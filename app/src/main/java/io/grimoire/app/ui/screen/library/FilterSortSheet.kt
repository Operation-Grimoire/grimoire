package io.grimoire.app.ui.screen.library

import io.grimoire.ui.icon.*
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import kotlin.math.roundToInt
import io.grimoire.app.data.preferences.AdultFilter
import io.grimoire.app.data.preferences.NovelTypeFilter
import io.grimoire.app.data.preferences.SortDirection
import io.grimoire.app.data.preferences.SortField
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.component.SwipeTabRow
import io.grimoire.ui.component.SwipeTabStyle
import io.grimoire.app.ui.component.sheet.FilterTriState
import io.grimoire.ui.component.sheet.MultiSelectSummaryRow
import io.grimoire.ui.component.sheet.SheetDivider
import io.grimoire.ui.component.sheet.SheetSectionLabel
import io.grimoire.ui.component.sheet.SheetSwitchRow
import io.grimoire.ui.component.sheet.SheetTitle
import io.grimoire.ui.component.sheet.SingleChoiceSegmented
import io.grimoire.app.ui.component.sheet.TriStateFilterRow
import io.grimoire.ui.component.sheet.sheetListItemColors

internal val STATUS_OPTIONS = listOf(
    1 to R.string.library_status_ongoing,
    2 to R.string.library_status_completed,
    3 to R.string.library_status_hiatus,
    4 to R.string.library_status_cancelled,
    0 to R.string.library_status_unknown,
)

internal val NOVEL_TYPE_OPTIONS = listOf(
    NovelTypeFilter.ALL to R.string.source_filter_any,
    NovelTypeFilter.EPUB to R.string.library_type_epub,
    NovelTypeFilter.TXT to R.string.library_type_txt,
    NovelTypeFilter.WEB to R.string.library_type_web,
)

internal val ADULT_OPTIONS = listOf(
    AdultFilter.ANY to R.string.source_filter_any,
    AdultFilter.ONLY_ADULT to R.string.library_filter_adult_only,
    AdultFilter.HIDE_ADULT to R.string.library_filter_adult_hide,
)

internal val SORT_FIELD_OPTIONS = listOf(
    SortField.LAST_READ to R.string.library_sort_last_read,
    SortField.TITLE to R.string.library_sort_title,
    SortField.LAST_UPDATED to R.string.library_sort_last_updated,
    SortField.UNREAD to R.string.library_sort_unread_chapters,
    SortField.TOTAL to R.string.library_sort_total_chapters,
    SortField.USER_RATING to R.string.library_sort_your_rating,
)

/** What [direction] means for [field], in the words of that field. */
@StringRes
internal fun sortDirectionLabel(field: SortField, direction: SortDirection): Int {
    val ascending = direction == SortDirection.ASC
    return when (field) {
        SortField.TITLE -> if (ascending) R.string.library_sort_a_to_z else R.string.library_sort_z_to_a
        SortField.LAST_READ, SortField.LAST_UPDATED ->
            if (ascending) R.string.library_sort_oldest else R.string.library_sort_newest
        SortField.UNREAD, SortField.TOTAL ->
            if (ascending) R.string.library_sort_fewest else R.string.library_sort_most
        SortField.USER_RATING ->
            if (ascending) R.string.library_sort_lowest else R.string.library_sort_highest
    }
}

@Composable
internal fun FilterSortContent(
    sortField: SortField,
    sortDirection: SortDirection,
    filterStatuses: Set<Int>,
    filterStatusesExclude: Set<Int>,
    filterUnreadOnly: Boolean,
    filterDownloadedOnly: Boolean,
    filterNotifyEnabled: Boolean,
    filterAutoDownloadEnabled: Boolean,
    filterMinUserRating: Int,
    filterMaxUserRating: Int,
    filterType: NovelTypeFilter,
    filterAdult: AdultFilter,
    filterSourceIds: Set<Long>,
    librarySources: List<Pair<Long, String>>,
    filterActive: Boolean,
    onClearFilters: () -> Unit,
    onSortFieldChange: (SortField) -> Unit,
    onToggleSortDirection: () -> Unit,
    onStatusStateChange: (Int, FilterTriState) -> Unit,
    onUnreadOnlyChange: (Boolean) -> Unit,
    onDownloadedOnlyChange: (Boolean) -> Unit,
    onNotifyEnabledChange: (Boolean) -> Unit,
    onAutoDownloadEnabledChange: (Boolean) -> Unit,
    onUserRatingRangeChange: (Int, Int) -> Unit,
    onFilterTypeChange: (NovelTypeFilter) -> Unit,
    onFilterAdultChange: (AdultFilter) -> Unit,
    onToggleFilterSource: (Long?) -> Unit,
) {
    // The source list replaces the sheet's content instead of opening over it.
    var showSources by rememberSaveable { mutableStateOf(false) }
    if (showSources) {
        SourcePage(
            sources = librarySources,
            selectedIds = filterSourceIds,
            onToggle = onToggleFilterSource,
            onBack = { showSources = false },
        )
        return
    }

    // Dragging the rating slider must not swipe the pager: the slider consumes
    // its thumb drag, but delta past the value bounds propagates up and scrolls
    // the tabs (#314). Freeze pager scrolling while a thumb is being dragged.
    var ratingSliderDragged by remember { mutableStateOf(false) }
    SwipeTabRow(
        tabs = listOf(
            stringResource(R.string.library_filter_tab),
            stringResource(R.string.library_sort_tab),
        ),
        style = SwipeTabStyle.Secondary,
        // Inside a sheet: wrap the page height instead of filling the screen.
        fillHeight = false,
        userScrollEnabled = !ratingSliderDragged,
    ) { page ->
        // Each page scrolls on its own so a long status/source list (or the
        // sort list on a short screen) is always reachable inside the sheet.
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
        ) {
            when (page) {
                0 -> FilterTab(
                    onRatingSliderDragged = { ratingSliderDragged = it },
                    filterStatuses = filterStatuses,
                    filterStatusesExclude = filterStatusesExclude,
                    filterUnreadOnly = filterUnreadOnly,
                    filterDownloadedOnly = filterDownloadedOnly,
                    filterNotifyEnabled = filterNotifyEnabled,
                    filterAutoDownloadEnabled = filterAutoDownloadEnabled,
                    filterMinUserRating = filterMinUserRating,
                    filterMaxUserRating = filterMaxUserRating,
                    filterType = filterType,
                    filterAdult = filterAdult,
                    filterSourceIds = filterSourceIds,
                    librarySources = librarySources,
                    onStatusStateChange = onStatusStateChange,
                    onUnreadOnlyChange = onUnreadOnlyChange,
                    onDownloadedOnlyChange = onDownloadedOnlyChange,
                    onNotifyEnabledChange = onNotifyEnabledChange,
                    onAutoDownloadEnabledChange = onAutoDownloadEnabledChange,
                    onUserRatingRangeChange = onUserRatingRangeChange,
                    onFilterTypeChange = onFilterTypeChange,
                    onFilterAdultChange = onFilterAdultChange,
                    onOpenSources = { showSources = true },
                    filterActive = filterActive,
                    onClearFilters = onClearFilters,
                )
                1 -> SortTab(
                    sortField = sortField,
                    sortDirection = sortDirection,
                    onSortFieldChange = onSortFieldChange,
                    onToggleSortDirection = onToggleSortDirection,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilterTab(
    onRatingSliderDragged: (Boolean) -> Unit,
    filterStatuses: Set<Int>,
    filterStatusesExclude: Set<Int>,
    filterUnreadOnly: Boolean,
    filterDownloadedOnly: Boolean,
    filterNotifyEnabled: Boolean,
    filterAutoDownloadEnabled: Boolean,
    filterMinUserRating: Int,
    filterMaxUserRating: Int,
    filterType: NovelTypeFilter,
    filterAdult: AdultFilter,
    filterSourceIds: Set<Long>,
    librarySources: List<Pair<Long, String>>,
    onStatusStateChange: (Int, FilterTriState) -> Unit,
    onUnreadOnlyChange: (Boolean) -> Unit,
    onDownloadedOnlyChange: (Boolean) -> Unit,
    onNotifyEnabledChange: (Boolean) -> Unit,
    onAutoDownloadEnabledChange: (Boolean) -> Unit,
    onUserRatingRangeChange: (Int, Int) -> Unit,
    onFilterTypeChange: (NovelTypeFilter) -> Unit,
    onFilterAdultChange: (AdultFilter) -> Unit,
    onOpenSources: () -> Unit,
    filterActive: Boolean,
    onClearFilters: () -> Unit,
) {
    Column {
        SheetSectionLabel(stringResource(R.string.library_filter_status))
        STATUS_OPTIONS.forEach { (status, labelRes) ->
            TriStateFilterRow(
                name = stringResource(labelRes),
                state = when (status) {
                    in filterStatuses -> FilterTriState.INCLUDE
                    in filterStatusesExclude -> FilterTriState.EXCLUDE
                    else -> FilterTriState.ANY
                },
                onStateChange = { onStatusStateChange(status, it) },
            )
        }
        if (librarySources.size > 1 || filterSourceIds.isNotEmpty()) {
            MultiSelectSummaryRow(
                title = stringResource(R.string.library_filter_source),
                selectedCount = filterSourceIds.size,
                onClick = onOpenSources,
            )
        }
        SheetSectionLabel(stringResource(R.string.library_filter_type))
        Spacer(Modifier.height(4.dp))
        SingleChoiceSegmented(
            options = NOVEL_TYPE_OPTIONS.map { it.first },
            selected = filterType,
            onSelect = onFilterTypeChange,
            label = { option ->
                stringResource(NOVEL_TYPE_OPTIONS.first { it.first == option }.second)
            },
            modifier = Modifier.padding(top = 2.dp, bottom = 6.dp),
        )
        SheetSectionLabel(stringResource(R.string.library_filter_adult))
        SingleChoiceSegmented(
            options = ADULT_OPTIONS.map { it.first },
            selected = filterAdult,
            onSelect = onFilterAdultChange,
            label = { option -> stringResource(ADULT_OPTIONS.first { it.first == option }.second) },
            modifier = Modifier.padding(top = 6.dp, bottom = 6.dp),
        )
        // Local drag state so the pref is written once per gesture (on release), not on
        // every frame. Re-seeded whenever the persisted values change.
        var range by remember(filterMinUserRating, filterMaxUserRating) {
            mutableStateOf(filterMinUserRating.toFloat()..filterMaxUserRating.toFloat())
        }
        val lo = range.start.roundToInt()
        val hi = range.endInclusive.roundToInt()
        val ratingActive = lo > 1 || hi < 10
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                stringResource(R.string.library_sort_your_rating),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                if (ratingActive) (if (lo == hi) "$lo" else "$lo – $hi") else stringResource(R.string.library_filter_rating_any),
                style = MaterialTheme.typography.labelMedium,
                color = if (ratingActive) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        val startInteraction = remember { MutableInteractionSource() }
        val endInteraction = remember { MutableInteractionSource() }
        val startDragged by startInteraction.collectIsDraggedAsState()
        val endDragged by endInteraction.collectIsDraggedAsState()
        LaunchedEffect(startDragged, endDragged) {
            onRatingSliderDragged(startDragged || endDragged)
        }
        RangeSlider(
            value = range,
            onValueChange = { range = it },
            startInteractionSource = startInteraction,
            endInteractionSource = endInteraction,
            onValueChangeFinished = {
                onUserRatingRangeChange(
                    range.start.roundToInt(),
                    range.endInclusive.roundToInt(),
                )
            },
            valueRange = 1f..10f,
            steps = 8, // 10 discrete stops
            // Wider than the sheet's usual 16dp: a thumb parked at min/max
            // otherwise sits inside the system back-gesture zone, so grabbing
            // it triggers a back-swipe instead of a drag.
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 32.dp)
                // The slider only consumes the horizontal part of a drag; the
                // vertical remainder of a diagonal gesture propagates up and
                // drags the sheet / scrolls the page. Swallow whatever the
                // slider left unconsumed so a gesture that starts here stays
                // here. Runs in the Main pass after the slider (child-first),
                // so thumb dragging is unaffected.
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            event.changes.forEach { change ->
                                if (change.positionChanged()) change.consume()
                            }
                        }
                    }
                },
        )
        SheetDivider(Modifier.padding(vertical = 6.dp))
        SheetSwitchRow(
            title = stringResource(R.string.library_filter_unread_only),
            checked = filterUnreadOnly,
            onCheckedChange = onUnreadOnlyChange,
        )
        SheetSwitchRow(
            title = stringResource(R.string.library_filter_has_downloads),
            checked = filterDownloadedOnly,
            onCheckedChange = onDownloadedOnlyChange,
        )
        SheetSwitchRow(
            title = stringResource(R.string.novel_notifications_on),
            checked = filterNotifyEnabled,
            onCheckedChange = onNotifyEnabledChange,
        )
        SheetSwitchRow(
            title = stringResource(R.string.library_filter_auto_download_on),
            checked = filterAutoDownloadEnabled,
            onCheckedChange = onAutoDownloadEnabledChange,
        )
        // Always here, so turning the first filter on moves nothing.
        TextButton(
            onClick = onClearFilters,
            enabled = filterActive,
            modifier = Modifier.padding(horizontal = 4.dp),
        ) { Text(stringResource(R.string.library_clear_filters)) }
    }
}

/** Source picker, shown in the sheet in place of the filters. */
@Composable
private fun SourcePage(
    sources: List<Pair<Long, String>>,
    selectedIds: Set<Long>,
    onToggle: (Long?) -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    Column {
        val backLabel = stringResource(R.string.action_back)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
        ) {
            PlainTooltipIconButton(onClick = onBack, tooltip = backLabel) {
                Icon(AppIcons.ArrowBack, contentDescription = backLabel)
            }
            SheetTitle(stringResource(R.string.library_filter_source), Modifier.weight(1f))
            TextButton(onClick = { onToggle(null) }, enabled = selectedIds.isNotEmpty()) {
                Text(stringResource(R.string.action_clear))
            }
        }
        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp), modifier = Modifier.navigationBarsPadding()) {
            items(sources, key = { it.first }) { (id, label) ->
                val checked = id in selectedIds
                ListItem(
                    colors = sheetListItemColors(),
                    headlineContent = { Text(label) },
                    leadingContent = { Checkbox(checked = checked, onCheckedChange = null) },
                    modifier = Modifier.toggleable(
                        value = checked,
                        role = Role.Checkbox,
                        onValueChange = { onToggle(id) },
                    ),
                )
            }
        }
    }
}

@Composable
private fun SortTab(
    sortField: SortField,
    sortDirection: SortDirection,
    onSortFieldChange: (SortField) -> Unit,
    onToggleSortDirection: () -> Unit,
) {
    Column(Modifier.padding(vertical = 8.dp)) {
        SORT_FIELD_OPTIONS.forEach { (field, labelRes) ->
            val selected = sortField == field
            // Tapping the active row flips the direction in place; tapping any other
            // row promotes that field to active without changing the direction. This
            // is the standard Material sort pattern and avoids needing a separate
            // arrow button per row.
            ListItem(
                colors = sheetListItemColors(),
                headlineContent = { Text(stringResource(labelRes)) },
                leadingContent = {
                    if (selected) {
                        Icon(
                            imageVector = if (sortDirection == SortDirection.ASC) {
                                AppIcons.ArrowUpward
                            } else AppIcons.ArrowDownward,
                            // The trailing text says the direction.
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    } else {
                        // Reserve the leading slot so labels stay aligned across rows.
                        Spacer(Modifier.size(24.dp))
                    }
                },
                trailingContent = if (selected) {
                    { Text(stringResource(sortDirectionLabel(field, sortDirection))) }
                } else null,
                modifier = Modifier.clickable {
                    if (selected) onToggleSortDirection() else onSortFieldChange(field)
                },
            )
        }
    }
}
