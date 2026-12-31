package io.grimoire.app.testing

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Before
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

// Use the platform fonts and a plain app without Grimoire's startup work.
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = Application::class,
    qualifiers = "en-rUS-w360dp-h800dp-xhdpi",
    fontScale = 1f,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
abstract class AndroidJvmTest {
    protected val context get() = InstrumentationRegistry.getInstrumentation().targetContext
}

abstract class ScreenTest : AndroidJvmTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Before fun initializeSharedResources() {
        // Robolectric starts manifest providers lazily. Compose Multiplatform needs this one for strings.
        val authority = "${context.packageName}.resources.AndroidContextProvider"
        checkNotNull(context.contentResolver.acquireContentProviderClient(authority)).close()
    }
}
