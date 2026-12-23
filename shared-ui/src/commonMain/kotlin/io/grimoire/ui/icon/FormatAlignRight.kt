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
public val AppIcons.FormatAlignRight: ImageVector
  get() {
    if (_FormatAlignRight != null) {
      return _FormatAlignRight!!
    }
    _FormatAlignRight =
      ImageVector.Builder(
          name = "format_align_right",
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
            moveTo(3f, 5f)
            lineTo(3f, 3f)
            lineTo(21f, 3f)
            lineTo(21f, 5f)
            lineTo(3f, 5f)
            close()
            moveTo(9f, 9f)
            lineTo(9f, 7f)
            lineTo(21f, 7f)
            lineTo(21f, 9f)
            lineTo(9f, 9f)
            close()
            moveTo(3f, 13f)
            lineTo(3f, 11f)
            lineTo(21f, 11f)
            lineTo(21f, 13f)
            lineTo(3f, 13f)
            close()
            moveTo(9f, 17f)
            lineTo(9f, 15f)
            lineTo(21f, 15f)
            lineTo(21f, 17f)
            lineTo(9f, 17f)
            close()
            moveTo(3f, 21f)
            lineTo(3f, 19f)
            lineTo(21f, 19f)
            lineTo(21f, 21f)
            lineTo(3f, 21f)
            close()
          }
        }
        .build()
    return _FormatAlignRight!!
  }

private var _FormatAlignRight: ImageVector? = null
