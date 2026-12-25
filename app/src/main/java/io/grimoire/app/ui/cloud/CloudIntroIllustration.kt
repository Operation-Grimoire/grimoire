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
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.sin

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

/**
 * Grimoire Ghost variant of the cloud sync illustration: the Grimoire app-icon ghost glides
 * calmly between a phone and a computer carrying the highlighted reading page. Uses theme
 * colors that stay crisp on both light and dark surfaces, and stands still with reduced motion.
 */
@Composable
internal fun CloudIntroGhostIllustration(
    modifier: Modifier = Modifier,
    height: Dp = 156.dp,
    reducedMotion: Boolean = remember { !ValueAnimator.areAnimatorsEnabled() },
) {
    val scheme = MaterialTheme.colorScheme
    val progressState: State<Float> = if (reducedMotion) {
        remember { mutableFloatStateOf(0.5f) }
    } else {
        val transition = rememberInfiniteTransition(label = "cloudIntroGhostSync")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 3800, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "ghostGlide",
        )
    }

    val stageColor = scheme.surfaceContainerHigh
    val isLight = stageColor.luminance() > 0.5f
    val frameFill = scheme.surface
    val frameStroke = scheme.outlineVariant
    val primary = scheme.primary
    val primarySoft = scheme.primaryContainer
    val tertiary = scheme.tertiary
    val textLine = scheme.onSurfaceVariant.copy(alpha = 0.24f)
    val textLineStrong = scheme.onSurfaceVariant.copy(alpha = 0.36f)
    val arcColor = scheme.primary.copy(alpha = if (isLight) 0.38f else 0.44f)
    val ghostFill = if (isLight) scheme.surface else scheme.primary
    val ghostOutline = if (isLight) scheme.primary else Color.Transparent
    val ghostEyeColor = if (isLight) scheme.primary else scheme.onPrimary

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
            val scale = (h / 156.dp.toPx()).coerceIn(0.65f, 1.15f)

            // Soft tonal backdrop shapes (flat theme colors)
            drawCircle(
                color = primarySoft.copy(alpha = if (isLight) 0.52f else 0.38f),
                radius = 40.dp.toPx() * scale,
                center = Offset(w * 0.20f, h * 0.58f),
            )
            drawCircle(
                color = primarySoft.copy(alpha = if (isLight) 0.38f else 0.30f),
                radius = 48.dp.toPx() * scale,
                center = Offset(w * 0.77f, h * 0.54f),
            )

            // --- Left device: Phone ---
            val phoneW = 50.dp.toPx() * scale
            val phoneH = 90.dp.toPx() * scale
            val phoneLeft = w * 0.20f - phoneW * 0.5f
            val phoneTop = h * 0.54f - phoneH * 0.5f
            val phoneRadius = 10.dp.toPx() * scale

            drawDeviceBody(
                topLeft = Offset(phoneLeft, phoneTop),
                size = Size(phoneW, phoneH),
                radius = phoneRadius,
                fill = frameFill,
                stroke = frameStroke,
                strokeWidth = 1.5.dp.toPx(),
            )
            val pillW = 13.dp.toPx() * scale
            drawRoundRect(
                color = frameStroke,
                topLeft = Offset(phoneLeft + (phoneW - pillW) / 2f, phoneTop + 5.5.dp.toPx() * scale),
                size = Size(pillW, 2.4.dp.toPx() * scale),
                cornerRadius = CornerRadius(2.dp.toPx()),
            )
            val phonePad = 7.dp.toPx() * scale
            val phoneHighlightY = drawReadingLines(
                left = phoneLeft + phonePad,
                top = phoneTop + 16.dp.toPx() * scale,
                width = phoneW - phonePad * 2f,
                lineCount = 6,
                activeIndex = 2,
                lineSpacing = 10.5.dp.toPx() * scale,
                lineHeight = 3.8.dp.toPx() * scale,
                normalColor = textLine,
                headingColor = textLineStrong,
                activeColor = primary,
                bookmarkColor = tertiary,
            )

            // --- Right device: Laptop / Desktop reader ---
            val screenW = 108.dp.toPx() * scale
            val screenH = 72.dp.toPx() * scale
            val screenLeft = w * 0.77f - screenW * 0.5f
            val screenTop = h * 0.52f - screenH * 0.5f
            val screenRadius = 8.5.dp.toPx() * scale

            drawDeviceBody(
                topLeft = Offset(screenLeft, screenTop),
                size = Size(screenW, screenH),
                radius = screenRadius,
                fill = frameFill,
                stroke = frameStroke,
                strokeWidth = 1.5.dp.toPx(),
            )
            val baseW = screenW + 16.dp.toPx() * scale
            val baseH = 5.5.dp.toPx() * scale
            drawRoundRect(
                color = frameStroke,
                topLeft = Offset(screenLeft - 8.dp.toPx() * scale, screenTop + screenH + 2.dp.toPx() * scale),
                size = Size(baseW, baseH),
                cornerRadius = CornerRadius(3.dp.toPx() * scale),
            )
            val dividerX = screenLeft + screenW * 0.5f
            drawLine(
                color = frameStroke.copy(alpha = 0.7f),
                start = Offset(dividerX, screenTop + 9.dp.toPx() * scale),
                end = Offset(dividerX, screenTop + screenH - 9.dp.toPx() * scale),
                strokeWidth = 1.dp.toPx(),
            )
            val pagePad = 9.dp.toPx() * scale
            val colW = screenW * 0.5f - pagePad * 1.45f
            drawReadingLines(
                left = screenLeft + pagePad,
                top = screenTop + 12.dp.toPx() * scale,
                width = colW,
                lineCount = 5,
                activeIndex = -1,
                lineSpacing = 10.dp.toPx() * scale,
                lineHeight = 3.5.dp.toPx() * scale,
                normalColor = textLine,
                headingColor = textLineStrong,
                activeColor = primary,
                bookmarkColor = tertiary,
            )
            val desktopHighlightY = drawReadingLines(
                left = dividerX + pagePad * 0.65f,
                top = screenTop + 12.dp.toPx() * scale,
                width = colW,
                lineCount = 5,
                activeIndex = 2,
                lineSpacing = 10.dp.toPx() * scale,
                lineHeight = 3.5.dp.toPx() * scale,
                normalColor = textLine,
                headingColor = textLineStrong,
                activeColor = primary,
                bookmarkColor = tertiary,
            )

            // --- Continuity arc from phone reading line to computer reading line ---
            val start = Offset(phoneLeft + phoneW - 1.dp.toPx() * scale, phoneHighlightY)
            val end = Offset(screenLeft + 1.dp.toPx() * scale, desktopHighlightY)
            val control = Offset((start.x + end.x) / 2f, minOf(start.y, end.y) - 34.dp.toPx() * scale)
            val arc = Path().apply {
                moveTo(start.x, start.y)
                quadraticTo(control.x, control.y, end.x, end.y)
            }
            drawPath(
                path = arc,
                color = arcColor,
                style = Stroke(
                    width = 1.8.dp.toPx(),
                    cap = StrokeCap.Round,
                    pathEffect = PathEffect.dashPathEffect(
                        floatArrayOf(4.5.dp.toPx() * scale, 5.dp.toPx() * scale),
                    ),
                ),
            )
            val endpointR = 3.dp.toPx() * scale
            drawCircle(color = primary, radius = endpointR, center = start)
            drawCircle(color = primary, radius = endpointR, center = end)

            // --- Subtle geometric stars echoing the app icon ---
            val u = 1.dp.toPx() * scale
            drawFourPointStar(
                center = Offset(control.x - 32f * u, control.y + 4f * u),
                radius = 4.2f * u,
                color = primary.copy(alpha = 0.55f),
            )
            drawFourPointStar(
                center = Offset(control.x + 30f * u, control.y + 2f * u),
                radius = 3.4f * u,
                color = tertiary.copy(alpha = 0.65f),
            )
            drawCircle(
                color = primary.copy(alpha = 0.42f),
                radius = 1.8f * u,
                center = Offset(control.x - 24f * u, control.y + 38f * u),
            )
            drawCircle(
                color = tertiary.copy(alpha = 0.45f),
                radius = 1.6f * u,
                center = Offset(control.x + 26f * u, control.y + 34f * u),
            )

            // --- Grimoire Ghost gliding calmly with the bookmarked reading page ---
            val raw = progressState.value
            val t = if (reducedMotion) 0.48f else 0.34f + raw * 0.28f
            val inv = 1f - t
            val arcX = inv * inv * start.x + 2f * inv * t * control.x + t * t * end.x
            val arcY = inv * inv * start.y + 2f * inv * t * control.y + t * t * end.y
            val bobY = if (reducedMotion) 0f else -sin(raw * PI).toFloat() * 4f * u
            val ghostCenter = Offset(arcX - 4f * u, arcY - 6f * u + bobY)
            val tiltDeg = if (reducedMotion) 2f else -2f + raw * 7f

            translate(left = ghostCenter.x, top = ghostCenter.y) {
                rotate(degrees = tiltDeg, pivot = Offset.Zero) {
                    drawGrimoireGhost(
                        unit = 1.05f * u,
                        fill = ghostFill,
                        outline = ghostOutline,
                        stageHalo = stageColor,
                        eyeColor = ghostEyeColor,
                    )
                    // Carried mini book page next to the ghost's reaching right hand
                    drawCarriedReadingPage(
                        topLeft = Offset(19f * u, -7f * u),
                        unit = 1.0f * u,
                        pageFill = frameFill,
                        pageStroke = primary,
                        lineColor = textLineStrong,
                        activeLineColor = primary,
                        bookmarkColor = tertiary,
                    )
                }
            }
        }
    }
}

private fun DrawScope.drawGrimoireGhost(
    unit: Float,
    fill: Color,
    outline: Color,
    stageHalo: Color,
    eyeColor: Color,
) {
    val ghost = Path().apply {
        moveTo(0f, -24f * unit)
        // Right side of dome head
        cubicTo(11f * unit, -24f * unit, 15f * unit, -16f * unit, 15f * unit, -6f * unit)
        // Right outstretched arm reaching forward toward the carried page
        cubicTo(15f * unit, 0f, 22f * unit, 3f * unit, 21f * unit, 8f * unit)
        cubicTo(20f * unit, 12f * unit, 15f * unit, 11f * unit, 13f * unit, 8f * unit)
        // Right lower body tapering into S-curved wispy tail
        cubicTo(12f * unit, 14f * unit, 7f * unit, 17f * unit, 3f * unit, 19f * unit)
        cubicTo(-1f * unit, 21f * unit, 4f * unit, 25f * unit, 0.5f * unit, 29f * unit)
        cubicTo(-2.5f * unit, 26f * unit, -7f * unit, 23f * unit, -6f * unit, 17f * unit)
        // Left flowing arm (matches the playful asymmetric pose of the app icon)
        cubicTo(-6f * unit, 13.5f * unit, -9f * unit, 13f * unit, -13f * unit, 15f * unit)
        cubicTo(-17f * unit, 17f * unit, -21f * unit, 15f * unit, -19f * unit, 11f * unit)
        cubicTo(-17f * unit, 7f * unit, -14f * unit, 3f * unit, -14f * unit, -6f * unit)
        // Left side of dome head back to crown
        cubicTo(-14f * unit, -16f * unit, -11f * unit, -24f * unit, 0f, -24f * unit)
        close()
    }

    // Soft cutout mask so the dashed continuity arc never cuts visually through the ghost
    drawPath(
        path = ghost,
        color = stageHalo,
        style = Stroke(width = 4.5f * unit, join = StrokeJoin.Round, cap = StrokeCap.Round),
    )
    drawPath(path = ghost, color = fill)
    if (outline.alpha > 0f) {
        drawPath(
            path = ghost,
            color = outline,
            style = Stroke(width = 1.6f * unit, join = StrokeJoin.Round, cap = StrokeCap.Round),
        )
    }

    // Two expressive vertical oval eyes shifted subtly toward the destination computer
    val eyeW = 4.6f * unit
    val eyeH = 8.0f * unit
    drawOval(
        color = eyeColor,
        topLeft = Offset(-6.2f * unit, -14.5f * unit),
        size = Size(eyeW, eyeH),
    )
    drawOval(
        color = eyeColor,
        topLeft = Offset(3.0f * unit, -14.5f * unit),
        size = Size(eyeW, eyeH),
    )
}

private fun DrawScope.drawCarriedReadingPage(
    topLeft: Offset,
    unit: Float,
    pageFill: Color,
    pageStroke: Color,
    lineColor: Color,
    activeLineColor: Color,
    bookmarkColor: Color,
) {
    val pageW = 14.5f * unit
    val pageH = 18.5f * unit
    rotate(degrees = -10f, pivot = Offset(topLeft.x + pageW / 2f, topLeft.y + pageH / 2f)) {
        drawRoundRect(
            color = pageFill,
            topLeft = topLeft,
            size = Size(pageW, pageH),
            cornerRadius = CornerRadius(2.8f * unit),
        )
        drawRoundRect(
            color = pageStroke,
            topLeft = topLeft,
            size = Size(pageW, pageH),
            cornerRadius = CornerRadius(2.8f * unit),
            style = Stroke(width = 1.3f * unit),
        )
        // Mini lines inside carried page with matching highlighted reading line
        val pad = 2.6f * unit
        val lineW = pageW - pad * 2f
        val lineH = 1.9f * unit
        drawRoundRect(
            color = lineColor,
            topLeft = Offset(topLeft.x + pad, topLeft.y + 3.4f * unit),
            size = Size(lineW * 0.72f, lineH),
            cornerRadius = CornerRadius(lineH / 2f),
        )
        // Highlighted reading line + bookmark mark
        drawRoundRect(
            color = bookmarkColor,
            topLeft = Offset(topLeft.x + pad, topLeft.y + 7.4f * unit),
            size = Size(1.6f * unit, lineH + 0.8f * unit),
            cornerRadius = CornerRadius(0.8f * unit),
        )
        drawRoundRect(
            color = activeLineColor,
            topLeft = Offset(topLeft.x + pad + 2.4f * unit, topLeft.y + 7.8f * unit),
            size = Size((lineW - 2.4f * unit) * 0.92f, lineH),
            cornerRadius = CornerRadius(lineH / 2f),
        )
        drawRoundRect(
            color = lineColor,
            topLeft = Offset(topLeft.x + pad, topLeft.y + 12.2f * unit),
            size = Size(lineW * 0.82f, lineH),
            cornerRadius = CornerRadius(lineH / 2f),
        )
    }
}

private fun DrawScope.drawFourPointStar(
    center: Offset,
    radius: Float,
    color: Color,
) {
    val inner = radius * 0.28f
    val star = Path().apply {
        moveTo(center.x, center.y - radius)
        quadraticTo(center.x + inner * 0.4f, center.y - inner * 0.4f, center.x + radius, center.y)
        quadraticTo(center.x + inner * 0.4f, center.y + inner * 0.4f, center.x, center.y + radius)
        quadraticTo(center.x - inner * 0.4f, center.y + inner * 0.4f, center.x - radius, center.y)
        quadraticTo(center.x - inner * 0.4f, center.y - inner * 0.4f, center.x, center.y - radius)
        close()
    }
    drawPath(path = star, color = color)
}
