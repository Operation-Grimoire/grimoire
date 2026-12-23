package io.grimoire.app.ui.screen.novelupdates

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.R
import io.grimoire.app.data.novelupdates.NuListingFilter
import io.grimoire.app.data.novelupdates.NuRankingType
import io.grimoire.app.ui.screen.browse.ChoiceDropdown
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.icon.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NovelUpdatesBrowserScreen(
    onNavigateBack: () -> Unit,
    onSeriesClick: (slug: String) -> Unit,
    onOpenWebView: (url: String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: NovelUpdatesBrowserViewModel = hiltViewModel(),
) {
    val mode by viewModel.mode.collectAsState()
    val rankingType by viewModel.rankingType.collectAsState()
    val filter by viewModel.filter.collectAsState()

    var showFilters by remember { mutableStateOf(false) }

    Column(modifier.fillMaxSize()) {
        TopAppBar(
            navigationIcon = {
                PlainTooltipIconButton(onClick = onNavigateBack, tooltip = stringResource(R.string.action_back)) {
                    Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                }
            },
            title = {
                Text(stringResource(if (mode == NuBrowseMode.RANKINGS) R.string.nu_rankings else R.string.nu_latest))
            },
            actions = {
                NuListingActions(
                    filtersActive = filter != NuListingFilter(),
                    onOpenWebsite = { onOpenWebView(viewModel.currentPageUrl()) },
                    onFilters = { showFilters = true },
                )
            },
        )

        if (mode == NuBrowseMode.RANKINGS) {
            ChoiceDropdown(
                options = NuRankingType.entries,
                selected = rankingType,
                onSelect = viewModel::setRankingType,
                label = { rankingLabel(it) },
            )
        }

        NuResultsArea(viewModel.pager, onSeriesClick, Modifier.weight(1f))
    }

    if (showFilters) {
        NuListingFilterDialog(
            current = filter,
            onDismiss = { showFilters = false },
            onApply = {
                showFilters = false
                viewModel.applyFilter(it)
            },
        )
    }
}

@Composable
private fun rankingLabel(type: NuRankingType) = stringResource(
    when (type) {
        NuRankingType.POPULAR_MONTH -> R.string.nu_ranking_popular_month
        NuRankingType.POPULAR_ALL -> R.string.nu_ranking_popular_all
        NuRankingType.ACTIVITY_WEEK -> R.string.nu_ranking_activity_week
        NuRankingType.ACTIVITY_MONTH -> R.string.nu_ranking_activity_month
        NuRankingType.ACTIVITY_ALL -> R.string.nu_ranking_activity_all
    },
)
