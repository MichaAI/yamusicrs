@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package xyz.neodustry.yamusicrs

import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale as drawScale

import android.graphics.Bitmap
import android.graphics.RuntimeShader
import android.os.Build
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.toPath
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.graphics.shapes.Morph
import kotlin.random.Random
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import uniffi.yamusic_android.PlayerState

/** Глифы перебора — те же, что в TUI. */
private const val GLYPHS = "░▒/\\<>=+*#%_~:·¦"

/**
 * Эффект TUI «перебор символов»: при смене текста буквы проявляются слева направо
 * (с небольшим разбросом на символ) за 650 мс, до этого на их месте мелькают глифы.
 */
@Composable
fun ScrambleText(
    text: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
) {
    var shown by remember { mutableStateOf(text) }
    var scrambling by remember { mutableStateOf(false) }
    LaunchedEffect(text) {
        val jitter = FloatArray(text.length) { Random.nextFloat() }
        val start = withFrameNanos { it }
        scrambling = true
        while (true) {
            val now = withFrameNanos { it }
            val t = (now - start) / 650e6f
            if (t >= 1f) break
            val tick = ((now - start) / 50_000_000L).toInt()
            shown = buildString {
                text.forEachIndexed { i, ch ->
                    val reveal = i.toFloat() / text.length.coerceAtLeast(1) * 0.65f + jitter[i] * 0.35f
                    append(if (ch.isWhitespace() || t >= reveal) ch else GLYPHS[(i * 31 + tick * 7919).mod(GLYPHS.length)])
                }
            }
        }
        shown = text
        scrambling = false
    }
    Text(
        shown,
        modifier = modifier,
        style = style,
        color = if (scrambling) color.copy(alpha = 0.85f) else color,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * Главная кнопка: на паузе — скруглённый квадрат, играет — «печенье» MD3E, медленно
 * вращается; переход между формами — морфинг. При нажатии чуть сжимается.
 */
@Composable
fun PlayButton(playing: Boolean, size: Dp, onClick: () -> Unit, modifier: Modifier = Modifier, halo: Boolean = false) {
    val morph = remember { Morph(MaterialShapes.Square, MaterialShapes.Cookie9Sided) }
    val progress by animateFloatAsState(
        if (playing) 1f else 0f,
        MaterialTheme.motionScheme.defaultSpatialSpec(),
        label = "morph",
    )
    val spin = remember { Animatable(0f) }
    LaunchedEffect(playing) {
        if (playing) {
            while (true) spin.animateTo(spin.value + 360f, tween(14_000, easing = LinearEasing))
        }
    }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        if (pressed) 0.88f else 1f,
        MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "press",
    )
    val color = MaterialTheme.colorScheme.primary
    val ring = MaterialTheme.colorScheme.background
    // Контур формы зависит только от шага морфинга и размера, а вращается кнопка, пока играет,
    // постоянно: без кеша каждый кадр строились два новых Path (и ещё два — у ореола).
    val shape = remember { MorphPath(morph) }
    Box(
        modifier
            .size(size)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clickable(interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .fillMaxSize()
                // Вращение — только при отрисовке, не слоем: поворот слоя Compose считает сдвигом
                // узла и каждый кадр шлёт событие службам специальных возможностей (KDE Connect и т.п.),
                // а те перечитывают всё дерево — сотня процентов CPU, пока играет.
                .drawBehind {
                  rotate(spin.value * progress) {
                    val w = this@drawBehind.size.width
                    val h = this@drawBehind.size.height
                    val path = shape.at(progress, w, h)
                    // halo — тёмный ореол той же формы: кнопка того же цвета, что блоб под ней,
                    // и без него сливается с пятнами.
                    if (halo) {
                        val k = 1.22f
                        drawScale(k, k) { drawPath(path, ring.copy(alpha = 0.55f)) }
                    }
                    drawPath(path, color)
                  }
                },
        )
        Icon(
            if (playing) Ic.Pause else Ic.Play,
            contentDescription = if (playing) "Пауза" else "Играть",
            tint = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.size(size * 0.42f),
        )
    }
}

/** Контур морфа под размер кнопки: пересчитывается, только когда изменился шаг или размер. */
private class MorphPath(private val morph: Morph) {
    private var path: androidx.compose.ui.graphics.Path? = null
    private var key = Triple(-1f, 0f, 0f)

    fun at(progress: Float, w: Float, h: Float): androidx.compose.ui.graphics.Path {
        val k = Triple(progress, w, h)
        path?.takeIf { key == k }?.let { return it }
        return morph.toPath(progress).also {
            it.transform(Matrix().apply { scale(w, h) })
            path = it
            key = k
        }
    }
}

/** Круглая кнопка-иконка, при нажатии форма «сжимается» в скруглённый квадрат (MD3E). */
@Composable
fun ShapeIconButton(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 56.dp,
    container: Color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.7f),
    tint: Color = MaterialTheme.colorScheme.onSurface,
    /** Смена значения подбрасывает иконку пружинкой (лайк и т.п.). */
    pop: Any? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val popScale = remember { Animatable(1f) }
    var seen by remember { mutableStateOf(pop) }
    LaunchedEffect(pop) {
        if (pop != seen) {
            seen = pop
            popScale.snapTo(0.5f)
            popScale.animateTo(1f, androidx.compose.animation.core.spring(dampingRatio = 0.3f, stiffness = 380f))
        }
    }
    val tintNow by androidx.compose.animation.animateColorAsState(tint, label = "tint")
    val pressed by interaction.collectIsPressedAsState()
    val corner by animateFloatAsState(
        if (pressed) 30f else 50f,
        MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "corner",
    )
    Box(
        modifier
            .size(size)
            .clip(RoundedCornerShape(corner.toInt()))
            .background(container)
            .clickable(interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, description, tint = tintNow, modifier = Modifier.size(size * 0.45f).graphicsLayer {
            scaleX = popScale.value; scaleY = popScale.value
        })
    }
}

/** «Эквалайзер» у играющего трека: три столбика, на паузе замирают. */
@Composable
fun EqBars(playing: Boolean, color: Color, modifier: Modifier = Modifier) {
    val t = rememberInfiniteTransition(label = "eq")
    val bars = listOf(0, 1, 2).map { i ->
        t.animateFloat(
            0.25f,
            1f,
            infiniteRepeatable(tween(420 + i * 130, easing = LinearEasing), RepeatMode.Reverse),
            label = "bar$i",
        )
    }
    // Высоты читаются только при отрисовке. Раньше каждая шла через fillMaxHeight(b.value) — это
    // чтение анимации в композиции: строка играющего трека перекомпоновывалась и перемерялась
    // на каждом кадре, пока её видно.
    Box(
        modifier.size(18.dp).drawBehind {
            val w = 4.dp.toPx()
            val gap = (size.width - 3 * w) / 2
            bars.forEachIndexed { i, b ->
                val h = size.height * if (playing) b.value else 0.3f
                drawRoundRect(color, Offset(i * (w + gap), size.height - h), Size(w, h), CornerRadius(w / 2))
            }
        },
    )
}

/**
 * Позиция трека между редкими (4 раза в секунду) обновлениями ядра. Читать [pos] только
 * при отрисовке или в `derivedStateOf`: тогда каждый кадр перерисовывается лишь то, что её
 * рисует, без перекомпоновки экрана.
 */
class PlayClock internal constructor(raw: Long, running: Boolean, limit: Long, now: Long) {
    private data class Anchor(val raw: Long, val at: Long, val running: Boolean, val limit: Long, val floor: Long) {
        fun position(now: Long): Long {
            val elapsed = if (running) ((now - at) / 1_000_000).coerceIn(0, 350) else 0L
            return (raw + elapsed).coerceAtLeast(floor).coerceAtMost(limit)
        }
    }

    internal data class Pending(val target: Long, val at: Long)

    internal val frame = mutableLongStateOf(now)
    private var anchor by mutableStateOf(Anchor(raw, now, running, limit, raw))
    internal var pending by mutableStateOf<Pending?>(null)
        private set

    internal fun sync(raw: Long, running: Boolean, limit: Long, now: Long) {
        val previous = anchor
        if (previous.raw == raw && previous.running == running && previous.limit == limit) return
        val shown = previous.position(frame.longValue)
        val floor = if (pending == null && running && previous.running && raw >= previous.raw && shown - raw in 1L..250L) {
            shown
        } else raw
        anchor = Anchor(raw, now, running, limit, floor)
        pending?.let { seek ->
            if (previous.raw != raw && raw - seek.target in -100L..400L) pending = null
        }
    }

    internal fun holdSeek(target: Long, now: Long) {
        pending = Pending(target, now)
    }

    internal fun expireSeek(seek: Pending) {
        if (pending == seek) pending = null
    }

    fun pos(): Long = pending?.target ?: anchor.position(frame.longValue)
}

@Composable
fun rememberPlayClock(s: PlayerState): PlayClock {
    val output = s.lanOutput?.id
    val remoteIndex = s.queuePos.takeIf { output != null }
    val raw = s.positionMs.toLong()
    val running = !s.paused && !s.loading && s.track != null
    val limit = s.track?.durationMs?.toLong()?.takeIf { it > 0 } ?: Long.MAX_VALUE
    val c = remember(s.track?.id, s.playbackToken, s.loading, output, remoteIndex) {
        PlayClock(raw, running, limit, System.nanoTime())
    }
    SideEffect { c.sync(raw, running, limit, System.nanoTime()) }
    LaunchedEffect(c, running) {
        while (running) withFrameNanos { c.frame.longValue = it }
    }
    LaunchedEffect(c) {
        snapshotFlow { c.pending }.collectLatest { seek ->
            if (seek != null) {
                delay(2500)
                c.expireSeek(seek)
            }
        }
    }
    return c
}

internal enum class TrackProgressStyle(val label: String) {
    Straight("Прямая"),
    Wave("Волна"),
    Shapes("Фигуры"),
    Uwu("UwUwUwUwU"),
}

/** Активная дорожка с общей толщиной штриха и градиентом в OkLab. */
internal const val TRACK_PROGRESS_AGSL = """
uniform float2 size;
uniform float amp;
uniform float wavelength;
uniform float turn;
uniform float pattern;
uniform float thick;
uniform half4 c0;
uniform half4 c1;

const float TAU = 6.28318530718;

float3 toLinear(float3 c) { return mix(c / 12.92, pow((c + 0.055) / 1.055, float3(2.4)), step(0.04045, c)); }
float3 toSrgb(float3 c) {
    c = clamp(c, 0.0, 1.0);
    return mix(c * 12.92, 1.055 * pow(c, float3(1.0 / 2.4)) - 0.055, step(0.0031308, c));
}
float3 oklab(float3 c) {
    float3 l = toLinear(c);
    float3 lms = pow(max(float3(dot(l, float3(0.4122214708, 0.5363325363, 0.0514459929)),
                                dot(l, float3(0.2119034982, 0.6806995451, 0.1073969566)),
                                dot(l, float3(0.0883024619, 0.2817188376, 0.6299787005))), 0.0), float3(1.0 / 3.0));
    return float3(dot(lms, float3(0.2104542553, 0.7936177850, -0.0040720468)),
                  dot(lms, float3(1.9779984951, -2.4285922050, 0.4505937099)),
                  dot(lms, float3(0.0259040371, 0.7827717662, -0.8086757660)));
}
float3 fromOklab(float3 c) {
    float3 lms = float3(dot(c, float3(1.0, 0.3963377774, 0.2158037573)),
                        dot(c, float3(1.0, -0.1055613458, -0.0638541728)),
                        dot(c, float3(1.0, -0.0894841775, -1.2914855480)));
    lms = lms * lms * lms;
    return toSrgb(float3(dot(lms, float3(4.0767416621, -3.3077115913, 0.2309699292)),
                         dot(lms, float3(-1.2684380046, 2.6097574011, -0.3413193965)),
                         dot(lms, float3(-0.0041960863, -0.7034186147, 1.7076147010))));
}
float wave(float x) { return size.y * 0.5 + amp * sin(TAU * (x / wavelength - turn * 16.0)); }
float slopeAt(float x) { return amp * TAU / wavelength * cos(TAU * (x / wavelength - turn * 16.0)); }

float waveDistance(float2 p, float x0, float x1) {
    float2 e0 = float2(x0, wave(x0));
    float2 e1 = float2(x1, wave(x1));
    float2 t0 = normalize(float2(1.0, slopeAt(x0)));
    float2 t1 = normalize(float2(1.0, slopeAt(x1)));
    if (dot(p - e0, t0) < 0.0) {
        return distance(p, e0);
    }
    if (dot(p - e1, t1) > 0.0) {
        return distance(p, e1);
    }
    float x = clamp(p.x, x0, x1);
    float slope = slopeAt(x);
    return abs(p.y - wave(x)) / sqrt(1.0 + slope * slope);
}

float segmentDistanceSquared(float2 p, float2 a, float2 b) {
    float2 edge = b - a;
    float2 delta = p - a;
    float2 nearest = delta - edge * clamp(dot(delta, edge) / max(dot(edge, edge), 0.00001), 0.0, 1.0);
    return dot(nearest, nearest);
}

float shapeDistance(float2 p, float index, float2 spin) {
    float kind = mod(index, 4.0);
    if (kind < 1.0) {
        return length(p) - thick * 1.7;
    }
    float2 local = float2(dot(p, spin), dot(p, float2(-spin.y, spin.x)));
    if (kind < 2.0) {
        float2 edge = abs(local) - thick * 1.33;
        return length(max(edge, 0.0)) + min(max(edge.x, edge.y), 0.0);
    }
    if (kind < 3.0) {
        // Отражение в первый квадрант сводит две диагонали к одному отрезку.
        return sqrt(segmentDistanceSquared(abs(local), float2(0.0), float2(thick * 1.17)));
    }
    float2 upper = float2(local.x, abs(local.y));
    float2 corner = thick * float2(-0.88, 1.5242);
    float d = sqrt(min(
        segmentDistanceSquared(upper, float2(corner.x, 0.0), corner),
        segmentDistanceSquared(upper, corner, float2(thick * 1.76, 0.0))
    ));
    float edge = max(-local.x, 0.5 * local.x + 0.8660254 * upper.y);
    return edge <= thick * 0.88 ? -d : d;
}

float coverShape(float distance, float behind) {
    float radius = thick * 0.5;
    float stroke = clamp(radius - abs(distance) + 0.5, 0.0, 1.0);
    float mask = clamp(radius - distance + 0.5, 0.0, 1.0);
    return stroke + (1.0 - mask) * behind;
}

float shapesCoverage(float2 p) {
    // Центры стоят на месте. Граница прогресса открывает готовые фигуры по мере движения.
    float pitch = thick * 3.1;
    float fromFirst = p.x - (thick * 2.2 + 0.5);
    float index = max(0.0, floor(fromFirst / pitch + 0.5));
    float2 local = float2(fromFirst - index * pitch, p.y - size.y * 0.5);
    float angle = TAU * turn;
    float2 spin = float2(cos(angle), sin(angle));
    // У каждой фигуры контур вырезает из следующей свой силуэт.
    float right = shapeDistance(local - float2(pitch, 0.0), index + 1.0, spin);
    float coverage = coverShape(shapeDistance(local, index, spin), coverShape(right, 0.0));
    if (index > 0.0) {
        coverage = coverShape(shapeDistance(local + float2(pitch, 0.0), index - 1.0, spin), coverage);
    }
    return coverage;
}

float uwuDistance(float2 p) {
    float pitch = thick * 3.35;
    float fromFirst = p.x - (thick * 1.51 + 0.5);
    float index = max(0.0, floor(fromFirst / pitch + 0.5));
    float2 local = float2(abs(fromFirst - index * pitch), p.y - size.y * 0.5);
    if (mod(index, 2.0) < 1.0) {
        float radius = thick * 0.95;
        if (local.y >= 0.0) return abs(length(local) - radius);
        return sqrt(segmentDistanceSquared(local, float2(radius, -thick * 1.45), float2(radius, 0.0)));
    }
    float2 valley = thick * float2(0.52, 0.76);
    return sqrt(min(
        segmentDistanceSquared(local, float2(0.0, -thick * 0.30), valley),
        segmentDistanceSquared(local, valley, thick * float2(1.03, -0.58))
    ));
}

half4 main(float2 p) {
    float r = thick * 0.5;
    float x0 = r + 0.5;
    float x1 = max(x0, size.x - r - 0.5);
    float a;
    if (pattern > 1.5) {
        a = clamp(r - uwuDistance(p) + 0.5, 0.0, 1.0);
    } else if (pattern > 0.5) {
        a = shapesCoverage(p);
    } else {
        a = clamp(r - waveDistance(p, x0, x1) + 0.5, 0.0, 1.0);
    }
    float t = clamp((p.x - x0) / max(x1 - x0, 1.0), 0.0, 1.0);
    float3 c = fromOklab(mix(oklab(float3(c0.rgb)), oklab(float3(c1.rgb)), t));
    return half4(half3(c * a), half(a));
}
"""

/**
 * Стили применяются к активной дорожке. Анимация меняет только параметры шейдера.
 */
@Composable
internal fun TrackSeek(
    clock: PlayClock,
    durationMs: Long,
    playing: Boolean,
    canSeek: Boolean,
    style: TrackProgressStyle,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val dur = durationMs.coerceAtLeast(1)
    var drag by remember(clock, dur) { mutableStateOf<Float?>(null) }
    val dragging by remember(clock, dur) { derivedStateOf { drag != null } }
    val gesture = if (canSeek && durationMs > 0) Modifier.pointerInput(clock, dur) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val width = size.width.coerceAtLeast(1)
            down.consume()
            drag = (down.position.x / width).coerceIn(0f, 1f)
            try {
                while (true) {
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    if (change.isConsumed) break
                    val fraction = (change.position.x / width).coerceIn(0f, 1f)
                    change.consume()
                    drag = fraction
                    if (!change.pressed) {
                        val target = (fraction * dur).toLong().coerceAtMost((dur - 500).coerceAtLeast(0))
                        clock.holdSeek(target, System.nanoTime())
                        onSeek(target)
                        break
                    }
                }
            } finally {
                drag = null
            }
        }
    } else Modifier
    Column(modifier) {
        TrackProgress(
            style = style,
            fraction = { drag ?: clock.pos().toFloat() / dur },
            playing = playing,
            pressed = dragging,
            modifier = gesture,
        )
        Row(Modifier.fillMaxWidth()) {
            val shown by remember(clock, dur) { derivedStateOf { (drag?.let { (it * dur).toLong() } ?: clock.pos()) / 1000 } }
            Text(time(shown * 1000), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.weight(1f))
            Text(time(durationMs), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun TrackProgress(
    style: TrackProgressStyle,
    fraction: () -> Float,
    playing: Boolean,
    modifier: Modifier = Modifier,
    pressed: Boolean = false,
) {
    val amp = remember { Animatable(0f) }
    val shader = remember { if (Build.VERSION.SDK_INT >= 33) RuntimeShader(TRACK_PROGRESS_AGSL) else null }
    val brush = remember(shader) { shader?.let { ShaderBrush(it) } }
    val moving = shader != null && playing && !pressed
    val wave = style == TrackProgressStyle.Wave
    val shapes = style == TrackProgressStyle.Shapes
    val pattern = when (style) {
        TrackProgressStyle.Shapes -> 1f
        TrackProgressStyle.Uwu -> 2f
        else -> 0f
    }
    LaunchedEffect(moving, wave) {
        if (wave) amp.animateTo(if (moving) 1f else 0f, tween(500)) else amp.snapTo(0f)
    }
    val turn = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(moving, wave, shapes) {
        var last = 0L
        while ((wave && amp.value > 0f) || (moving && (wave || shapes))) {
            withFrameNanos { now ->
                if (last != 0L) turn.floatValue = (turn.floatValue + (now - last) / 16e9f) % 1f
                last = now
            }
        }
    }
    val c0 = MaterialTheme.colorScheme.primary
    val c1 = MaterialTheme.colorScheme.secondary
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f)
    val density = LocalDensity.current
    val (trackH, gap, waveAmp, wavelength) = with(density) { listOf(5.dp.toPx(), 6.dp.toPx(), 3.dp.toPx(), 36.dp.toPx()) }
    Box(
        Modifier
            .fillMaxWidth()
            .height(32.dp)
            .then(modifier)
            .drawBehind {
                val frac = fraction().coerceIn(0f, 1f)
                val cy = size.height / 2f
                val cx = frac * size.width
                val handleW = minOf(size.width, if (pressed) 2.dp.toPx() else 4.dp.toPx())
                // Неактивная дорожка и стоп в конце
                val inactiveStart = (cx + gap).coerceAtMost(size.width)
                if (inactiveStart < size.width) {
                    drawRoundRect(
                        track,
                        topLeft = Offset(inactiveStart, cy - trackH / 2),
                        size = Size(size.width - inactiveStart, trackH),
                        cornerRadius = CornerRadius(trackH / 2),
                    )
                }
                drawCircle(c1, radius = 2.dp.toPx(), center = Offset(size.width - 2.dp.toPx(), cy))
                val activeEnd = (cx - gap).coerceAtLeast(0f)
                if (activeEnd > (if (pattern > 0f) 0f else trackH)) {
                    if (shader != null && brush != null && Build.VERSION.SDK_INT >= 33) {
                        val h = if (pattern > 0f) size.height else 2 * waveAmp + trackH + 2
                        shader.setFloatUniform("size", activeEnd, h)
                        shader.setFloatUniform("amp", if (wave) waveAmp * amp.value else 0f)
                        shader.setFloatUniform("wavelength", wavelength)
                        shader.setFloatUniform("turn", if (wave || shapes) turn.floatValue else 0f)
                        shader.setFloatUniform("pattern", pattern)
                        shader.setFloatUniform("thick", trackH)
                        shader.setFloatUniform("c0", c0.red, c0.green, c0.blue, 1f)
                        shader.setFloatUniform("c1", c1.red, c1.green, c1.blue, 1f)
                        translate(0f, cy - h / 2) {
                            drawRect(brush, size = Size(activeEnd, h))
                        }
                    } else {
                        drawRoundRect(
                            Brush.horizontalGradient(listOf(c0, c1), endX = activeEnd),
                            topLeft = Offset(0f, cy - trackH / 2),
                            size = Size(activeEnd, trackH),
                            cornerRadius = CornerRadius(trackH / 2),
                        )
                    }
                }
                // Ручка
                drawRoundRect(
                    c1,
                    topLeft = Offset((cx - handleW / 2).coerceIn(0f, size.width - handleW), cy - 11.dp.toPx()),
                    size = Size(handleW, 22.dp.toPx()),
                    cornerRadius = CornerRadius(handleW / 2),
                )
            },
    )
}

/** Картинка по https; пока грузится — тонированная подложка. */
@Composable
fun Art(
    app: YaApp, url: String?, modifier: Modifier, corner: Dp = 12.dp, plain: Boolean = false, align: Alignment = Alignment.Center,
    /**
     * Картинка, которая уже на экране на этом месте (карточка, с которой прилетела обложка): пока
     * своя не загружена, остаётся она, а не серая подложка, а загрузившаяся заменяет её между кадрами
     * (картинки почти всегда те же): иначе при первом открытии страницы обложка мигала —
     * карточка → заглушка → проявление версии из сети.
     */
    fallbackUrl: String? = null,
) {
    val bmp by produceState<Bitmap?>(app.cached(url), url) { value = url?.let { app.cover(it) } }
    val img = remember(bmp) { bmp?.asImageBitmap() }
    val under = remember(url) { if (app.cached(url) == null) app.cached(fallbackUrl)?.asImageBitmap() else null }
    // plain — картинка как есть (иконки агентов волны с прозрачностью): без подложки и скругления.
    // Фото (непрозрачный угол) скругляем и в plain-режиме; иконки с прозрачностью — как есть.
    val photo = remember(bmp) { bmp?.let { (it.getPixel(0, 0) ushr 24) == 0xFF } ?: false }
    val box = when {
        !plain -> modifier.clip(RoundedCornerShape(corner)).background(MaterialTheme.colorScheme.surfaceContainerHighest)
        photo -> modifier.clip(RoundedCornerShape(22.dp))
        else -> modifier
    }
    // Из кеша — сразу и без слоя; пришла из сети — проявляется и чуть «оседает».
    // Есть что показать вместо неё (картинка карточки) — подмена между кадрами, без проявления и «оседания».
    val fade = remember(url) { if (app.cached(url) != null || under != null) null else Animatable(0f) }
    if (fade != null) LaunchedEffect(img) { if (img != null) fade.animateTo(1f, tween(320)) }
    Box(box) {
        // Пока своей нет — на её месте картинка карточки; своя пришла — заменяет в тот же кадр.
        if (img == null) under?.let { Image(it, null, alignment = align, contentScale = if (plain) ContentScale.Fit else ContentScale.Crop, filterQuality = FilterQuality.Medium, modifier = Modifier.fillMaxSize()) }
        img?.let {
            Image(
                it, null, alignment = align, contentScale = if (plain) ContentScale.Fit else ContentScale.Crop,
                filterQuality = FilterQuality.Medium,
                modifier = if (fade == null) Modifier.fillMaxSize() else Modifier.fillMaxSize().graphicsLayer {
                    val f = fade.value
                    fadeBlur(f, 16.dp)
                    scaleX = 1.08f - 0.08f * f; scaleY = scaleX
                },
            )
        }
    }
}

fun time(ms: Long): String {
    val s = ms / 1000
    return "%d:%02d".format(s / 60, s % 60)
}
