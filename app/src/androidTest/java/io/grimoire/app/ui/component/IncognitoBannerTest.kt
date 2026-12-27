package io.grimoire.app.ui.component

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IncognitoBannerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun bannerPaintsItsTouchTargetRightUpToTheStatusBar() {
        compose.setContent {
            MaterialTheme {
                Box(Modifier.testTag("strip").background(Color.Red)) {
                    IncognitoBanner(onClick = {})
                }
            }
        }
        val strip = compose.onNodeWithTag("strip").captureToImage().toPixelMap()
        val middle = strip[1, strip.height / 2]
        assertNotEquals(Color.Red, middle)
        assertEquals(middle, strip[1, 1])
        assertEquals(middle, strip[1, strip.height - 2])
    }
}
