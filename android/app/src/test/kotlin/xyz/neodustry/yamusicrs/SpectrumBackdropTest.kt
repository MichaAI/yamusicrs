package xyz.neodustry.yamusicrs

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.yamusic_android.Core
import uniffi.yamusic_android.NoHandle

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SpectrumBackdropTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun showsBarsBeforePlayerBoundsAreAvailable() {
        val previous = Viz.core
        Viz.core = object : Core(NoHandle) {
            override fun spectrum() = listOf(1f)
        }
        try {
            compose.mainClock.autoAdvance = false
            compose.setContent {
                SpectrumBackdrop(
                    listOf(Color.White),
                    Modifier.size(100.dp).background(Color.Black).testTag("spectrum"),
                    backdrop = false,
                    peakRange = { null },
                )
            }
            compose.mainClock.advanceTimeBy(64)
            compose.waitForIdle()
            val drawing = compose.onNodeWithTag("spectrum").captureToImage().toPixelMap()
            assertTrue(drawing[drawing.width / 2, drawing.height / 2].red > 0.3f)
        } finally {
            Viz.core = previous
        }
    }
}
