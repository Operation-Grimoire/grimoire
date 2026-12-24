package io.grimoire.app.ui.component

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import io.grimoire.ui.component.selectedRowColor

/** The lowest contrast at which text of any size is still easy to read (WCAG AA). */
internal const val READABLE_CONTRAST = 4.5f

internal fun contrast(a: Color, b: Color): Float {
    val (dark, light) = listOf(a.luminance(), b.luminance()).sorted()
    return (light + 0.05f) / (dark + 0.05f)
}

/** [text] as faint as it can be on every one of [backgrounds], but not fainter than half. */
internal fun fadedColor(text: Color, backgrounds: List<Color>): Color {
    for (percent in 50..95 step 5) {
        val faded = text.copy(alpha = percent / 100f)
        if (backgrounds.all { contrast(faded.compositeOver(it), it) >= READABLE_CONTRAST }) return faded
    }
    return text
}

/** Color of the text and icons of a row whose chapters are all read, selected or not. */
@Composable
internal fun fadedRowColor(): Color {
    val text = MaterialTheme.colorScheme.onSurface
    val surface = MaterialTheme.colorScheme.surface
    val selected = selectedRowColor()
    return remember(text, surface, selected) { fadedColor(text, listOf(surface, selected.compositeOver(surface))) }
}
