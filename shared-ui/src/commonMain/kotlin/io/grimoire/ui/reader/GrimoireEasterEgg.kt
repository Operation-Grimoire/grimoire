package io.grimoire.ui.reader

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import kotlin.math.PI
import kotlin.math.sin

// Whole-word, case-insensitive — allows trailing "s" so "grimoires" is also styled. The
// match runs on the *parsed* AnnotatedString (post-HTML), so HTML attribute values like
// href="grimoire" don't leak into the rendered text and can't false-match.
val GRIMOIRE_REGEX = "\\bgrimoires?\\b".toRegex(RegexOption.IGNORE_CASE)

// Wave runs in deep-green → emerald → deep-green, modulated per character so the highlight
// reads like a pulse travelling along the word.
private val GRIMOIRE_DARK = Color(0xFF0A3A0A)
private val GRIMOIRE_LIGHT = Color(0xFF7CFC4D)
// >1 puts more than one crest in the word so even short matches (~8 chars) show
// visible banding rather than a single fade.
private const val GRIMOIRE_WAVE_FREQUENCY = 1.5f

// All paragraphs sample the same 18-step, 1.8-second wave.
fun grimoireWavePhase(elapsedMillis: Long): Float =
    ((elapsedMillis / 100) % 18).toFloat() / 18f

fun grimoireWaveColor(phase: Float, charPos: Float): Color {
    val arg = (GRIMOIRE_WAVE_FREQUENCY * charPos - phase).mod(1f)
    val w = (sin(arg * 2f * PI.toFloat()) + 1f) / 2f
    return lerp(GRIMOIRE_DARK, GRIMOIRE_LIGHT, w)
}
