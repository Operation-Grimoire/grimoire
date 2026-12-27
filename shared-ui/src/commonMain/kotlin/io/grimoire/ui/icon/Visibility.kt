package io.grimoire.ui.icon

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

@Suppress("CheckReturnValue")
public val AppIcons.Visibility: ImageVector
  get() {
    if (_Visibility != null) {
      return _Visibility!!
    }
    _Visibility =
      ImageVector.Builder(
          name = "visibility",
          defaultWidth = 24.dp,
          defaultHeight = 24.dp,
          viewportWidth = 24f,
          viewportHeight = 24f,
        )
        .apply {
          path(
            fill = SolidColor(Color.Black),
            fillAlpha = 1f,
            stroke = null,
            strokeAlpha = 1f,
            strokeLineWidth = 1f,
            strokeLineCap = StrokeCap.Butt,
            strokeLineJoin = StrokeJoin.Bevel,
            strokeLineMiter = 1f,
            pathFillType = PathFillType.Companion.NonZero,
          ) {
            moveTo(15.1875f, 14.6875f)
            quadTo(16.5f, 13.375f, 16.5f, 11.5f)
            reflectiveQuadToRelative(-1.3125f, -3.1875f)
            quadTo(13.875f, 7f, 12f, 7f)
            reflectiveQuadToRelative(-3.1875f, 1.3125f)
            quadTo(7.5f, 9.625f, 7.5f, 11.5f)
            reflectiveQuadToRelative(1.3125f, 3.1875f)
            quadTo(10.125f, 16f, 12f, 16f)
            reflectiveQuadToRelative(3.1875f, -1.3125f)
            close()
            moveToRelative(-5.1f, -1.275f)
            quadTo(9.3f, 12.625f, 9.3f, 11.5f)
            reflectiveQuadToRelative(0.7875f, -1.9125f)
            quadTo(10.875f, 8.8f, 12f, 8.8f)
            reflectiveQuadToRelative(1.9125f, 0.7875f)
            quadTo(14.7f, 10.375f, 14.7f, 11.5f)
            reflectiveQuadToRelative(-0.7875f, 1.9125f)
            quadTo(13.125f, 14.2f, 12f, 14.2f)
            reflectiveQuadToRelative(-1.9125f, -0.7875f)
            close()
            moveTo(5.35f, 16.9625f)
            quadTo(2.35f, 14.925f, 1f, 11.5f)
            quadToRelative(1.35f, -3.425f, 4.35f, -5.4625f)
            reflectiveQuadTo(12f, 4f)
            quadToRelative(3.65f, 0f, 6.65f, 2.0375f)
            reflectiveQuadTo(23f, 11.5f)
            quadToRelative(-1.35f, 3.425f, -4.35f, 5.4625f)
            reflectiveQuadTo(12f, 19f)
            quadToRelative(-3.65f, 0f, -6.65f, -2.0375f)
            close()
            moveTo(12f, 11.5f)
            close()
            moveToRelative(5.1875f, 4.0125f)
            quadTo(19.55f, 14.025f, 20.8f, 11.5f)
            quadToRelative(-1.25f, -2.525f, -3.6125f, -4.0125f)
            reflectiveQuadTo(12f, 6f)
            quadToRelative(-2.825f, 0f, -5.1875f, 1.4875f)
            reflectiveQuadTo(3.2f, 11.5f)
            quadToRelative(1.25f, 2.525f, 3.6125f, 4.0125f)
            reflectiveQuadTo(12f, 17f)
            quadToRelative(2.825f, 0f, 5.1875f, -1.4875f)
            close()
          }
        }
        .build()
    return _Visibility!!
  }

private var _Visibility: ImageVector? = null
