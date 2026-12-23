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
public val AppIcons.FormatAlignLeft: ImageVector
  get() {
    if (_FormatAlignLeft != null) {
      return _FormatAlignLeft!!
    }
    _FormatAlignLeft =
      ImageVector.Builder(
          name = "format_align_left",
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
            moveTo(3f, 21f)
            lineTo(3f, 19f)
            lineTo(21f, 19f)
            lineTo(21f, 21f)
            lineTo(3f, 21f)
            close()
            moveTo(3f, 17f)
            lineTo(3f, 15f)
            lineTo(15f, 15f)
            lineTo(15f, 17f)
            lineTo(3f, 17f)
            close()
            moveTo(3f, 13f)
            lineTo(3f, 11f)
            lineTo(21f, 11f)
            lineTo(21f, 13f)
            lineTo(3f, 13f)
            close()
            moveTo(3f, 9f)
            lineTo(3f, 7f)
            lineTo(15f, 7f)
            lineTo(15f, 9f)
            lineTo(3f, 9f)
            close()
            moveTo(3f, 5f)
            lineTo(3f, 3f)
            lineTo(21f, 3f)
            lineTo(21f, 5f)
            lineTo(3f, 5f)
            close()
          }
        }
        .build()
    return _FormatAlignLeft!!
  }

private var _FormatAlignLeft: ImageVector? = null
