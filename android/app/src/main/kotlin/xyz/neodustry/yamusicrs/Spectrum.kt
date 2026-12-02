package xyz.neodustry.yamusicrs

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import uniffi.yamusic_android.Core

/** Что рисовать на фоне и откуда брать спектр; обновляется из настроек. */
object Viz {
    /** `blob`, `spectrum` или `both`. */
    var kind by androidx.compose.runtime.mutableStateOf("blob")
    val showsSpectrum: Boolean get() = kind == "spectrum" || kind == "both"
    var core: Core? = null
}

/**
 * Спектр вместо блоба: столбики растут от нижнего края, цвета — из палитры обложки.
 * Уровни читаются прямо из потока вывода; кадр перерисовывается только в фазе рисования.
 */
@Composable
fun SpectrumBackdrop(
    colors: List<Color>,
    modifier: Modifier = Modifier,
    backdrop: Boolean = true,
    showBars: Boolean = true,
    peakRange: (() -> ClosedFloatingPointRange<Float>?)? = null,
) {
    val levels = remember { mutableStateOf(emptyList<Float>()) }
    if (showBars) {
        LaunchedEffect(Unit) {
            while (true) {
                withFrameNanos { levels.value = Viz.core?.spectrum().orEmpty() }
            }
        }
    }
    val base = colors.firstOrNull() ?: Color(0xFF202020)
    val top = colors.getOrNull(1) ?: base
    val bottom = colors.getOrNull(2) ?: top
    var canvasBounds by remember { mutableStateOf(0f..0f) }
    val measure = if (peakRange != null) Modifier.onGloballyPositioned {
        canvasBounds = it.localToRoot(Offset.Zero).y..it.localToRoot(Offset(0f, it.size.height.toFloat())).y
    } else Modifier
    Canvas(modifier.then(measure)) {
        if (backdrop) drawRect(Brush.verticalGradient(listOf(base.copy(alpha = 0.35f), base.copy(alpha = 0.12f))))
        val bars = levels.value
        if (!showBars || bars.isEmpty()) return@Canvas
        val slot = size.width / bars.size
        val gap = minOf(6.dp.toPx(), slot * 0.38f)
        val w = slot - gap
        if (w <= 0f || size.height <= 0f) return@Canvas
        val range = peakRange?.invoke()?.let { peaks ->
            val rootHeight = canvasBounds.endInclusive - canvasBounds.start
            // Во время перехода границы могут появиться на разных кадрах.
            if (!rootHeight.isFinite() || rootHeight <= 0f) return@let null
            val scale = size.height / rootHeight
            val near = ((peaks.endInclusive - canvasBounds.start) * scale).coerceIn(0f, size.height)
            val cover = (peaks.start - canvasBounds.start) * scale
            val far = (if (cover < near - 24.dp.toPx()) cover else near - 72.dp.toPx()).coerceIn(0f, near)
            (size.height - near)..(size.height - far)
        }
        val maxH = size.height * 0.62f
        val minH = minOf(4.dp.toPx(), w, maxH)
        for ((i, level) in bars.withIndex()) {
            val height = if (range != null) {
                // Тихие полосы подрастают от края, основные пики двигаются в пределах заданной зоны.
                val threshold = 0.12f
                val reach = (level / threshold).coerceIn(0f, 1f)
                val peak = ((level - threshold) / (1f - threshold)).coerceIn(0f, 1f)
                range.start * reach + (range.endInclusive - range.start) * peak
            } else level * maxH
            val h = height.coerceAtLeast(minH)
            val radius = minOf(w, h) / 2f
            val x = gap / 2f + i * slot
            if (!backdrop && range == null) {
                // Мягкая тень поверх блоба: три слоя, шире и прозрачнее к краю.
                for ((grow, a) in listOf(3.dp.toPx() to 0.06f, 2.dp.toPx() to 0.08f, 1.dp.toPx() to 0.1f)) {
                    drawRoundRect(
                        Color.Black,
                        topLeft = Offset(x - grow, size.height - h - grow + 2.dp.toPx()),
                        size = Size(w + grow * 2, h + grow * 2),
                        cornerRadius = CornerRadius(radius + grow),
                        alpha = a,
                    )
                }
            }
            drawRoundRect(
                Brush.verticalGradient(
                    listOf(top, if (range != null) bottom.copy(alpha = 0.24f) else bottom),
                    startY = size.height - h,
                    endY = size.height,
                ),
                topLeft = Offset(x, size.height - h),
                size = Size(w, h),
                cornerRadius = CornerRadius(radius),
                alpha = 0.55f,
            )
        }
    }
}
