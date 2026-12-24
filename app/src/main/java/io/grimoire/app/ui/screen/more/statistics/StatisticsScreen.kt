package io.grimoire.app.ui.screen.more.statistics

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.R
import io.grimoire.app.ui.screen.settings.common.SettingsSectionHeader
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.icon.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StatisticsScreen(
    onNavigateBack: () -> Unit,
    viewModel: StatisticsViewModel = hiltViewModel(),
) {
    // While null, the labels hold their places and the values stay blank.
    val statistics by viewModel.statistics.collectAsState()
    val reading = statistics?.reading
    val library = statistics?.library

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.statistics_title)) },
                navigationIcon = {
                    PlainTooltipIconButton(onClick = onNavigateBack, tooltip = stringResource(R.string.action_back)) {
                        Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(Modifier.padding(padding), contentPadding = PaddingValues(bottom = 16.dp)) {
            item {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 16.dp)) {
                    Text(
                        text = reading?.chaptersRead?.formatted() ?: " ",
                        style = MaterialTheme.typography.displayMedium,
                    )
                    Text(
                        text = stringResource(R.string.statistics_chapters_read),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (reading?.chaptersRead == 0) {
                        Text(
                            text = stringResource(R.string.statistics_empty_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    } else {
                        WeeklyChart(statistics?.weeks, statistics?.firstWeek, Modifier.padding(top = 24.dp))
                    }
                }
            }
            item { StatRow(R.string.statistics_words_read, reading?.wordsRead?.formatted()) }
            item { StatRow(R.string.statistics_novels_started, reading?.novelsStarted?.formatted()) }
            item { StatRow(R.string.statistics_novels_completed, reading?.novelsCompleted?.formatted()) }

            item { SettingsSectionHeader(stringResource(R.string.statistics_library)) }
            item { StatRow(R.string.statistics_library_novels, library?.favoriteNovels?.formatted()) }
            item { StatRow(R.string.statistics_library_chapters, library?.libraryChapters?.formatted()) }
            item { StatRow(R.string.statistics_library_unread, library?.libraryUnreadChapters?.formatted()) }
            item { StatRow(R.string.statistics_downloaded, library?.downloadedChapters?.formatted()) }
        }
    }
}

@Composable
private fun StatRow(labelRes: Int, value: String?) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {}
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(stringResource(labelRes), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Text(value.orEmpty(), style = MaterialTheme.typography.bodyLarge)
    }
}

private fun Int.formatted(): String = "%,d".format(this)
private fun Long.formatted(): String = "%,d".format(this)
