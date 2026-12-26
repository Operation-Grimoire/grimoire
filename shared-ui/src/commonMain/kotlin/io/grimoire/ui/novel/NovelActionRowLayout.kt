package io.grimoire.ui.novel

import kotlin.math.ceil

/**
 * Gentle downward scale steps tried uniformly across the row before falling back to an
 * ellipsis on a single word that still cannot fit its slot.
 */
val NOVEL_ACTION_LABEL_SCALES: List<Float> = listOf(1.0f, 0.95f, 0.90f, 0.85f, 0.80f)

/**
 * Minimum ratio between one action slot width and the base label font size before a
 * 3- or 4-action row wraps into two columns (for example at 200% text on a phone).
 */
private const val MIN_SLOT_TO_FONT_RATIO = 6.0f

/**
 * Measurement of one action label at a candidate scale inside its slot width.
 *
 * [breaksInsideWord] is true when two-line layout wraps mid-word (not at whitespace,
 * a hyphen/dash, a non-numeric slash, or a spaceless script boundary such as CJK or Thai).
 */
data class NovelActionLabelMeasurement(
    val minIntrinsicWidthPx: Float,
    val hasVisualOverflow: Boolean,
    val breaksInsideWord: Boolean,
)

/**
 * Uniform typography and wrapping plan shared by every button in [NovelActionRow].
 *
 * Every action in the row renders at [scale]. [singleLineLabels] marks any label that
 * would still break inside a word at the smallest allowed scale so it ellipsizes cleanly
 * on a single line instead.
 */
data class NovelActionRowPlan(
    val columns: Int,
    val scale: Float,
    val singleLineLabels: List<Boolean>,
)

/**
 * Chooses how many equal columns fit comfortably in [availableWidthPx] for [actionCount]
 * actions. At normal text sizes all 3 or 4 actions stay on one row even on a 360dp phone;
 * at large text sizes (such as 200%) the row wraps cleanly into balanced rows (2x2 for 4
 * actions, 2+1 for 3 actions) so labels stay readable.
 */
fun chooseNovelActionColumns(
    actionCount: Int,
    availableWidthPx: Int,
    gapPx: Int,
    baseFontSizePx: Float,
): Int {
    if (actionCount <= 1 || availableWidthPx <= 0 || baseFontSizePx <= 0f) {
        return actionCount.coerceAtLeast(1)
    }
    val minSlotWidthPx = baseFontSizePx * MIN_SLOT_TO_FONT_RATIO
    val maxFitting = ((availableWidthPx + gapPx) / (minSlotWidthPx + gapPx))
        .toInt()
        .coerceIn(1, actionCount)
    // Prefer a balanced 2x2 grid over 3+1 when 4 actions must wrap.
    return if (actionCount == 4 && maxFitting == 3) 2 else maxFitting
}

/**
 * Computes the available text width inside one equal-width button slot.
 */
fun novelActionSlotTextWidthPx(
    availableWidthPx: Int,
    columns: Int,
    gapPx: Int,
    buttonHorizontalPaddingPx: Int,
): Int {
    if (availableWidthPx <= 0 || columns <= 0) return 0
    val totalGaps = gapPx * (columns - 1).coerceAtLeast(0)
    val slotWidth = (availableWidthPx - totalGaps) / columns
    return (slotWidth - buttonHorizontalPaddingPx * 2).coerceAtLeast(1)
}

/**
 * Plans the column count, single shared label scale, and per-label single-line ellipsis
 * fallback for [NovelActionRow]:
 * 1. Evaluates scales lazily from largest to smallest and returns immediately on the first
 *    scale where every label fits in two lines without overflowing or breaking inside a word.
 * 2. If a multi-word label still exceeds two lines (for example a very long custom category
 *    name with several words), keeps the largest scale where no word breaks mid-word so it
 *    wraps at spaces and ellipsizes on line two without shrinking the row unnecessarily.
 * 3. If a single word still exceeds the slot at the smallest allowed scale, uses that scale
 *    uniformly across the row and forces single-line ellipsis on labels that would otherwise
 *    break inside a word.
 */
fun planNovelActionRow(
    labels: List<String>,
    availableWidthPx: Int,
    gapPx: Int,
    buttonHorizontalPaddingPx: Int,
    baseFontSizePx: Float,
    scales: List<Float> = NOVEL_ACTION_LABEL_SCALES,
    measure: (label: String, scale: Float, maxWidthPx: Int) -> NovelActionLabelMeasurement,
): NovelActionRowPlan {
    require(scales.isNotEmpty()) { "scales must not be empty" }
    if (labels.isEmpty()) {
        return NovelActionRowPlan(columns = 1, scale = scales.first(), singleLineLabels = emptyList())
    }
    val columns = chooseNovelActionColumns(
        actionCount = labels.size,
        availableWidthPx = availableWidthPx,
        gapPx = gapPx,
        baseFontSizePx = baseFontSizePx,
    )
    val slotTextWidth = novelActionSlotTextWidthPx(
        availableWidthPx = availableWidthPx,
        columns = columns,
        gapPx = gapPx,
        buttonHorizontalPaddingPx = buttonHorizontalPaddingPx,
    )
    if (slotTextWidth <= 1) {
        return NovelActionRowPlan(
            columns = columns,
            scale = scales.last(),
            singleLineLabels = List(labels.size) { false },
        )
    }

    var firstCleanWordFitScale: Float? = null
    var lastScale = scales.first()
    var lastMeasures: List<NovelActionLabelMeasurement> = emptyList()

    for (scale in scales) {
        val measures = labels.map { label -> measure(label, scale, slotTextWidth) }
        val allWordClean = measures.all { m ->
            !m.breaksInsideWord && ceil(m.minIntrinsicWidthPx).toInt() <= slotTextWidth
        }
        if (allWordClean && measures.none { it.hasVisualOverflow }) {
            return NovelActionRowPlan(
                columns = columns,
                scale = scale,
                singleLineLabels = List(labels.size) { false },
            )
        }
        if (allWordClean && firstCleanWordFitScale == null) {
            firstCleanWordFitScale = scale
        }
        lastScale = scale
        lastMeasures = measures
    }

    if (firstCleanWordFitScale != null) {
        return NovelActionRowPlan(
            columns = columns,
            scale = firstCleanWordFitScale,
            singleLineLabels = List(labels.size) { false },
        )
    }

    val singleLineLabels = labels.indices.map { index ->
        val m = lastMeasures[index]
        m.breaksInsideWord ||
            (ceil(m.minIntrinsicWidthPx).toInt() > slotTextWidth && !hasWordBreakOpportunity(labels[index]))
    }
    return NovelActionRowPlan(
        columns = columns,
        scale = lastScale,
        singleLineLabels = singleLineLabels,
    )
}

/**
 * Returns true if breaking [text] at [lineEnd] splits a word in two.
 * Whitespace, hyphens/dashes, non-numeric slashes (e.g. `Action/Adventure`, but not `10/10`),
 * and scripts written without inter-word spaces (CJK, Thai, Lao, Khmer, Myanmar) are valid
 * break boundaries.
 */
fun isMidWordBreak(text: String, lineEnd: Int): Boolean {
    if (lineEnd <= 0 || lineEnd >= text.length) return false
    val before = text[lineEnd - 1]
    val after = text[lineEnd]
    if (before.isWhitespace() || after.isWhitespace()) return false
    if (before == '-' || before == '\u2010' || before == '\u2013' || before == '\u2014') return false
    if (before == '/' && !after.isDigit()) return false
    if (isSpacelessScript(before) || isSpacelessScript(after)) return false
    return true
}

private fun hasWordBreakOpportunity(text: String): Boolean {
    for (i in text.indices) {
        val ch = text[i]
        if (ch.isWhitespace() ||
            ch == '-' ||
            ch == '\u2010' ||
            ch == '\u2013' ||
            ch == '\u2014' ||
            isSpacelessScript(ch)
        ) {
            return true
        }
        if (ch == '/' && i + 1 < text.length && !text[i + 1].isDigit()) {
            return true
        }
    }
    return false
}

private fun isSpacelessScript(ch: Char): Boolean {
    val code = ch.code
    return code in 0x3040..0x30FF || // Hiragana & Katakana
        code in 0x31F0..0x31FF ||    // Katakana Phonetic Extensions
        code in 0x3400..0x4DBF ||    // CJK Unified Ideographs Extension A
        code in 0x4E00..0x9FFF ||    // CJK Unified Ideographs
        code in 0xF900..0xFAFF ||    // CJK Compatibility Ideographs
        code in 0xFF66..0xFF9F ||    // Halfwidth Katakana
        code in 0x0E00..0x0E7F ||    // Thai
        code in 0x0E80..0x0EFF ||    // Lao
        code in 0x1000..0x109F ||    // Myanmar
        code in 0x1780..0x17FF       // Khmer
}
