package io.grimoire.app.ui.screen.novelupdates

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.data.novelupdates.NuBrowseFilter
import io.grimoire.app.data.novelupdates.NuBrowseSort
import io.grimoire.app.data.novelupdates.NuGenres
import io.grimoire.app.data.novelupdates.NuLanguages
import io.grimoire.app.data.novelupdates.NuListingFilter
import io.grimoire.app.data.novelupdates.NuNovelType
import io.grimoire.app.data.novelupdates.NuStoryStatus
import io.grimoire.app.data.novelupdates.NuTag
import io.grimoire.app.ui.component.sheet.FilterTriState
import io.grimoire.app.ui.component.sheet.TriStateFilterRow
import io.grimoire.app.ui.screen.browse.CheckOptionRow
import io.grimoire.app.ui.screen.browse.ChoiceDropdown
import io.grimoire.app.ui.screen.browse.FilterFormDialog
import io.grimoire.app.ui.screen.browse.FilterPickerPage
import io.grimoire.app.ui.screen.browse.SearchableOptionList
import io.grimoire.ui.component.sheet.MultiSelectSummaryRow
import io.grimoire.ui.component.sheet.SheetSectionLabel
import io.grimoire.ui.component.sheet.SingleChoiceSegmented
import io.grimoire.ui.component.sheet.TriStateSummaryRow

/** The option lists that open as a page inside the filter forms. */
private enum class NuPicker { GENRES, LANGUAGES, TAGS }

/** Filter form of the Rankings and Latest listings. */
@Composable
internal fun NuListingFilterDialog(
    current: NuListingFilter,
    onDismiss: () -> Unit,
    onApply: (NuListingFilter) -> Unit,
) {
    val genres = remember { namesOf(current.genres, NuGenres.all).toMutableStateList() }
    val languages = remember { namesOf(current.languages, NuLanguages.all).toMutableStateList() }
    var matchAll by remember { mutableStateOf(current.genresMatchAll) }
    var picker by remember { mutableStateOf<NuPicker?>(null) }

    val genreLabels = NuGenres.all.keys.associateWith { localizedNuGenre(it) }
    val languageLabels = NuLanguages.all.keys.associateWith { localizedNuLanguage(it) }

    FilterFormDialog(
        onDismiss = onDismiss,
        onConfirm = {
            onApply(
                NuListingFilter(
                    languages = languages.mapNotNull { NuLanguages.all[it] },
                    genres = genres.mapNotNull { NuGenres.all[it] },
                    genresMatchAll = matchAll,
                ),
            )
        },
        page = when (picker) {
            NuPicker.GENRES -> checkPage(stringResource(R.string.nu_genres), genreLabels, genres)
            NuPicker.LANGUAGES -> checkPage(stringResource(R.string.nu_language), languageLabels, languages)
            else -> null
        },
        onClosePage = { picker = null },
    ) {
        MultiSelectSummaryRow(
            title = stringResource(R.string.nu_genres),
            selectedCount = genres.size,
            onClick = { picker = NuPicker.GENRES },
        )
        MatchModeSegmented(selectedCount = genres.size, matchAll = matchAll, onChange = { matchAll = it })
        MultiSelectSummaryRow(
            title = stringResource(R.string.nu_language),
            selectedCount = languages.size,
            onClick = { picker = NuPicker.LANGUAGES },
        )
    }
}

/** Filter form of the NovelUpdates search. */
@Composable
internal fun NuSearchFilterDialog(
    current: NuBrowseFilter,
    tags: List<NuTag>,
    tagsLoading: Boolean,
    onDismiss: () -> Unit,
    onApply: (NuBrowseFilter) -> Unit,
) {
    var sort by remember { mutableStateOf(current.sort) }
    var ascending by remember { mutableStateOf(current.orderAscending) }
    var status by remember { mutableStateOf(current.storyStatus) }
    var genresMatchAll by remember { mutableStateOf(current.genresMatchAll) }
    var tagsMatchAll by remember { mutableStateOf(current.tagsMatchAll) }
    val genres = remember {
        triStates(namesOf(current.genresInclude, NuGenres.all), namesOf(current.genresExclude, NuGenres.all))
    }
    val tagStates = remember { triStates(current.tagsInclude, current.tagsExclude) }
    val languages = remember { namesOf(current.languages, NuLanguages.all).toMutableStateList() }
    val types = remember { current.novelTypes.toMutableStateList() }
    var picker by remember { mutableStateOf<NuPicker?>(null) }

    val genreLabels = NuGenres.all.keys.associateWith { localizedNuGenre(it) }
    val languageLabels = NuLanguages.all.keys.associateWith { localizedNuLanguage(it) }
    val tagLabels = remember(tags) { tags.associate { it.id to it.name } }

    FilterFormDialog(
        onDismiss = onDismiss,
        onConfirm = {
            onApply(
                NuBrowseFilter(
                    query = current.query,
                    sort = sort,
                    orderAscending = ascending,
                    languages = languages.mapNotNull { NuLanguages.all[it] },
                    genresInclude = genres.keysIn(FilterTriState.INCLUDE).mapNotNull { NuGenres.all[it] },
                    genresExclude = genres.keysIn(FilterTriState.EXCLUDE).mapNotNull { NuGenres.all[it] },
                    genresMatchAll = genresMatchAll,
                    novelTypes = types.toList(),
                    storyStatus = status,
                    tagsInclude = tagStates.keysIn(FilterTriState.INCLUDE),
                    tagsExclude = tagStates.keysIn(FilterTriState.EXCLUDE),
                    tagsMatchAll = tagsMatchAll,
                ),
            )
        },
        page = when (picker) {
            NuPicker.GENRES -> triStatePage(stringResource(R.string.nu_genres), genreLabels, genres)
            NuPicker.LANGUAGES -> checkPage(stringResource(R.string.nu_language), languageLabels, languages)
            NuPicker.TAGS -> triStatePage(stringResource(R.string.nu_tags), tagLabels, tagStates)
            null -> null
        },
        onClosePage = { picker = null },
    ) {
        ChoiceDropdown(
            options = NuBrowseSort.entries,
            selected = sort,
            onSelect = { sort = it },
            label = { sortLabel(it) },
            fieldLabel = stringResource(R.string.nu_order_by),
        )
        SingleChoiceSegmented(
            options = listOf(false, true),
            selected = ascending,
            onSelect = { ascending = it },
            label = { asc -> stringResource(if (asc) R.string.nu_ascending else R.string.nu_descending) },
            modifier = Modifier.padding(vertical = 4.dp),
        )
        ChoiceDropdown(
            options = NuStoryStatus.entries,
            selected = status,
            onSelect = { status = it },
            label = { storyStatusLabel(it) },
            fieldLabel = stringResource(R.string.nu_story_status),
        )
        TriStateSummaryRow(
            title = stringResource(R.string.nu_genres),
            includedCount = genres.keysIn(FilterTriState.INCLUDE).size,
            excludedCount = genres.keysIn(FilterTriState.EXCLUDE).size,
            onClick = { picker = NuPicker.GENRES },
        )
        MatchModeSegmented(
            selectedCount = genres.keysIn(FilterTriState.INCLUDE).size,
            matchAll = genresMatchAll,
            onChange = { genresMatchAll = it },
        )
        TriStateSummaryRow(
            title = stringResource(if (tagsLoading) R.string.nu_loading_tags else R.string.nu_tags),
            includedCount = tagStates.keysIn(FilterTriState.INCLUDE).size,
            excludedCount = tagStates.keysIn(FilterTriState.EXCLUDE).size,
            onClick = { picker = NuPicker.TAGS },
            enabled = tags.isNotEmpty(),
        )
        MatchModeSegmented(
            selectedCount = tagStates.keysIn(FilterTriState.INCLUDE).size,
            matchAll = tagsMatchAll,
            onChange = { tagsMatchAll = it },
        )
        MultiSelectSummaryRow(
            title = stringResource(R.string.nu_language),
            selectedCount = languages.size,
            onClick = { picker = NuPicker.LANGUAGES },
        )
        SheetSectionLabel(stringResource(R.string.nu_novel_type))
        NuNovelType.entries.forEach { type ->
            CheckOptionRow(
                name = stringResource(
                    when (type) {
                        NuNovelType.LIGHT_NOVEL -> R.string.nu_type_light_novel
                        NuNovelType.PUBLISHED_NOVEL -> R.string.nu_type_published_novel
                        NuNovelType.WEB_NOVEL -> R.string.nu_type_web_novel
                    },
                ),
                checked = type.id in types,
                onToggle = { types.toggle(type.id) },
            )
        }
    }
}

/** Whether a result needs every selected option or just one. Pointless for fewer than two. */
@Composable
private fun MatchModeSegmented(selectedCount: Int, matchAll: Boolean, onChange: (Boolean) -> Unit) {
    if (selectedCount < 2) return
    SingleChoiceSegmented(
        options = listOf(false, true),
        selected = matchAll,
        onSelect = onChange,
        label = { all -> stringResource(if (all) R.string.nu_match_all else R.string.nu_match_any) },
        modifier = Modifier.padding(vertical = 4.dp),
    )
}

private fun checkPage(
    title: String,
    labels: Map<String, String>,
    checked: SnapshotStateList<String>,
) = FilterPickerPage(
    title = title,
    clearEnabled = checked.isNotEmpty(),
    onClear = { checked.clear() },
) { modifier ->
    val options = remember(labels) { labels.keys.toList() }
    SearchableOptionList(options, { labels.getValue(it) }, { it }, modifier) { option ->
        CheckOptionRow(
            name = labels.getValue(option),
            checked = option in checked,
            onToggle = { checked.toggle(option) },
        )
    }
}

private fun triStatePage(
    title: String,
    labels: Map<String, String>,
    states: SnapshotStateMap<String, FilterTriState>,
) = FilterPickerPage(
    title = title,
    clearEnabled = states.isNotEmpty(),
    onClear = { states.clear() },
) { modifier ->
    val options = remember(labels) { labels.keys.toList() }
    SearchableOptionList(options, { labels.getValue(it) }, { it }, modifier) { option ->
        TriStateFilterRow(
            name = labels.getValue(option),
            state = states[option] ?: FilterTriState.ANY,
            onStateChange = { if (it == FilterTriState.ANY) states.remove(option) else states[option] = it },
        )
    }
}

private fun namesOf(ids: List<String>, table: Map<String, String>): List<String> =
    ids.mapNotNull { id -> table.entries.firstOrNull { it.value == id }?.key }

private fun triStates(included: List<String>, excluded: List<String>) =
    mutableStateMapOf<String, FilterTriState>().apply {
        included.forEach { put(it, FilterTriState.INCLUDE) }
        excluded.forEach { put(it, FilterTriState.EXCLUDE) }
    }

private fun Map<String, FilterTriState>.keysIn(state: FilterTriState): List<String> =
    filterValues { it == state }.keys.toList()

private fun SnapshotStateList<String>.toggle(item: String) {
    if (!remove(item)) add(item)
}

@Composable
private fun sortLabel(sort: NuBrowseSort) = stringResource(
    when (sort) {
        NuBrowseSort.READERS -> R.string.nu_sort_readers
        NuBrowseSort.LAST_UPDATED -> R.string.nu_sort_last_updated
        NuBrowseSort.RATING -> R.string.nu_sort_rating
        NuBrowseSort.RANK -> R.string.nu_sort_rank
        NuBrowseSort.REVIEWS -> R.string.nu_sort_reviews
        NuBrowseSort.CHAPTERS -> R.string.nu_sort_chapters
        NuBrowseSort.FREQUENCY -> R.string.nu_sort_frequency
        NuBrowseSort.TITLE -> R.string.nu_sort_title
    },
)

@Composable
private fun storyStatusLabel(status: NuStoryStatus) = stringResource(
    when (status) {
        NuStoryStatus.ANY -> R.string.source_filter_any
        NuStoryStatus.COMPLETED -> R.string.library_status_completed
        NuStoryStatus.ONGOING -> R.string.library_status_ongoing
        NuStoryStatus.HIATUS -> R.string.library_status_hiatus
    },
)
