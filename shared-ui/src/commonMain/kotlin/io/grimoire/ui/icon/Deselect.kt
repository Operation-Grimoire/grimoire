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
public val AppIcons.Deselect: ImageVector
  get() {
    if (_Deselect != null) {
      return _Deselect!!
    }
    _Deselect =
      ImageVector.Builder(
          name = "deselect",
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
            moveTo(19.775f, 22.6f)
            lineTo(14.175f, 17f)
            lineTo(7f, 17f)
            lineTo(7f, 9.825f)
            lineTo(1.4f, 4.225f)
            lineTo(2.8f, 2.8f)
            lineTo(21.2f, 21.2f)
            lineTo(19.775f, 22.6f)
            close()
            moveTo(9f, 15f)
            lineTo(12.175f, 15f)
            lineTo(9f, 11.825f)
            lineTo(9f, 15f)
            close()
            moveTo(17f, 14.175f)
            lineTo(15f, 12.175f)
            lineTo(15f, 9f)
            lineTo(11.825f, 9f)
            lineTo(9.825f, 7f)
            lineTo(17f, 7f)
            lineTo(17f, 14.175f)
            close()
            moveTo(5f, 19f)
            lineTo(5f, 21f)
            quadTo(4.175f, 21f, 3.587f, 20.413f)
            quadTo(3f, 19.825f, 3f, 19f)
            lineTo(5f, 19f)
            close()
            moveTo(3f, 17f)
            lineTo(3f, 15f)
            lineTo(5f, 15f)
            lineTo(5f, 17f)
            lineTo(3f, 17f)
            close()
            moveTo(3f, 13f)
            lineTo(3f, 11f)
            lineTo(5f, 11f)
            lineTo(5f, 13f)
            lineTo(3f, 13f)
            close()
            moveTo(3f, 9f)
            lineTo(3f, 7f)
            lineTo(5f, 7f)
            lineTo(5f, 9f)
            lineTo(3f, 9f)
            close()
            moveTo(7f, 21f)
            lineTo(7f, 19f)
            lineTo(9f, 19f)
            lineTo(9f, 21f)
            lineTo(7f, 21f)
            close()
            moveTo(7f, 5f)
            lineTo(7f, 3f)
            lineTo(9f, 3f)
            lineTo(9f, 5f)
            lineTo(7f, 5f)
            close()
            moveTo(11f, 21f)
            lineTo(11f, 19f)
            lineTo(13f, 19f)
            lineTo(13f, 21f)
            lineTo(11f, 21f)
            close()
            moveTo(11f, 5f)
            lineTo(11f, 3f)
            lineTo(13f, 3f)
            lineTo(13f, 5f)
            lineTo(11f, 5f)
            close()
            moveTo(15f, 21f)
            lineTo(15f, 19f)
            lineTo(17f, 19f)
            lineTo(17f, 21f)
            lineTo(15f, 21f)
            close()
            moveTo(15f, 5f)
            lineTo(15f, 3f)
            lineTo(17f, 3f)
            lineTo(17f, 5f)
            lineTo(15f, 5f)
            close()
            moveTo(19f, 17f)
            lineTo(19f, 15f)
            lineTo(21f, 15f)
            lineTo(21f, 17f)
            lineTo(19f, 17f)
            close()
            moveTo(19f, 13f)
            lineTo(19f, 11f)
            lineTo(21f, 11f)
            lineTo(21f, 13f)
            lineTo(19f, 13f)
            close()
            moveTo(19f, 9f)
            lineTo(19f, 7f)
            lineTo(21f, 7f)
            lineTo(21f, 9f)
            lineTo(19f, 9f)
            close()
            moveTo(19f, 5f)
            lineTo(19f, 3f)
            quadTo(19.825f, 3f, 20.413f, 3.587f)
            quadTo(21f, 4.175f, 21f, 5f)
            lineTo(19f, 5f)
            close()
          }
        }
        .build()
    return _Deselect!!
  }

private var _Deselect: ImageVector? = null
