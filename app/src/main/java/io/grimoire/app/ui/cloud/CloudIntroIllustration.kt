package io.grimoire.app.ui.cloud

import android.animation.ValueAnimator
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Calm theme-colored illustration of a phone and a computer open to the exact same
 * reading line of a book, connected by a gentle continuity arc. Respects system
 * reduced-motion settings via [ValueAnimator.areAnimatorsEnabled].
 */
@Composable
internal fun CloudIntroIllustration(
    modifier: Modifier = Modifier,
    height: Dp = 148.dp,
    reducedMotion: Boolean = remember { !ValueAnimator.areAnimatorsEnabled() },
) {
    val scheme = MaterialTheme.colorScheme
    // Kept as a State<Float> and read strictly inside Canvas draw scope so the animation
    // never triggers recomposition inside ModalBottomSheet.
    val progressState: State<Float> = if (reducedMotion) {
        remember { mutableFloatStateOf(0.5f) }
    } else {
        val transition = rememberInfiniteTransition(label = "cloudIntroSync")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 3600, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "syncPulse",
        )
    }

    val stageColor = scheme.surfaceContainerHigh
    val frameFill = scheme.surface
    val frameStroke = scheme.outlineVariant
    val primary = scheme.primary
    val primarySoft = scheme.primaryContainer
    val tertiary = scheme.tertiary
    val textLine = scheme.onSurfaceVariant.copy(alpha = 0.24f)
    val textLineStrong = scheme.onSurfaceVariant.copy(alpha = 0.36f)
    val arcColor = scheme.primary.copy(alpha = 0.42f)

    Surface(
        color = stageColor,
        shape = RoundedCornerShape(20.dp),
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(20.dp)),
    ) {
        Canvas(modifier = Modifier.fillMaxWidth().height(height)) {
            val w = size.width
            val h = size.height
            val scale = (h / 148.dp.toPx()).coerceIn(0.65f, 1.15f)

            // Soft tonal backdrop circles (flat shapes, no gradients/glows)
            drawCircle(
                color = primarySoft.copy(alpha = 0.55f),
                radius = 44.dp.toPx() * scale,
                center = Offset(w * 0.26f, h * 0.56f),
            )
            drawCircle(
                color = primarySoft.copy(alpha = 0.42f),
                radius = 52.dp.toPx() * scale,
                center = Offset(w * 0.72f, h * 0.50f),
            )

            // --- Left device: Phone ---
            val phoneW = 54.dp.toPx() * scale
            val phoneH = 96.dp.toPx() * scale
            val phoneLeft = w * 0.27f - phoneW * 0.5f
            val phoneTop = h * 0.52f - phoneH * 0.5f
            val phoneRadius = 11.dp.toPx() * scale

            drawDeviceBody(
                topLeft = Offset(phoneLeft, phoneTop),
                size = Size(phoneW, phoneH),
                radius = phoneRadius,
                fill = frameFill,
                stroke = frameStroke,
                strokeWidth = 1.6.dp.toPx(),
            )
            // Phone speaker pill
            val pillW = 14.dp.toPx() * scale
            drawRoundRect(
                color = frameStroke,
                topLeft = Offset(phoneLeft + (phoneW - pillW) / 2f, phoneTop + 6.dp.toPx() * scale),
                size = Size(pillW, 2.5.dp.toPx() * scale),
                cornerRadius = CornerRadius(2.dp.toPx()),
            )
            // Phone page lines + highlighted reading place
            val phonePad = 8.dp.toPx() * scale
            val phoneHighlightY = drawReadingLines(
                left = phoneLeft + phonePad,
                top = phoneTop + 17.dp.toPx() * scale,
                width = phoneW - phonePad * 2f,
                lineCount = 6,
                activeIndex = 2,
                lineSpacing = 11.dp.toPx() * scale,
                lineHeight = 4.dp.toPx() * scale,
                normalColor = textLine,
                headingColor = textLineStrong,
                activeColor = primary,
                bookmarkColor = tertiary,
            )

            // --- Right device: Laptop / Desktop reader ---
            val screenW = 118.dp.toPx() * scale
            val screenH = 78.dp.toPx() * scale
            val screenLeft = w * 0.68f - screenW * 0.5f
            val screenTop = h * 0.48f - screenH * 0.5f
            val screenRadius = 9.dp.toPx() * scale

            drawDeviceBody(
                topLeft = Offset(screenLeft, screenTop),
                size = Size(screenW, screenH),
                radius = screenRadius,
                fill = frameFill,
                stroke = frameStroke,
                strokeWidth = 1.6.dp.toPx(),
            )
            // Laptop base bar
            val baseW = screenW + 18.dp.toPx() * scale
            val baseH = 6.dp.toPx() * scale
            val baseLeft = screenLeft - 9.dp.toPx() * scale
            val baseTop = screenTop + screenH + 2.dp.toPx() * scale
            drawRoundRect(
                color = frameStroke,
                topLeft = Offset(baseLeft, baseTop),
                size = Size(baseW, baseH),
                cornerRadius = CornerRadius(3.dp.toPx() * scale),
            )
            // Two-page book spread inside the desktop window
            val dividerX = screenLeft + screenW * 0.5f
            drawLine(
                color = frameStroke.copy(alpha = 0.7f),
                start = Offset(dividerX, screenTop + 10.dp.toPx() * scale),
                end = Offset(dividerX, screenTop + screenH - 10.dp.toPx() * scale),
                strokeWidth = 1.dp.toPx(),
            )
            // Left page lines
            val pagePad = 10.dp.toPx() * scale
            val colW = screenW * 0.5f - pagePad * 1.5f
            drawReadingLines(
                left = screenLeft + pagePad,
                top = screenTop + 13.dp.toPx() * scale,
                width = colW,
                lineCount = 5,
                activeIndex = -1,
                lineSpacing = 11.dp.toPx() * scale,
                lineHeight = 3.8.dp.toPx() * scale,
                normalColor = textLine,
                headingColor = textLineStrong,
                activeColor = primary,
                bookmarkColor = tertiary,
            )
            // Right page lines with the EXACT same highlighted reading place
            val desktopHighlightY = drawReadingLines(
                left = dividerX + pagePad * 0.7f,
                top = screenTop + 13.dp.toPx() * scale,
                width = colW,
                lineCount = 5,
                activeIndex = 2,
                lineSpacing = 11.dp.toPx() * scale,
                lineHeight = 3.8.dp.toPx() * scale,
                normalColor = textLine,
                headingColor = textLineStrong,
                activeColor = primary,
                bookmarkColor = tertiary,
            )

            // --- Continuity arc linking the exact same reading place across both devices ---
            val start = Offset(phoneLeft + phoneW - 2.dp.toPx() * scale, phoneHighlightY)
            val end = Offset(screenLeft + 2.dp.toPx() * scale, desktopHighlightY)
            val control = Offset((start.x + end.x) / 2f, minOf(start.y, end.y) - 24.dp.toPx() * scale)
            val arc = Path().apply {
                moveTo(start.x, start.y)
                quadraticTo(control.x, control.y, end.x, end.y)
            }
            drawPath(
                path = arc,
                color = arcColor,
                style = Stroke(
                    width = 2.dp.toPx(),
                    cap = StrokeCap.Round,
                    pathEffect = PathEffect.dashPathEffect(
                        floatArrayOf(5.dp.toPx() * scale, 5.dp.toPx() * scale),
                    ),
                ),
            )
            // Anchor endpoints on each device's reading line
            val endpointR = 3.2.dp.toPx() * scale
            drawCircle(color = primary, radius = endpointR, center = start)
            drawCircle(color = primary, radius = endpointR, center = end)

            // Single calm traveling page-place marker along the quadratic curve
            val t = progressState.value
            val inv = 1f - t
            val dotX = inv * inv * start.x + 2f * inv * t * control.x + t * t * end.x
            val dotY = inv * inv * start.y + 2f * inv * t * control.y + t * t * end.y
            drawCircle(
                color = frameFill,
                radius = 6.dp.toPx() * scale,
                center = Offset(dotX, dotY),
            )
            drawCircle(
                color = primary,
                radius = 4.dp.toPx() * scale,
                center = Offset(dotX, dotY),
            )
        }
    }
}

private fun DrawScope.drawDeviceBody(
    topLeft: Offset,
    size: Size,
    radius: Float,
    fill: Color,
    stroke: Color,
    strokeWidth: Float,
) {
    drawRoundRect(
        color = fill,
        topLeft = topLeft,
        size = size,
        cornerRadius = CornerRadius(radius),
    )
    drawRoundRect(
        color = stroke,
        topLeft = topLeft,
        size = size,
        cornerRadius = CornerRadius(radius),
        style = Stroke(width = strokeWidth),
    )
}

/** Draws clean page text bars with one optional highlighted reading-place line; returns the active line's Y center. */
private fun DrawScope.drawReadingLines(
    left: Float,
    top: Float,
    width: Float,
    lineCount: Int,
    activeIndex: Int,
    lineSpacing: Float,
    lineHeight: Float,
    normalColor: Color,
    headingColor: Color,
    activeColor: Color,
    bookmarkColor: Color,
): Float {
    val widthFactors = floatArrayOf(0.58f, 0.96f, 0.88f, 0.94f, 0.72f, 0.84f)
    var activeY = top + lineHeight / 2f
    for (i in 0 until lineCount) {
        val y = top + i * lineSpacing
        val factor = widthFactors[i % widthFactors.size]
        val isActive = i == activeIndex
        val color = when {
            isActive -> activeColor
            i == 0 -> headingColor
            else -> normalColor
        }
        val lineLeft = if (isActive) left + 4.dp.toPx() else left
        val lineW = (width * factor - if (isActive) 4.dp.toPx() else 0f).coerceAtLeast(4f)
        if (isActive) {
            // Subtle bookmark bar at the start of the active reading line
            drawRoundRect(
                color = bookmarkColor,
                topLeft = Offset(left, y - 1.dp.toPx()),
                size = Size(2.5.dp.toPx(), lineHeight + 2.dp.toPx()),
                cornerRadius = CornerRadius(1.5.dp.toPx()),
            )
            activeY = y + lineHeight / 2f
        }
        drawRoundRect(
            color = color,
            topLeft = Offset(lineLeft, y),
            size = Size(lineW, lineHeight),
            cornerRadius = CornerRadius(lineHeight / 2f),
        )
    }
    return activeY
}
