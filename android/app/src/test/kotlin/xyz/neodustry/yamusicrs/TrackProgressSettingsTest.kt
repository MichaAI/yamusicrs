package xyz.neodustry.yamusicrs

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h740dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrackProgressSettingsTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun showsAllPreviewsAndChangesTheSelectedStyle() {
        var selected by mutableStateOf(TrackProgressStyle.Wave)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme {
                TrackProgressSettings(selected, { selected = it }, {})
            }
        }
        compose.mainClock.advanceTimeBy(64)
        for (style in TrackProgressStyle.entries) {
            compose.onNodeWithText(style.label).assertExists()
        }

        compose.onNodeWithText("Волна").assertIsSelected()
        val preview = compose.onNodeWithContentDescription("Образец «Фигуры»")
        preview.performTouchInput {
            swipe(Offset(width * 0.8f, center.y), Offset(width * 0.25f, center.y))
        }
        compose.mainClock.advanceTimeBy(64)
        assertPreviewPositions(0.25f)
        preview.performTouchInput { click(Offset(width * 0.6f, center.y)) }
        compose.mainClock.advanceTimeBy(64)
        assertPreviewPositions(0.6f)
        compose.onNodeWithText("Волна").assertIsSelected()

        compose.onNodeWithText("UwUwUwUwU").performClick()
        compose.mainClock.advanceTimeBy(64)
        compose.onNodeWithText("UwUwUwUwU").assertIsSelected()
        compose.onNodeWithText("Волна").assertIsNotSelected()
    }

    private fun assertPreviewPositions(expected: Float) {
        for (style in TrackProgressStyle.entries) {
            val preview = compose.onNodeWithContentDescription("Образец «${style.label}»")
            val progress = preview.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
            assertEquals(style.label, expected, progress.current, 0.05f)
        }
    }
}
