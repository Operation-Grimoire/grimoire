package io.grimoire.ui.icon

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** Material Symbols Outlined, smartphone, 24 dp. */
public val AppIcons.Smartphone: ImageVector get() = smartphone

private val smartphone by lazy {
    ImageVector.Builder("smartphone", 24.dp, 24.dp, 960f, 960f).apply {
        addPath(
            pathData = addPathNodes(
                "M280 920q-33 0-56.5-23.5T200 840V120q0-33 23.5-56.5T280 40h400q33 0 56.5 23.5T760 120" +
                    "v124q18 7 29 22t11 34v80q0 19-11 34t-29 22v404q0 33-23.5 56.5T680 920H280Z" +
                    "M280 840h400V120H280v720ZM508.5 228.5Q520 217 520 200t-11.5-28.5Q497 160 480 160" +
                    "t-28.5 11.5Q440 183 440 200t11.5 28.5Q463 240 480 240t28.5-11.5Z",
            ),
            fill = SolidColor(Color.Black),
        )
    }.build()
}
