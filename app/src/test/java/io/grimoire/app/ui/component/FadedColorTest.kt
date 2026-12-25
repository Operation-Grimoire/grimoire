package io.grimoire.app.ui.component

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import io.grimoire.ui.theme.ColorTheme
import io.grimoire.ui.theme.scheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FadedColorTest {
    @Test
    fun `read rows are fainter but readable in every theme, also when selected`() {
        for (theme in ColorTheme.entries) for (dark in listOf(true, false)) {
            val colors = theme.scheme(dark)
            val backgrounds = listOf(colors.surface, colors.primary.copy(alpha = 0.12f).compositeOver(colors.surface))
            val faded = fadedColor(colors.onSurface, backgrounds)
            for (background in backgrounds) {
                val seen = contrast(faded.compositeOver(background), background)
                assertTrue("$theme dark=$dark: $seen", seen >= READABLE_CONTRAST)
            }
            assertTrue("$theme dark=$dark does not fade: ${faded.alpha}", faded.alpha <= 0.8f)
        }
    }

    @Test
    fun `a text that is barely readable is left alone`() {
        val grey = Color(0xFF767676)
        assertEquals(grey, fadedColor(grey, listOf(Color.White)))
    }
}
