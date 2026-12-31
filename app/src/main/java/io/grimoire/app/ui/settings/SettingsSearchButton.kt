package io.grimoire.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.ui.component.FloatingToolbar
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.Search

/**
 * Opens the search for settings. Sits at the bottom centre of More and Settings, within reach of
 * the thumb and with the look of [FloatingToolbar]. It has its own place below the rows: see
 * [SettingsListWithSearch].
 */
@Composable
internal fun SettingsSearchButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        onClick = onClick,
        modifier = modifier.padding(BUTTON_MARGIN).semantics { role = Role.Button },
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainer,
        shadowElevation = 3.dp,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ButtonDefaults.IconSpacing),
            modifier = Modifier.height(buttonHeight()).padding(start = 20.dp, end = 24.dp),
        ) {
            Icon(AppIcons.Search, contentDescription = null)
            Text(stringResource(R.string.settings_search), style = MaterialTheme.typography.labelLarge, maxLines = 1)
        }
    }
}

/**
 * The rows of More and Settings. They scroll above the search button, which covers none of them.
 *
 * @param rows where each row stands in the list, for a list that is to be cut through one when it
 * goes on: see [listHeight]
 */
@Composable
internal fun SettingsListWithSearch(
    onSearch: () -> Unit,
    modifier: Modifier = Modifier,
    rows: () -> List<IntRange> = { emptyList() },
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .layout { measurable, constraints ->
                        val height = listHeight(rows(), constraints.maxHeight)
                        val list = measurable.measure(constraints.copy(maxHeight = height))
                        layout(list.width, list.height) { list.place(0, 0) }
                    }
                    .verticalScroll(rememberScrollState()),
                content = content,
            )
        }
        SettingsSearchButton(onSearch, Modifier.align(Alignment.CenterHorizontally))
    }
}

/**
 * How high a list with [rows] is when there is [room] for it. One that goes on ends inside a row,
 * not between two, so that it is seen to go on.
 */
internal fun listHeight(rows: List<IntRange>, room: Int): Int {
    if (rows.isEmpty() || rows.last().last < room) return room
    fun IntRange.height() = last - first + 1
    // In the middle third of a row, what is cut is plain to see.
    if (rows.any { room in it.first + it.height() / 3..it.first + it.height() * 2 / 3 }) return room
    return rows.map { it.first + it.height() / 2 }.lastOrNull { it < room } ?: room
}

/** Grows with the text. */
@Composable
private fun buttonHeight(): Dp {
    val line = with(LocalDensity.current) { MaterialTheme.typography.labelLarge.lineHeight.toDp() }
    return maxOf(56.dp, line + 32.dp)
}

private val BUTTON_MARGIN = 8.dp
