package io.grimoire.ui.component

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * How far something is: a novel's read chapters or a running update. A plain line with square
 * ends that fills from the reading side.
 *
 * @param fraction 0..1. Anything started shows at least a sliver, and only a finished one is full.
 * @param description what a screen reader says, such as "30 of 42 read". Null when text next to
 * the line already says it.
 */
@Composable
fun ReadProgressLine(
    fraction: Float,
    description: String?,
    modifier: Modifier = Modifier,
    height: Dp = 4.dp,
    color: Color = MaterialTheme.colorScheme.primary,
    trackColor: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
) {
    val shown = fraction.coerceIn(0f, 1f)
    Canvas(
        modifier.fillMaxWidth().height(height).clearAndSetSemantics {
            if (description != null) {
                contentDescription = description
                progressBarRangeInfo = ProgressBarRangeInfo(shown, 0f..1f)
            }
        },
    ) {
        drawRect(trackColor)
        val filled = progressLineWidth(shown, size.width, minimum = size.height)
        val left = if (layoutDirection == LayoutDirection.Rtl) size.width - filled else 0f
        drawRect(color, topLeft = Offset(left, 0f), size = Size(filled, size.height))
    }
}

/** Keeps 1 of 900 visible and 899 of 900 unfinished. */
internal fun progressLineWidth(fraction: Float, width: Float, minimum: Float): Float = when {
    fraction <= 0f || width <= 0f -> 0f
    fraction >= 1f -> width
    width <= 2 * minimum -> width * fraction
    else -> (width * fraction).coerceIn(minimum, width - minimum)
}
