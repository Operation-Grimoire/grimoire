package io.grimoire.ui.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.time.TimeSource

class GrimoireWaveClock {
    var matchingParagraphs by mutableIntStateOf(0)
    val phase = mutableStateOf(0f)
}

@Composable
fun GrimoireWaveTicker(wave: GrimoireWaveClock, enabled: Boolean) {
    val active = enabled && wave.matchingParagraphs > 0
    if (active) {
        LaunchedEffect(wave) {
            val start = TimeSource.Monotonic.markNow()
            while (true) {
                wave.phase.value = grimoireWavePhase(start.elapsedNow().inWholeMilliseconds)
                delay(100)
            }
        }
    }
}

@Composable
fun ReaderParagraph(
    formattedText: String?,
    plainText: String,
    highlighted: Boolean,
    textStyle: TextStyle,
    foreground: Color,
    paragraphSpacing: Int,
    effectActive: Boolean,
    wave: GrimoireWaveClock,
    onTextLayout: (TextLayoutResult) -> Unit = {},
) {
    // Sources that opt into rich formatting populate
    // `formattedText` with the constrained-HTML subset that
    // readerHtml understands (<i>, <b>, <u>,
    // <a>, <br>, &nbsp;). Otherwise fall back to plain text.
    // Cached per page so we don't re-parse HTML on every
    // recomposition (scroll, TTS highlight, etc.).
    val rendered = remember(formattedText, plainText) {
        formattedText?.let { readerHtml(it) }?.takeIf { it.text.isNotBlank() }
            ?: AnnotatedString(plainText.trim())
    }
    val grimoireMatches = remember(rendered) {
        GRIMOIRE_REGEX.findAll(rendered.text).map { it.range }.toList()
    }
    val hasMatches = grimoireMatches.isNotEmpty()
    if (hasMatches) {
        DisposableEffect(wave) {
            wave.matchingParagraphs++
            onDispose { wave.matchingParagraphs-- }
        }
    }
    val displayText = if (effectActive && hasMatches) {
        buildAnnotatedString {
            append(rendered)
            grimoireMatches.forEach { r ->
                val len = (r.last - r.first + 1).coerceAtLeast(1)
                // One SpanStyle per character so each letter can carry a
                // different phase of the wave.
                for (i in 0 until len) {
                    val pos = i.toFloat() / len
                    val color = grimoireWaveColor(wave.phase.value, pos)
                    // Colour only: a heavier weight would wrap the line differently.
                    addStyle(SpanStyle(color = color), r.first + i, r.first + i + 1)
                }
            }
        }
    } else rendered
    Text(
        text = displayText,
        style = textStyle,
        onTextLayout = onTextLayout,
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (highlighted) {
                    Modifier.background(foreground.copy(alpha = 0.10f))
                } else {
                    Modifier
                },
            )
            .padding(bottom = paragraphSpacing.dp),
    )
}
