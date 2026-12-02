package xyz.neodustry.yamusicrs

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RuntimeShader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrackProgressShaderTest {
    @Test
    fun allStylesRenderAndFiguresRetainTheSharedStrokeWidth() {
        val shader = RuntimeShader(TRACK_PROGRESS_AGSL)
        shader.setFloatUniform("wavelength", 36f)
        shader.setFloatUniform("thick", 5f)
        shader.setFloatUniform("c0", 1f, 1f, 1f, 1f)
        shader.setFloatUniform("c1", 1f, 1f, 1f, 1f)

        fun render(amp: Float, pattern: Float, turn: Float = 0f, width: Int = 290): Bitmap {
            shader.setFloatUniform("size", width.toFloat(), 32f)
            shader.setFloatUniform("amp", amp)
            shader.setFloatUniform("pattern", pattern)
            shader.setFloatUniform("turn", turn)
            val bitmap = Bitmap.createBitmap(width, 32, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            // Снимаем ограничение Android для растрового Canvas только в тесте Skia.
            ReflectionHelpers.callInstanceMethod<Unit>(
                canvas,
                "setHwFeaturesInSwModeEnabled",
                ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, true),
            )
            canvas.drawRect(0f, 0f, width.toFloat(), 32f, Paint().apply { setShader(shader) })
            return bitmap
        }

        fun verticalCoverage(bitmap: Bitmap, x: Int): Float =
            (0 until bitmap.height).sumOf { Color.alpha(bitmap.getPixel(x, it)) } / 255f

        val straight = render(amp = 0f, pattern = 0f)
        val wave = render(amp = 3f, pattern = 0f)
        val figures = render(amp = 0f, pattern = 1f)
        val uwu = render(amp = 0f, pattern = 2f)
        // Столбец x=11 пересекает два штриха первого круга, x=42 — центр крестика.
        assertEquals(5f, verticalCoverage(straight, 11), 0.05f)
        assertEquals(10f, verticalCoverage(figures, 11), 0.2f)
        assertEquals(0, Color.alpha(figures.getPixel(11, 16)))
        assertEquals(255, Color.alpha(figures.getPixel(42, 16)))
        assertEquals(7.07f, verticalCoverage(figures, 42), 0.2f)
        assertFalse(straight.sameAs(wave))
        assertEquals(0, Color.alpha(uwu.getPixel(8, 16)))
        assertEquals(255, Color.alpha(uwu.getPixel(8, 20)))
        assertFalse(figures.sameAs(render(amp = 0f, pattern = 1f, turn = 0.16f)))
        val overlapping = render(amp = 0f, pattern = 1f, turn = 0.125f)
        assertEquals(0, Color.alpha(overlapping.getPixel(16, 16)))

        val short = render(amp = 0f, pattern = 1f, width = 21)
        assertEquals(true, short.sameAs(Bitmap.createBitmap(figures, 0, 0, short.width, short.height)))
    }
}
