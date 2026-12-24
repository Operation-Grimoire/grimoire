package io.grimoire.ui.component

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints

/**
 * Short text in a narrow place. When a large text size leaves no room for it, the text is smaller,
 * so that nothing is cut and no word is broken in two.
 */
@Composable
internal fun FittingText(
    text: String,
    maxLines: Int,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = LocalContentColor.current,
) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(modifier) {
        val width = constraints.maxWidth
        // Every size is measured, because the system does not scale all sizes by the same factor.
        val fitting = remember(text, maxLines, style, density, width) {
            val sizes = SCALES.map { style.scaledBy(it) }
            sizes.firstOrNull { size ->
                val layout = measurer.measure(text, size, maxLines = maxLines, constraints = Constraints(maxWidth = width))
                !layout.hasVisualOverflow && layout.multiParagraph.intrinsics.minIntrinsicWidth <= width
            } ?: sizes.last()
        }
        Text(text = text, style = fitting, color = color, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
    }
}

/** From the full size down to half of it. */
private val SCALES = (20 downTo 10).map { it / 20f }

private fun TextStyle.scaledBy(scale: Float) =
    copy(fontSize = fontSize * scale, lineHeight = lineHeight * scale, letterSpacing = letterSpacing * scale)
