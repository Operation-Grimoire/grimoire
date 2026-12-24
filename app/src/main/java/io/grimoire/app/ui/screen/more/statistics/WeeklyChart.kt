package io.grimoire.app.ui.screen.more.statistics

import java.text.DateFormat
import java.util.Date
import io.grimoire.app.R
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * One straight bar for each week, the oldest at the reading side and this week last, with the
 * first week's date and this week's count under them. While [weeks] is null it only keeps its place.
 */
@Composable
internal fun WeeklyChart(weeks: List<Int>?, firstWeek: Long?, modifier: Modifier = Modifier) {
    val description = stringResource(R.string.statistics_weekly_description)
    val bar = MaterialTheme.colorScheme.primary
    val baseline = MaterialTheme.colorScheme.outlineVariant
    Column(
        modifier.fillMaxWidth().clearAndSetSemantics {
            if (weeks != null) contentDescription = "$description: ${weeks.joinToString(", ")}"
        },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Canvas(Modifier.fillMaxWidth().height(96.dp)) {
            val line = 1.dp.toPx()
            drawRect(baseline, topLeft = Offset(0f, size.height - line), size = Size(size.width, line))
            if (weeks.isNullOrEmpty()) return@Canvas
            val gap = 4.dp.toPx()
            val width = (size.width - gap * (weeks.size - 1)) / weeks.size
            barHeights(weeks, size.height - line, minimum = 2.dp.toPx()).forEachIndexed { index, height ->
                val place = if (layoutDirection == LayoutDirection.Rtl) weeks.lastIndex - index else index
                drawRect(bar, topLeft = Offset(place * (width + gap), size.height - line - height), size = Size(width, height))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            val style = MaterialTheme.typography.bodySmall
            val color = MaterialTheme.colorScheme.onSurfaceVariant
            Text(firstWeek?.let { DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it)) }.orEmpty(), style = style, color = color)
            val now = weeks?.lastOrNull() ?: 0
            Text(
                if (now > 0) pluralStringResource(R.plurals.more_statistics_week, now, now) else stringResource(R.string.statistics_this_week),
                style = style,
                color = color,
            )
        }
    }
}

/** The tallest week fills [height]. A week with anything read is at least [minimum] high, and one without has no bar. */
internal fun barHeights(weeks: List<Int>, height: Float, minimum: Float): List<Float> {
    val most = weeks.maxOrNull()?.takeIf { it > 0 } ?: return weeks.map { 0f }
    return weeks.map { count -> if (count <= 0) 0f else (height * count / most).coerceAtLeast(minimum) }
}
