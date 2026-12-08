@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package xyz.neodustry.yamusicrs

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.animateDp
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.scaleOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawBehind
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.ui.layout.layout
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt
import uniffi.yamusic_android.AlbumItem
import uniffi.yamusic_android.ArtistItem
import uniffi.yamusic_android.Page
import uniffi.yamusic_android.PlaylistItem
import uniffi.yamusic_android.SettingsData
import uniffi.yamusic_android.Source
import uniffi.yamusic_android.TrackItem
import uniffi.yamusic_android.UpcomingItem

// ── навигация ────────────────────────────────────────────────────────────────

/** Открытая страница: id запроса в ядре и заголовок, пока она грузится. */
data class Route(
    val id: ULong,
    val title: String,
    /** Порядковый номер открытия: ключ перехода и его направление (id ядра у «полного списка» общий с родителем). */
    val seq: Int = 0,
    /** «Весь список» вкладки исполнителя: страница ядра — `id`, вкладка — `tab`. */
    val tab: Int = -1,
    /** Адрес для «Поделиться» (без параметров), если у страницы он есть. */
    val share: String? = null,
    /** Обложка нажатой карточки и вкладка, на которой она была: для полёта обратно. */
    val tap: Tap? = null,
    val origin: Int = -1,
)

private const val MUSIC_HOST = "https://music.yandex.ru"

/** Ссылка в том виде, как её отдаёт «Поделиться» официального клиента. */
fun shareLink(path: String): String =
    "$MUSIC_HOST$path?utm_medium=copy_link&ref_id=${java.util.UUID.randomUUID()}"

fun shareText(context: android.content.Context, path: String) {
    val send = android.content.Intent(android.content.Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(android.content.Intent.EXTRA_TEXT, shareLink(path))
    context.startActivity(android.content.Intent.createChooser(send, null).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
}

/** Где обложка карточки сейчас: рамка, область, в которую её пускает вьюпорт списка, и весь экран. */
class Probe(val rect: androidx.compose.ui.geometry.Rect, val clip: androidx.compose.ui.geometry.Rect, val screen: androidx.compose.ui.geometry.Rect)

private fun probeOf(c: androidx.compose.ui.layout.LayoutCoordinates): Probe {
    val r = c.boundsInRoot()
    // boundsInWindow обрезана родителями (вьюпортом списка): где она меньше boundsInRoot,
    // там карточка срезана — это и есть край области, по которой режем полёт.
    val w = c.boundsInWindow()
    val root = c.findRootCoordinates().size
    val screen = androidx.compose.ui.geometry.Rect(0f, 0f, root.width.toFloat(), root.height.toFloat())
    val clip = androidx.compose.ui.geometry.Rect(
        if (w.left > r.left + 1f) w.left else screen.left,
        if (w.top > r.top + 1f) w.top else screen.top,
        if (w.right < r.right - 1f) w.right else screen.right,
        if (w.bottom < r.bottom - 1f) w.bottom else screen.bottom,
    )
    return Probe(r, clip, screen)
}

/** Что стоит на месте улетевшей обложки. */
private val COVER_EGGS = listOf("🛸", "🚀", "👻", "🦆", "🐙", "🍩", "🪁", "🐌")

/**
 * Запоминает рамку обложки карточки; `tap()` перед переходом отдаёт её навигации, и страница
 * принимает обложку на своё место. Пока обложка улетела (на странице или в полёте), на её месте
 * заглушка с пасхалкой; обложка возвращается ровно на неё.
 */
@Composable
fun rememberCoverTap(url: String?): Pair<Modifier, () -> Unit> {
    val nav = LocalNav.current
    // Рамку считаем только по нажатию: при прокрутке колбэк лишь запоминает координаты.
    val box = remember { arrayOfNulls<androidx.compose.ui.layout.LayoutCoordinates>(1) }
    val card = remember { Any() }
    val away = nav.stack.lastOrNull()?.tap?.card === card || nav.flyBack?.tap?.card === card
    // Обложка прилетела обратно ровно на карточку, и оверлей убирается в этот же кадр: карточка
    // должна показать её сразу. Иначе `gone` плавно ехал бы 1→0 и на месте обложки на 180 мс
    // оставалась заглушка с эмодзи — после посадки мигало. Новый animateFloatAsState стартует
    // сразу со значения цели (0), поэтому на каждую посадку (ключ — сама посадка) он создаётся заново.
    val goneState = androidx.compose.runtime.key(nav.landed?.takeIf { it.tap.card === card }) {
        animateFloatAsState(if (away) 1f else 0f, tween(180), label = "coverAway")
    }
    val gone by goneState
    val measurer = androidx.compose.ui.text.rememberTextMeasurer()
    val egg = remember(card) { COVER_EGGS[(System.identityHashCode(card) and 0x7fffffff) % COVER_EGGS.size] }
    val holder = MaterialTheme.colorScheme.surfaceContainerHighest
    val mod = Modifier
        .onGloballyPositioned { box[0] = it }
        .drawBehind {
            if (gone > 0f) {
                drawRoundRect(holder, cornerRadius = androidx.compose.ui.geometry.CornerRadius(20.dp.toPx()), alpha = gone)
                val t = measurer.measure(egg, androidx.compose.ui.text.TextStyle(fontSize = (size.minDimension * 0.32f).toSp()))
                drawText(
                    t,
                    topLeft = androidx.compose.ui.geometry.Offset((size.width - t.size.width) / 2f, (size.height - t.size.height) / 2f),
                    alpha = gone,
                )
            }
        }
        .graphicsLayer { alpha = 1f - gone }
    val measure: () -> Probe? = { box[0]?.takeIf { it.isAttached }?.let(::probeOf) }
    val tap = {
        if (url != null) measure()?.let { nav.tapped = Tap(it.rect, url, 20.dp, it.clip, it.screen, card, measure) }
        Unit
    }
    return mod to tap
}

@Composable
internal fun DownloadProgress(
    have: Int, total: Int, failed: Int = 0, title: String? = null, compact: Boolean = false,
) {
    val f by animateFloatAsState(
        (have.toFloat() / total.coerceAtLeast(1)).coerceIn(0f, 1f),
        MaterialTheme.motionScheme.defaultSpatialSpec(), label = "have",
    )
    Column(
        Modifier.fillMaxWidth(if (compact) 1f else 0.7f),
        horizontalAlignment = if (compact) Alignment.Start else Alignment.CenterHorizontally,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Ic.Download, null, Modifier.size(if (compact) 14.dp else 16.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(6.dp))
            Text(
                title ?: if (have == total) "Скачан целиком" else "Скачано $have из $total",
                style = if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(if (compact) 4.dp else 6.dp))
        Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest)) {
            Box(Modifier.fillMaxWidth(f).fillMaxHeight().background(MaterialTheme.colorScheme.primary))
        }
        if (failed > 0) {
            Spacer(Modifier.height(4.dp))
            Text("Часть треков не скачалась", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error)
        }
    }
}

/** Откуда летит обложка: рамка в окне, адрес картинки, скругление. */
data class Tap(
    val from: androidx.compose.ui.geometry.Rect,
    val url: String,
    val corner: Dp,
    /**
     * Куда карточку пускает вьюпорт списка (в корневых координатах): края, где она обрезана
     * шапкой или низом, и весь экран с остальных сторон. Оверлей полёта режется по этой области,
     * так что обложка уходит под шапку так же, как сама карточка.
     */
    val clip: androidx.compose.ui.geometry.Rect = androidx.compose.ui.geometry.Rect(0f, 0f, 1e5f, 1e5f),
    val screen: androidx.compose.ui.geometry.Rect = clip,
    /** Какая именно карточка: на её месте стоит заглушка, пока обложка улетела. */
    val card: Any? = null,
    /** Живые координаты карточки: цель полёта берётся у неё каждый кадр, а не из снимка при нажатии. */
    val now: () -> Probe? = { null },
)

/** Полёт обложки на страницу `routeId`. */
data class Fly(val routeId: ULong, val tap: Tap)

/**
 * Обратный полёт: обложка с шапки закрываемой страницы возвращается на свою карточку.
 * `t` — 0..1; жест «назад» ведёт его за пальцем (`manual`), иначе он доезжает сам.
 */
class FlyBack(val routeId: ULong, val tap: Tap, val from: androidx.compose.ui.geometry.Rect) {
    var t by androidx.compose.runtime.mutableFloatStateOf(0f)
    var manual = false
}

/** Трек, для которого открыто меню: откуда он и под каким индексом. */
data class MenuTarget(val track: TrackItem, val source: Source, val index: Int, val hidden: Boolean = false)

/**
 * Стек страниц поверх вкладок, сцена, очередь и меню трека. Переход на страницу
 * сворачивает сцену и очередь — страница открывается под мини-плеером.
 */
class Nav(private val app: YaApp) {
    val stack = mutableStateListOf<Route>()
    var stage by mutableStateOf(false)
    var queue by mutableStateOf(false)
    var menu by mutableStateOf<MenuTarget?>(null)
    var devices by mutableStateOf(false)
    /** Выбор исполнителя, когда у трека их несколько. */
    var artists by mutableStateOf<List<ArtistItem>?>(null)
    /** Текст песни листом, чтобы выделить и скопировать. */
    var lyrics by mutableStateOf(false)
    /** Трек, который сохраняют файлом: выбор формата. */
    var export by mutableStateOf<MenuTarget?>(null)
    /** Трек, который кладут в плейлист: выбор плейлиста. */
    var toPlaylist by mutableStateOf<MenuTarget?>(null)

    /** Обложка карточки, по которой только что нажали: страница, что откроется, «посадит» её на своё место. */
    var tapped: Tap? = null
    var fly by mutableStateOf<Fly?>(null)
    var flyTarget by mutableStateOf<androidx.compose.ui.geometry.Rect?>(null)
    var flyUrl: String? = null

    /** Текущая вкладка приложения (задаёт Main): обратный полёт только на ту же вкладку. */
    var tabNow: () -> Int = { 0 }
    /** Где сейчас обложка-шапка каждой открытой страницы; пишется без рекомпозиции. */
    val heroRects = HashMap<ULong, androidx.compose.ui.geometry.Rect>()
    var flyBack by mutableStateOf<FlyBack?>(null)
    /** Последний обратный полёт, что приземлился: карточка по нему показывает обложку без проявления. */
    var landed by mutableStateOf<FlyBack?>(null)

    /** Обратный полёт закончен: обложка села на карточку. */
    fun land(fb: FlyBack?) {
        if (fb != null && flyBack === fb) {
            landed = fb
            flyBack = null
        }
    }

    private var seq = 0

    private fun push(id: ULong, title: String, tab: Int = -1, share: String? = null) {
        val tap = tapped
        fly = tap?.let { Fly(id, it) }
        flyTarget = null
        tapped = null
        stage = false
        queue = false
        menu = null
        artists = null
        lyrics = false
        export = null
        toPlaylist = null
        stack.add(Route(id, title, ++seq, tab, share, tap, tabNow()))
    }

    /** К исполнителю трека; если их несколько — сначала выбрать, к какому. */
    fun artistOf(t: TrackItem) {
        val list = t.artistList
        when {
            list.size > 1 -> {
                menu = null
                artists = list
            }
            list.size == 1 -> artist(list[0].id, list[0].name)
            else -> artist(t.artistId, t.artists)
        }
    }

    /** «Об исполнителе» целиком: фото, описание, ссылки. */
    fun about(id: String) = push(app.core.aboutArtist(id), "Об исполнителе")

    /** Скрытые треки («не рекомендовать»). */
    fun disliked() = push(app.core.disliked(), "Скрытые треки")

    fun artist(id: String?, name: String) {
        push(app.core.openArtist(id ?: return), name, share = "/artist/$id")
    }

    /** Весь список вкладки исполнителя — отдельным экраном (страница ядра та же). */
    fun artistTracks(pageId: ULong, tab: Int, title: String) = push(pageId, title, tab)

    fun album(id: String?, title: String) {
        push(app.core.openAlbum(id ?: return), title, share = "/album/$id")
    }

    fun playlist(p: PlaylistItem) = push(app.core.openPlaylist(p.uid, p.kind), p.title, share = "/users/${p.uid}/playlists/${p.kind}")

    fun similar(t: TrackItem) = push(app.core.openSimilar(t.id, t.title), "Похожие")

    fun chart() = push(app.core.chart(), "Чарт")

    fun history() = push(app.core.history(), "Вы недавно слушали")

    /**
     * Обложка вернётся на карточку, только если страница одна над вкладкой, с которой её открыли,
     * и шапка сейчас на виду. Иначе остаётся обычный уход страницы.
     */
    fun prepareFlyBack(r: Route): FlyBack? {
        val tap = r.tap ?: return null
        if (stack.size != 1 || r.origin != tabNow()) return null
        val h = heroRects[r.id] ?: return null
        if (h.top < 0f || h.width <= 0f) return null
        return FlyBack(r.id, tap, h).also { flyBack = it }
    }

    fun back(animated: Boolean = true) {
        fly = null
        val top = stack.lastOrNull()
        if (animated && top != null && flyBack == null) prepareFlyBack(top)
        stack.removeLastOrNull()?.let {
            heroRects.remove(it.id)
            if (it.tab < 0) app.closePage(it.id)
        }
    }

    fun clear() {
        flyBack = null
        while (stack.isNotEmpty()) back(animated = false)
    }
}

val LocalNav = staticCompositionLocalOf<Nav> { error("Nav не задан") }

/** Играющее сейчас: id трека и идёт ли звук (для подсветки строк). */
data class NowMark(val id: String?, val playing: Boolean)

val LocalNow = compositionLocalOf { NowMark(null, false) }

// ── хост страниц ─────────────────────────────────────────────────────────────

/**
 * Верх стека — поверх вкладок; въезжает справа, уезжает вправо. Жест «назад» предиктивный:
 * переход к странице под ней идёт за пальцем — верхняя уменьшается, скругляется и отъезжает,
 * нижняя (или вкладки) проступает. Отпустили — доезжает, передумали — возвращается.
 */
@Composable
fun PageHost(app: YaApp, nav: Nav) {
    val top = nav.stack.lastOrNull()
    val state = remember { SeekableTransitionState(top) }
    val pageTransition = rememberTransition(state, label = "page")
    // С какого края тянут: от правого страница уезжает влево.
    var edge by remember { mutableIntStateOf(androidx.activity.BackEventCompat.EDGE_LEFT) }
    // Открыли, закрыли кнопкой, сменили вкладку — обычный переход.
    LaunchedEffect(top) {
        if (state.currentState != top || state.targetState != top) state.animateTo(top)
    }
    WindowBackHandler(enabled = nav.stack.isNotEmpty() && !nav.stage) { progress ->
        val below = nav.stack.getOrNull(nav.stack.size - 2)
        // Обложка шапки летит на свою карточку за пальцем.
        val fb = nav.stack.lastOrNull()?.let { nav.prepareFlyBack(it) }?.also { it.manual = true }
        try {
            progress.collect {
                edge = it.swipeEdge
                state.seekTo(it.progress, below)
                fb?.t = it.progress
            }
            // Сначала доезжаем, потом выкидываем страницу: иначе уходящая мигнёт пустой.
            kotlinx.coroutines.coroutineScope {
                if (fb != null) launch { androidx.compose.animation.core.animate(fb.t, 1f, animationSpec = tween(300, easing = androidx.compose.animation.core.FastOutSlowInEasing)) { v, _ -> fb.t = v } }
                state.animateTo(below)
            }
            nav.back()
            nav.land(fb)
            nav.flyBack = null
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            kotlinx.coroutines.coroutineScope {
                if (fb != null) launch { androidx.compose.animation.core.animate(fb.t, 0f, animationSpec = tween(220)) { v, _ -> fb.t = v } }
                state.animateTo(state.currentState)
            }
            if (nav.flyBack === fb) nav.flyBack = null
            throw e
        }
    }
    pageTransition.AnimatedContent(
        transitionSpec = {
            val fwd = (targetState?.seq ?: 0) > (initialState?.seq ?: 0)
            if (fwd) {
                (slideInHorizontally { it / 3 } + fadeIn()) togetherWith (slideOutHorizontally { -it / 3 } + fadeOut())
            } else {
                val dir = if (edge == androidx.activity.BackEventCompat.EDGE_RIGHT) -1 else 1
                (slideInHorizontally { -dir * it / 4 } + fadeIn()) togetherWith
                    (slideOutHorizontally { dir * it / 4 } + scaleOut(targetScale = 0.88f) + fadeOut(tween(easing = { f -> (f * 1.6f - 0.6f).coerceIn(0f, 1f) })))
            }.using(SizeTransform(clip = false))
        },
        contentKey = { it?.seq },
    ) { route ->
        if (route != null) {
            // Уходящая назад страница скругляется, пока едет.
            val corner by this.transition.animateDp(label = "corner") {
                if (it == androidx.compose.animation.EnterExitState.PostExit && !fwdOf(pageTransition)) 36.dp else 0.dp
            }
            Box(
                Modifier.fillMaxSize()
                    .clip(RoundedCornerShape(corner))
                    .background(MaterialTheme.colorScheme.background),
            ) {
                PageView(app, nav, route)
            }
        } else {
            Box(Modifier.fillMaxSize())
        }
    }
    FlyOverlay(app, nav)
    FlyBackOverlay(app, nav)
}

/** Обложка нажатой карточки перелетает на своё место на открывшейся странице. */
@Composable
private fun FlyOverlay(app: YaApp, nav: Nav) {
    val fly = nav.fly ?: return
    val to = nav.flyTarget
    val t = remember(fly) { Animatable(0f) }
    // Страница так и не отдала место (ошибка, нет обложки) — не держим.
    LaunchedEffect(fly) {
        kotlinx.coroutines.delay(5000)
        if (nav.fly === fly) nav.fly = null
    }
    LaunchedEffect(fly, to != null) {
        if (to == null) return@LaunchedEffect
        // Картинка страницы к концу полёта уже в кеше — без подмены на лету.
        nav.flyUrl?.let { app.cover(it) }
        t.animateTo(1f, tween(520, easing = androidx.compose.animation.core.FastOutSlowInEasing))
        if (nav.fly === fly) nav.fly = null
    }
    var origin by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    Box(
        Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInRoot() }.clipToFlight(
            { androidx.compose.ui.geometry.lerp(fly.tap.clip, fly.tap.screen, t.value) }, { origin },
        ),
    ) {
        if (to != null) {
            val f = fly.tap.from
            val k = t.value
            val d = androidx.compose.ui.platform.LocalDensity.current
            Art(
                app, fly.tap.url,
                Modifier
                    .offset {
                        androidx.compose.ui.unit.IntOffset(
                            (androidx.compose.ui.util.lerp(f.left, to.left, k) - origin.x).roundToInt(),
                            (androidx.compose.ui.util.lerp(f.top, to.top, k) - origin.y).roundToInt(),
                        )
                    }
                    .size(
                        with(d) { androidx.compose.ui.util.lerp(f.width, to.width, k).toDp() },
                        with(d) { androidx.compose.ui.util.lerp(f.height, to.height, k).toDp() },
                    ),
                corner = androidx.compose.ui.unit.lerp(fly.tap.corner, 36.dp, k),
            )
        }
    }
}

/** Режет рисование по области `area` (корневые координаты); `origin` — где в корне начинается этот слой. */
private fun Modifier.clipToFlight(
    area: () -> androidx.compose.ui.geometry.Rect,
    origin: () -> androidx.compose.ui.geometry.Offset,
): Modifier = drawWithContent {
    val a = area()
    val o = origin()
    clipRect(a.left - o.x, a.top - o.y, a.right - o.x, a.bottom - o.y) { this@drawWithContent.drawContent() }
}

/** Обложка возвращается с шапки закрывающейся страницы на свою карточку. */
@Composable
private fun FlyBackOverlay(app: YaApp, nav: Nav) {
    val fb = nav.flyBack ?: return
    LaunchedEffect(fb) {
        if (fb.manual) return@LaunchedEffect
        androidx.compose.animation.core.animate(0f, 1f, animationSpec = tween(420, easing = androidx.compose.animation.core.FastOutSlowInEasing)) { v, _ -> fb.t = v }
        nav.land(fb)
    }
    var origin by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    // Цель — там, где карточка стоит сейчас (живые координаты), снимок при нажатии — запасной.
    fun live() = fb.tap.now()
    Box(
        Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInRoot() }.clipToFlight(
            { androidx.compose.ui.geometry.lerp(live()?.screen ?: fb.tap.screen, live()?.clip ?: fb.tap.clip, fb.t) }, { origin },
        ),
    ) {
        val f = fb.from
        val to = live()?.rect ?: fb.tap.from
        val k = fb.t
        val d = androidx.compose.ui.platform.LocalDensity.current
        Art(
            app, fb.tap.url,
            Modifier
                .offset {
                    androidx.compose.ui.unit.IntOffset(
                        (androidx.compose.ui.util.lerp(f.left, to.left, k) - origin.x).roundToInt(),
                        (androidx.compose.ui.util.lerp(f.top, to.top, k) - origin.y).roundToInt(),
                    )
                }
                .size(
                    with(d) { androidx.compose.ui.util.lerp(f.width, to.width, k).toDp() },
                    with(d) { androidx.compose.ui.util.lerp(f.height, to.height, k).toDp() },
                ),
            corner = androidx.compose.ui.unit.lerp(36.dp, fb.tap.corner, k),
        )
    }
}

/** Переход вглубь стека (а не назад). */
private fun fwdOf(t: androidx.compose.animation.core.Transition<Route?>) =
    (t.targetState?.seq ?: 0) > (t.currentState?.seq ?: 0)

@Composable
private fun PageView(app: YaApp, nav: Nav, route: Route) {
    val pages by app.pages.collectAsStateWithLifecycle()
    val src = Source.Page(route.id)
    // Закрытая страница ещё уезжает — держим последний ответ, а не спиннер.
    var last by remember(route.seq) { mutableStateOf<Page?>(null) }
    val fresh = pages[route.id]
    if (fresh != null && fresh !== last) last = fresh
    val shown = fresh ?: last
    // Новое проявляется поверх старого, а старое не гаснет: иначе две одинаковые обложки
    // на середине перехода просвечивают друг сквозь друга и шапка мигает.
    AnimatedContent(
        shown,
        transitionSpec = { fadeIn(tween(280)) togetherWith androidx.compose.animation.ExitTransition.None },
        // Слот по виду страницы, а не по объекту: ядро пушит новую Page при каждом обновлении
        // (большие плейлисты приходят частями), и с ключом-объектом каждый такой пуш заново
        // проявлял пересобранный список поверх старого, сбрасывая прокрутку.
        contentKey = { it?.let { page -> page::class } },
        label = "pageLoad",
    ) { p ->
    when (p) {
        null -> {
            PendingHero(app, nav, route, nav.fly?.takeIf { it.routeId == route.id }?.tap)
        }
        is Page.Failed -> Column(Modifier.fillMaxSize().statusBarsPadding()) {
            TopBar(route.title, nav)
            Empty(p.error)
        }
        is Page.Tracks -> TracksPage(app, nav, p, src, route.share)
        is Page.Artist -> if (route.tab >= 0) ArtistTracks(app, nav, p, src, route) else ArtistPage(app, nav, p, src, route.share)
        is Page.Albums -> Column(Modifier.fillMaxSize().statusBarsPadding()) {
            TopBar(p.title, nav)
            LazyVerticalGrid(GridCells.Adaptive(156.dp), contentPadding = gridPadding()) {
                albumGrid(app, nav, p.albums)
            }
        }
        is Page.Search -> Column(Modifier.fillMaxSize().statusBarsPadding()) {
            TopBar(p.query, nav)
            SearchResults(app, nav, p, src)
        }
        is Page.Artists -> Column(Modifier.fillMaxSize().statusBarsPadding()) {
            TopBar(p.title, nav)
            ArtistsGrid(app, nav, p.artists)
        }
        is Page.About -> AboutPage(app, nav, p, route.title)
        is Page.Playlists -> Column(Modifier.fillMaxSize().statusBarsPadding()) {
            TopBar(p.title, nav)
            LazyVerticalGrid(GridCells.Adaptive(156.dp), contentPadding = gridPadding()) {
                items(p.playlists, key = { it.uid + ":" + it.kind }) { pl -> PlaylistCard(app, pl, null) { nav.playlist(pl) } }
            }
        }
    }
    }
}

/**
 * Мягко пульсирующая заготовка на месте ещё не пришедшего содержимого. Это `Modifier.Node`, а не
 * `composed`: на каждую заготовку нет ни своей composition-ветки с remember, ни LaunchedEffect —
 * а при открытии страницы их десятки сразу, и именно на переходе.
 */
@Composable
fun Modifier.skeleton(corner: Dp = 12.dp): Modifier =
    this then SkeletonElement(MaterialTheme.colorScheme.surfaceContainerHighest, corner)

private data class SkeletonElement(val color: androidx.compose.ui.graphics.Color, val corner: Dp) :
    androidx.compose.ui.node.ModifierNodeElement<SkeletonNode>() {
    override fun create() = SkeletonNode(color, corner)
    override fun update(node: SkeletonNode) = node.set(color, corner)
}

private class SkeletonNode(private var color: androidx.compose.ui.graphics.Color, private var corner: Dp) :
    Modifier.Node(), androidx.compose.ui.node.DrawModifierNode {
    private val alpha = Animatable(0.45f)

    override fun onAttach() {
        coroutineScope.launch {
            alpha.animateTo(
                1f,
                androidx.compose.animation.core.infiniteRepeatable(tween(900), androidx.compose.animation.core.RepeatMode.Reverse),
            )
        }
    }

    fun set(color: androidx.compose.ui.graphics.Color, corner: Dp) {
        this.color = color
        this.corner = corner
        invalidateDraw()
    }

    override fun androidx.compose.ui.graphics.drawscope.ContentDrawScope.draw() {
        drawRoundRect(color, cornerRadius = androidx.compose.ui.geometry.CornerRadius(corner.toPx()), alpha = alpha.value)
        drawContent()
    }
}

@Composable
private fun SkeletonRow(i: Int) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Box(Modifier.size(52.dp).skeleton(12.dp))
        Spacer(Modifier.width(14.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.fillMaxWidth(if (i % 3 == 0) 0.6f else if (i % 3 == 1) 0.45f else 0.72f).height(14.dp).skeleton(7.dp))
            Box(Modifier.fillMaxWidth(if (i % 2 == 0) 0.32f else 0.4f).height(11.dp).skeleton(6.dp))
        }
    }
}

/**
 * Пока список треков грузится, шапка уже стоит на своём месте: обложка известна заранее,
 * так что она летит сразу, а не после ответа сети.
 */
@Composable
private fun PendingHero(app: YaApp, nav: Nav, route: Route, tap: Tap?) {
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            Spacer(Modifier.height(64.dp))
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (tap == null) Box(Modifier.size(232.dp).skeleton(36.dp)) else Art(
                    app, tap.url,
                    Modifier.size(232.dp)
                        .onGloballyPositioned { c ->
                            val r = c.boundsInRoot()
                            nav.heroRects[route.id] = r
                            if (nav.fly?.routeId == route.id) {
                                if (nav.flyTarget != r) nav.flyTarget = r
                                nav.flyUrl = tap.url
                            }
                        }
                        .graphicsLayer { alpha = if (nav.fly?.routeId == route.id || nav.flyBack?.routeId == route.id) 0f else 1f },
                    corner = 36.dp,
                )
                Spacer(Modifier.height(20.dp))
                Text(
                    route.title,
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Black,
                    textAlign = TextAlign.Center,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(24.dp))
            }
            // Список ещё грузится: на месте строк — заготовки, которые потом перетекут в треки.
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                repeat(7) { i -> SkeletonRow(i) }
            }
        }
        ShapeIconButton(
            Ic.Back, "Назад", { nav.back() },
            Modifier.statusBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp),
            size = 48.dp,
            container = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.9f),
        )
    }
}

@Composable
private fun TopBar(title: String, nav: Nav) = TopBar(title) { nav.back() }

@Composable
private fun TopBar(title: String, back: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        ShapeIconButton(Ic.Back, "Назад", back, size = 48.dp)
        Spacer(Modifier.width(12.dp))
        Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun Empty(text: String, action: (@Composable () -> Unit)? = null) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        action?.let {
            Spacer(Modifier.height(12.dp))
            it()
        }
    }
}

/** Ряд в сетке с отступами выходит за них до края экрана — карточки не обрезаются посреди отступа. */
fun Modifier.bleed(by: Dp) = layout { m, c ->
    val extra = (by * 2).roundToPx()
    val w = c.maxWidth + extra
    val p = m.measure(c.copy(minWidth = w, maxWidth = w))
    layout(c.maxWidth, p.height) { p.place(-extra / 2, 0) }
}

private fun gridPadding() = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 120.dp)

// ── страница треков: плейлист, альбом, похожие, чарт ────────────────────────

@Composable
private fun TracksPage(app: YaApp, nav: Nav, p: Page.Tracks, src: Source, share: String?) {
    val now = LocalNow.current
    val downloadKey = share ?: src.toString()
    val bulk by app.collectionDownload.collectAsStateWithLifecycle()
    val activeDownload = bulk?.takeIf { it.key == downloadKey }
    val available = p.tracks.count { it.available }
    val have = p.tracks.count { app.isDownloaded(it.id) }
    val list = androidx.compose.foundation.lazy.rememberLazyListState()
    val nowAt = remember(p.tracks, now.id) { p.tracks.indexOfFirst { it.id == now.id }.takeIf { it >= 0 } }
    Box(Modifier.fillMaxSize()) {
    LazyColumn(Modifier.fillMaxSize().statusBarsPadding(), state = list, contentPadding = PaddingValues(bottom = 120.dp)) {
        // Место под «Назад»: сама кнопка висит поверх списка и не уезжает с ним.
        item(contentType = "bar") { Spacer(Modifier.height(64.dp)) }
        if (app.compactHeader()) item(contentType = "hero-compact") { CompactHero(app, nav, p, src, activeDownload) } else
        item(contentType = "hero") {
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (p.cover != null) {
                    HeroCover(app, nav, p, src, 232.dp, 36.dp)
                    Spacer(Modifier.height(20.dp))
                }
                Text(
                    p.title,
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Black,
                    textAlign = TextAlign.Center,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                val a = p.album
                if (a != null) {
                    p.tracks.firstOrNull()?.artistList?.takeIf { it.isNotEmpty() }?.let {
                        AvatarStack(app, it, 40.dp, MaterialTheme.colorScheme.background)
                        Spacer(Modifier.height(6.dp))
                    }
                    Text(
                        a.artists,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clip(RoundedCornerShape(12.dp)).clickable {
                            p.tracks.firstOrNull()?.let { t -> nav.artistOf(t) }
                        }.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Chip(a.kind)
                        val full = app.settings.collectAsStateWithLifecycle().value?.fullReleaseDate == true
                        (a.released?.takeIf { full } ?: a.year?.toString())?.let { Chip(it) }
                        if (p.tracks.isNotEmpty()) Chip(tracksWord(p.tracks.size))
                    }
                    if (p.tracks.size > 1) {
                        Spacer(Modifier.height(12.dp))
                        Pill(Ic.Play, "Трейлер", accent = false) { app.core.playTrailer("albums", a.id, a.title) }
                    }
                } else if (p.subtitle.isNotEmpty()) {
                    Text(p.subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                }
                if (activeDownload != null || have > 0) {
                    Spacer(Modifier.height(14.dp))
                    if (activeDownload != null) {
                        DownloadProgress(activeDownload.downloaded.toInt(), activeDownload.total.toInt(),
                            failed = activeDownload.failed.toInt())
                    } else {
                        DownloadProgress(have, p.tracks.size)
                    }
                }
                Spacer(Modifier.height(16.dp))
                Spacer(Modifier.height(12.dp))
            }
        }
        if (p.tracks.isEmpty()) item { Empty("В этом списке нет треков") }
        itemsIndexed(p.tracks, contentType = { _, _ -> "track" }) { i, t ->
            // Возвращённый в рекомендации пропадает из «Скрытых» сразу; индексы источника те же.
            if (p.hidden && t.id in app.undisliked) return@itemsIndexed
            TrackRow(
                app, t, current = now.id == t.id, playing = now.playing,
                onLongClick = { nav.menu = MenuTarget(t, src, i, hidden = p.hidden) },
            ) { app.core.playFrom(src, i.toUInt()) }
        }
        if (p.similarAlbums.isNotEmpty() || p.similarArtists.isNotEmpty() || p.similarWaves.isNotEmpty()) {
            item { Section("Похожее", 20.dp) }
            if (p.similarWaves.isNotEmpty()) item {
                LazyRow(contentPadding = PaddingValues(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(p.similarWaves, key = { it.seeds.joinToString() }) { w -> WaveCard(app, w) { app.core.startWaveWith(w.seeds, w.name) } }
                }
            }
            if (p.similarAlbums.isNotEmpty()) item {
                LazyRow(contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(p.similarAlbums, key = { it.id }) { a -> AlbumCard(app, a, 148.dp) { nav.album(a.id, a.title) } }
                }
            }
            if (p.similarArtists.isNotEmpty()) item {
                LazyRow(contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(p.similarArtists, key = { it.id }) { a -> ArtistCircle(app, a) { nav.artist(a.id, a.name) } }
                }
            }
        }
    }
    ShapeIconButton(
        Ic.Back, "Назад", { nav.back() },
        Modifier.statusBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp),
        size = 48.dp,
        container = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.9f),
    )
    Row(
        Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val plate = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.9f)
        val offline = app.state.collectAsStateWithLifecycle().value?.offline == true
        val left = available - have
        // Альбом в коллекцию — как F в TUI. Ответ ядра не ждём: сердце сразу, откат придёт ошибкой.
        p.album?.let { a ->
            var liked by remember(a.id) { mutableStateOf(p.liked) }
            ShapeIconButton(
                if (liked) Ic.Heart else Ic.HeartOutline, if (liked) "Убрать из коллекции" else "В коллекцию",
                {
                    liked = !liked
                    app.core.setAlbumLike(a.id, a.title, liked)
                    // «Альбомы» во вкладке плейлистов перечитаются при следующем заходе.
                    app.albumsId?.let(app::closePage)
                    app.albumsId = null
                },
                pop = liked, size = 48.dp, container = plate,
                tint = if (liked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
        }
        if (share != null || left > 0 && !offline && bulk == null || activeDownload != null) {
            val download = if (left > 0 && !offline && bulk == null) {
                ({ app.core.downloadFrom(src, downloadKey) })
            } else null
            CollectionPageMenu(p.title, share, download, activeDownload != null, plate)
        }
    }
    if (p.tracks.isNotEmpty()) FloatingPlay { app.core.playFrom(src, 0u) }
    ListJumps(app, list, p.tracks.size, 2, nowAt, nowAt?.let { p.tracks[it].thumb })
    }
}

/** Кнопка «играть» внизу справа, над мини-плеером: под большим пальцем, тянуться не надо. */
@Composable
fun BoxScope.FloatingPlay(onClick: () -> Unit) {
    val lift = if (LocalNow.current.id != null) 100.dp else 20.dp
    val pop = remember { Animatable(0f) }
    LaunchedEffect(Unit) { pop.animateTo(1f, spring(dampingRatio = 0.5f, stiffness = 300f)) }
    // Высота подъёма читается в фазе layout (offset-лямбда), а не в композиции: кнопка не рекомпозируется каждый кадр.
    val liftAnim = animateDpAsState(lift, spring(dampingRatio = 0.7f, stiffness = 300f), label = "lift")
    PlayButton(false, 64.dp, onClick = onClick, modifier = Modifier.align(Alignment.BottomEnd).padding(end = 20.dp)
        .offset { androidx.compose.ui.unit.IntOffset(0, -liftAnim.value.roundToPx()) }
        .graphicsLayer { scaleX = pop.value; scaleY = pop.value })
}

/**
 * Прыжки по длинному списку — столбиком над кнопкой «играть», пока список листают (и пару секунд после):
 * в начало, к играющему треку (его обложка), в конец. `first` — индекс первого трека среди элементов списка.
 */
@Composable
fun BoxScope.ListJumps(app: YaApp, state: androidx.compose.foundation.lazy.LazyListState, count: Int, first: Int, now: Int?, nowThumb: String?) {
    if (count < 20) return
    val scope = rememberCoroutineScope()
    var awake by remember { mutableStateOf(false) }
    LaunchedEffect(state.isScrollInProgress) {
        if (state.isScrollInProgress) awake = true
        else {
            kotlinx.coroutines.delay(2500)
            awake = false
        }
    }
    val visible = state.layoutInfo.visibleItemsInfo
    val nowShown = now != null && visible.any { it.index == first + now }
    val lift = if (LocalNow.current.id != null) 100.dp else 20.dp
    androidx.compose.animation.AnimatedVisibility(
        awake,
        // Левее кнопки «играть», а не над ней: не закрывает значки «скачано» и время у правого края.
        Modifier.align(Alignment.BottomEnd).padding(end = 20.dp + 64.dp + 12.dp, bottom = lift),
        enter = fadeIn() + androidx.compose.animation.scaleIn(initialScale = 0.8f),
        exit = fadeOut() + scaleOut(targetScale = 0.8f),
    ) {
        val bg = MaterialTheme.colorScheme.surfaceContainerHighest
        Column(
            Modifier.shadow(8.dp, RoundedCornerShape(28.dp)).clip(RoundedCornerShape(28.dp)).background(bg).padding(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            fun jump(i: Int) = scope.launch { state.animateScrollToItem(i) }
            ShapeIconButton(Ic.Down, "В начало", { jump(0) }, Modifier.graphicsLayer { rotationZ = 180f }, size = 48.dp, container = Color.Transparent)
            // Играющий трек вышел из видимости — кнопка выезжает, вернулся — уезжает.
            androidx.compose.animation.AnimatedVisibility(
                now != null && !nowShown,
                enter = fadeIn() + androidx.compose.animation.expandVertically() + androidx.compose.animation.scaleIn(initialScale = 0.6f),
                exit = fadeOut() + androidx.compose.animation.shrinkVertically() + scaleOut(targetScale = 0.6f),
            ) {
                // Концентрично: 28 − 4 = 24.
                Box(
                    Modifier.size(48.dp).clip(RoundedCornerShape(24.dp)).clickable { jump((first + (now ?: 0) - 3).coerceAtLeast(0)) },
                    contentAlignment = Alignment.Center,
                ) {
                    Art(app, nowThumb, Modifier.size(40.dp), corner = 20.dp)
                    EqBars(LocalNow.current.playing, Color.White)
                }
            }
            ShapeIconButton(Ic.Down, "В конец", { jump(first + count - 1) }, size = 48.dp, container = Color.Transparent)
        }
    }
}

@Composable
private fun Chip(text: String, small: Boolean = false) {
    Text(
        text,
        style = if (small) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSecondaryContainer,
        maxLines = 1,
        modifier = Modifier.appear().clip(RoundedCornerShape(if (small) 10.dp else 12.dp)).background(MaterialTheme.colorScheme.secondaryContainer)
            .padding(horizontal = if (small) 8.dp else 10.dp, vertical = if (small) 2.dp else 4.dp),
    )
}

/** Обложка шапки списка — сюда прилетает обложка нажатой карточки (и улетает обратно). */
@Composable
private fun HeroCover(app: YaApp, nav: Nav, p: Page.Tracks, src: Source, size: Dp, corner: Dp) {
    val pid = (src as? Source.Page)?.id
    Art(
        app, p.cover,
        fallbackUrl = nav.stack.lastOrNull { it.id == pid }?.tap?.url,
        modifier = Modifier.size(size)
            .onGloballyPositioned { c ->
                val r = c.boundsInRoot()
                if (pid != null) nav.heroRects[pid] = r
                if (nav.fly?.routeId == pid) {
                    if (nav.flyTarget != r) nav.flyTarget = r
                    nav.flyUrl = p.cover
                }
            }
            .graphicsLayer { alpha = if (nav.fly?.routeId == pid || nav.flyBack?.routeId == pid) 0f else 1f },
        corner = corner,
    )
}

/**
 * Компактная шапка (настройка «Вид»): обложка слева, всё остальное — плотным столбцом справа.
 * Название, исполнители с аватарами, тип, дата, число треков и трейлер.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CompactHero(
    app: YaApp, nav: Nav, p: Page.Tracks, src: Source,
    activeDownload: uniffi.yamusic_android.CollectionDownload? = null,
) {
    val cs = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        if (p.cover != null) {
            HeroCover(app, nav, p, src, 128.dp, 24.dp)
            Spacer(Modifier.width(16.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                p.title, style = MaterialTheme.typography.titleLarge.copy(lineHeight = 26.sp), fontWeight = FontWeight.Black,
                maxLines = 3, overflow = TextOverflow.Ellipsis,
            )
            val a = p.album
            if (a != null) {
                Row(
                    Modifier.clip(RoundedCornerShape(12.dp)).clickable { p.tracks.firstOrNull()?.let { t -> nav.artistOf(t) } },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    p.tracks.firstOrNull()?.artistList?.takeIf { it.isNotEmpty() }?.let {
                        AvatarStack(app, it, 22.dp, cs.background, max = 3)
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(a.artists, style = MaterialTheme.typography.titleSmall, color = cs.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Chip(a.kind, small = true)
                    val full = app.settings.collectAsStateWithLifecycle().value?.fullReleaseDate == true
                    (a.released?.takeIf { full } ?: a.year?.toString())?.let { Chip(it, small = true) }
                    if (p.tracks.isNotEmpty()) Chip(tracksWord(p.tracks.size), small = true)
                }
            } else if (p.subtitle.isNotEmpty()) {
                Text(p.subtitle, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
            val have = p.tracks.count { app.isDownloaded(it.id) }
            if (activeDownload != null || have > 0) {
                DownloadProgress(
                    activeDownload?.downloaded?.toInt() ?: have,
                    activeDownload?.total?.toInt() ?: p.tracks.size,
                    failed = activeDownload?.failed?.toInt() ?: 0,
                    compact = true,
                )
            }
            if (a != null && p.tracks.size > 1) {
                Pill(Ic.Play, "Трейлер", accent = false, small = true) { app.core.playTrailer("albums", a.id, a.title) }
            }
        }
    }
}

fun tracksWord(n: Int): String {
    val w = when {
        n % 10 == 1 && n % 100 != 11 -> "трек"
        n % 10 in 2..4 && n % 100 !in 12..14 -> "трека"
        else -> "треков"
    }
    return "$n $w"
}

// ── исполнитель ─────────────────────────────────────────────────────────────

/**
 * Исполнитель: его фото во всю ширину до самого верха экрана, имя крупно поверх низа фото;
 * под ним — волна по нему, популярное с местами, дискография, похожие, об исполнителе.
 */
@Composable
private fun ArtistPage(app: YaApp, nav: Nav, p: Page.Artist, src: Source, share: String?) {
    val now = LocalNow.current
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val bg = MaterialTheme.colorScheme.background
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    Box(Modifier.fillMaxSize()) {
    LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(bottom = 120.dp)) {
        item(contentType = "hero") {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val h = minOf(maxWidth, 460.dp)
                Box(Modifier.fillMaxWidth().height(h).clip(androidx.compose.ui.graphics.RectangleShape)) {
                    // Параллакс: фото уезжает вдвое медленнее списка и чуть темнеет.
                    Art(app, p.artist.photo, Modifier.fillMaxSize().graphicsLayer {
                        val off = if (listState.firstVisibleItemIndex == 0) listState.firstVisibleItemScrollOffset.toFloat() else size.height
                        translationY = off * 0.5f
                        val k = 1f + (off / size.height) * 0.12f
                        scaleX = k; scaleY = k
                        fadeBlur(1f - (off / size.height) * 0.9f, 48.dp)
                    }, corner = 0.dp)
                    // Фото растворяется в фон, имя читается поверх.
                    Box(
                        Modifier.fillMaxSize().background(
                            androidx.compose.ui.graphics.Brush.verticalGradient(
                                0f to Color.Black.copy(alpha = 0.35f),
                                0.22f to Color.Transparent,
                                0.5f to Color.Transparent,
                                1f to bg,
                            ),
                        ),
                    )
                    Text(
                        p.artist.name,
                        style = MaterialTheme.typography.displayLarge.copy(
                            shadow = androidx.compose.ui.graphics.Shadow(Color.Black.copy(alpha = 0.5f), blurRadius = 24f),
                        ),
                        fontWeight = FontWeight.Black,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.align(Alignment.BottomStart).padding(horizontal = 20.dp).appear(),
                    )
                }
            }
        }
        item(contentType = "meta") {
            Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 6.dp)) {
                p.listeners?.let {
                    Text("${grouped(it.toLong())} слушателей за месяц", style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (p.genres.isNotEmpty()) {
                    Text(
                        p.genres.take(3).joinToString(", ").replaceFirstChar { it.uppercase() },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (p.artist.id.isNotEmpty()) {
                    Spacer(Modifier.height(16.dp))
                    // На странице исполнителя и так ясно, по кому волна и чей трейлер.
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Pill(Ic.Wave, "Волна", accent = true) {
                            app.core.startWaveWith(listOf("artist:${p.artist.id}"), "Волна по «${p.artist.name}»")
                        }
                        Pill(Ic.Play, "Трейлер", accent = false) { app.core.playTrailer("artists", p.artist.id, p.artist.name) }
                    }
                }
            }
        }
        p.upcoming?.let { u ->
            item(contentType = "upcoming") {
                Section("Скоро выйдет", 20.dp)
                UpcomingCard(app, u, showArtist = false, Modifier.padding(horizontal = 20.dp))
            }
        }
        // Популярное, своё и услышанное в волне — отдельными вкладками, каждая со всем списком.
        val tabs = artistTabs(p)
        if (tabs.isNotEmpty()) {
            val cur = tab.coerceIn(0, tabs.size - 1)
            val (_, shown, base) = tabs[cur]
            if (tabs.size > 1) {
                item(contentType = "tabs") {
                    Segments(tabs.map { it.first }, cur, { tab = it }, Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 8.dp))
                }
            } else {
                item { Section(tabs[0].first, 20.dp) }
            }
            itemsIndexed(shown.take(ARTIST_PREVIEW), key = { i, t -> "$cur:$i:${t.id}" }, contentType = { _, _ -> "track" }) { i, t ->
                val at = base + i
                TrackRow(
                    app, t, current = now.id == t.id, playing = now.playing, rank = if (cur == 0 && tabs[0].first == "Популярное") i + 1 else null,
                    onLongClick = { nav.menu = MenuTarget(t, src, at) },
                ) { app.core.playFrom(src, at.toUInt()) }
            }
            if (shown.size > ARTIST_PREVIEW) {
                item(contentType = "more") {
                    val pid = (src as? Source.Page)?.id
                    Row(
                        Modifier.padding(start = 20.dp, top = 8.dp).height(44.dp).clip(RoundedCornerShape(22.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                            .clickable(enabled = pid != null) { nav.artistTracks(pid!!, cur, p.artist.name) }
                            .padding(horizontal = 20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Все ${tracksWord(shown.size)}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
        albumRow(app, nav, "Дискография", p.albums, 20.dp)
        albumRow(app, nav, "С участием", p.also, 20.dp)
        if (p.similar.isNotEmpty()) {
            item { Section("Похожие исполнители", 20.dp) }
            item {
                LazyRow(contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(p.similar, key = { it.id }) { a -> ArtistCircle(app, a) { nav.artist(a.id, a.name) } }
                }
            }
        }
        // Короткое описание здесь; целиком — с фото и ссылками — отдельной страницей.
        if (p.about != null || p.artist.id.isNotEmpty()) {
            item { Section("Об исполнителе", 20.dp) }
            p.about?.let { about ->
                item {
                    Text(
                        about,
                        maxLines = 5,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 24.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp).clip(RoundedCornerShape(16.dp))
                            .clickable(enabled = p.artist.id.isNotEmpty()) { nav.about(p.artist.id) }.padding(8.dp),
                    )
                }
            }
            if (p.artist.id.isNotEmpty()) {
                item { Box(Modifier.padding(horizontal = 20.dp, vertical = 4.dp)) { Pill(null, "Подробнее", accent = false) { nav.about(p.artist.id) } } }
            }
        }
    }
    // «Назад» поверх фото: кнопка в подложке, чтобы читалась на любом снимке.
    ShapeIconButton(
        Ic.Back, "Назад", { nav.back() },
        Modifier.statusBarsPadding().padding(12.dp),
        size = 48.dp,
        container = Color.Black.copy(alpha = 0.35f),
        tint = Color.White,
    )
    Row(Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (p.artist.id.isNotEmpty()) {
            var liked by remember(p.artist.id) { mutableStateOf(p.liked) }
            ShapeIconButton(
                if (liked) Ic.Heart else Ic.HeartOutline, if (liked) "Убрать из коллекции" else "В коллекцию",
                {
                    liked = !liked
                    app.core.setArtistLike(p.artist.id, p.artist.name, liked)
                    // Список любимых исполнителей в «Коллекции» перечитается при следующем заходе.
                    app.artistsId?.let(app::closePage)
                    app.artistsId = null
                },
                pop = liked, size = 48.dp, container = Color.Black.copy(alpha = 0.35f),
                tint = if (liked) MaterialTheme.colorScheme.primary else Color.White,
            )
        }
        if (share != null) {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            ShapeIconButton(Ic.Share, "Поделиться", { shareText(ctx, share) }, size = 48.dp,
                container = Color.Black.copy(alpha = 0.35f), tint = Color.White)
        }
    }
    if (p.tracks.isNotEmpty() || p.collection.isNotEmpty() || p.wave.isNotEmpty()) FloatingPlay { app.core.playFrom(src, 0u) }
    }
}

private const val ARTIST_PREVIEW = 5

/** Вкладки исполнителя: название, треки, смещение в общем списке источника. */
private fun artistTabs(p: Page.Artist) = listOfNotNull(
    p.tracks.takeIf { it.isNotEmpty() }?.let { Triple("Популярное", it, 0) },
    p.collection.takeIf { it.isNotEmpty() }?.let { Triple("В коллекции", it, p.tracks.size) },
    p.wave.takeIf { it.isNotEmpty() }?.let { Triple("В волне", it, p.tracks.size + p.collection.size) },
)

/** Весь список одной вкладки исполнителя. */
@Composable
private fun ArtistTracks(app: YaApp, nav: Nav, p: Page.Artist, src: Source, route: Route) {
    val now = LocalNow.current
    val (name, shown, base) = artistTabs(p).getOrNull(route.tab) ?: return Empty("Пусто")
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopBar("$name: ${route.title}", nav)
        Box(Modifier.fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 120.dp)) {
                itemsIndexed(shown, key = { i, t -> "$i:${t.id}" }, contentType = { _, _ -> "track" }) { i, t ->
                    val at = base + i
                    TrackRow(
                        app, t, current = now.id == t.id, playing = now.playing, rank = if (name == "Популярное") i + 1 else null,
                        onLongClick = { nav.menu = MenuTarget(t, src, at) },
                    ) { app.core.playFrom(src, at.toUInt()) }
                }
            }
            FloatingPlay { app.core.playFrom(src, base.toUInt()) }
        }
    }
}

private fun grouped(n: Long): String = "%,d".format(n).replace(',', ' ')

@Composable
fun Section(title: String, inset: Dp = 24.dp) {
    Text(
        title,
        style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(start = inset, end = inset, top = 24.dp, bottom = 8.dp),
    )
}

private fun LazyListScope.albumRow(app: YaApp, nav: Nav, title: String, albums: List<AlbumItem>, inset: Dp = 24.dp) {
    if (albums.isEmpty()) return
    item { Section(title, inset) }
    item {
        LazyRow(contentPadding = PaddingValues(horizontal = inset - 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(albums, key = { it.id }) { a -> AlbumCard(app, a, 148.dp) { nav.album(a.id, a.title) } }
        }
    }
}

fun LazyGridScope.albumGrid(app: YaApp, nav: Nav, albums: List<AlbumItem>) {
    items(albums, key = { it.id }) { a ->
        Box(Modifier.animateItem()) { AlbumCard(app, a, null) { nav.album(a.id, a.title) } }
    }
}

/**
 * Подписи карточки под обложкой. Высота всегда как у самого длинного варианта (название в две
 * строки и ещё две строки сведений), иначе ряд — LazyRow меряет только видимые — прыгает по
 * высоте, когда в кадр въезжает длинное название. Сведения идут сразу за названием, а запас
 * остаётся снизу. `info` — стили строк сведений, которые у карточки правда есть: под пустые
 * место не держим (у «Настроили для вас» нет ни описания, ни числа треков).
 */
@Composable
private fun CardText(vararg info: androidx.compose.ui.text.TextStyle, content: @Composable ColumnScope.() -> Unit) {
    val title = MaterialTheme.typography.titleSmall
    val h = with(LocalDensity.current) { (title.lineHeight * 2).toDp() + info.fold(0.dp) { acc, st -> acc + st.lineHeight.toDp() } }
    Column(Modifier.height(h), content = content)
}

/** Обложка альбома и подписи; `width == null` — по ширине ячейки сетки. */
@Composable
fun AlbumCard(app: YaApp, a: AlbumItem, width: Dp?, onClick: () -> Unit) {
    val (cover, tap) = rememberCoverTap(a.cover)
    // Концентрично: обложка 20 + отступ 6 = 26.
    Box(
        (if (width != null) Modifier.width(width + 12.dp) else Modifier.fillMaxWidth())
            .padding(6.dp),
    ) {
      Column(Modifier.bounceClick(RoundedCornerShape(26.dp), onClick = { tap(); onClick() })) {
        Art(app, a.cover, (if (width != null) Modifier.size(width) else Modifier.fillMaxWidth().aspectRatio(1f)).then(cover), corner = 20.dp)
        Spacer(Modifier.height(8.dp))
        CardText(MaterialTheme.typography.bodySmall, MaterialTheme.typography.labelSmall) {
            Text(a.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(a.artists, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(a.kind, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                a.year?.let { Text(it.toString(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
      }
    }
}

/**
 * Анонсированный релиз: страницы у него до выхода нет, поэтому карточка не открывается, а несёт
 * пресейв — в день выхода релиз сам ляжет в коллекцию, а телефон напомнит уведомлением.
 * Концентрично: обложка 16 + отступ 12 = 28.
 */
@Composable
fun UpcomingCard(
    app: YaApp, u: UpcomingItem, showArtist: Boolean, modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    /** В ряду: под название всегда три строки, чтобы подписи соседних карточек стояли вровень. */
    titleLines: Int = 1,
) {
    val cs = MaterialTheme.colorScheme
    val on = app.presaves.collectAsStateWithLifecycle().value.containsKey(u.id)
    // Без отступа обложка — во всю высоту, её левые углы скругляет сама карточка.
    val flush = app.flushCovers()
    Row(
        // Высота постоянная (обложка 128 + отступы 12): строки сведений по одной, карточки в ряду равны.
        modifier.fillMaxWidth().height(152.dp)
            .then(if (onClick != null) Modifier.bounceClick(RoundedCornerShape(28.dp), onClick = onClick) else Modifier.clip(RoundedCornerShape(28.dp)))
            .background(cs.surfaceContainerHigh)
            .padding(if (flush) PaddingValues(end = 12.dp) else PaddingValues(12.dp)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Колокольчик — в углу обложки: подписям остаётся вся ширина справа.
        Box(if (flush) Modifier.fillMaxHeight().aspectRatio(1f) else Modifier.size(128.dp)) {
            Art(app, u.cover, Modifier.fillMaxSize(), corner = if (flush) 0.dp else 16.dp)
            ShapeIconButton(
                if (on) Ic.BellOn else Ic.Bell, if (on) "Отменить пресейв" else "Пресейв: в коллекцию в день выхода",
                { app.setPresave(u, !on) },
                // Круглая кнопка в 6dp от края обложки.
                Modifier.align(Alignment.BottomEnd).padding(6.dp),
                size = 40.dp, pop = on,
                container = if (on) cs.primaryContainer else cs.surfaceContainerHighest.copy(alpha = 0.92f),
                tint = if (on) cs.onPrimaryContainer else cs.onSurface,
            )
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(u.kind, style = MaterialTheme.typography.labelMedium, color = cs.primary)
            Text(
                u.title,
                style = MaterialTheme.typography.titleMedium.copy(lineHeight = 20.sp),
                fontWeight = FontWeight.Bold, minLines = titleLines, maxLines = 3, overflow = TextOverflow.Ellipsis,
            )
            if (showArtist && u.artists.isNotEmpty()) {
                Text(u.artists, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (u.due.isNotEmpty()) {
                Text(u.due, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Кнопка-«пилюля»: главная — залитая, второстепенная — тихая (52 = 2 × 26, концентрично). */
@Composable
private fun Pill(icon: ImageVector?, text: String, accent: Boolean, modifier: Modifier = Modifier, small: Boolean = false, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val (bg, fg) = if (accent) cs.primaryContainer to cs.onPrimaryContainer else cs.surfaceContainerHighest to cs.onSurface
    val h = if (small) 36.dp else 52.dp
    Row(
        modifier.height(h).bounceClick(RoundedCornerShape(h / 2), onClick = onClick).background(bg)
            .padding(start = if (icon != null) (if (small) 10.dp else 18.dp) else 22.dp, end = if (small) 14.dp else 22.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, tint = fg, modifier = Modifier.size(if (small) 18.dp else 22.dp))
            Spacer(Modifier.width(if (small) 6.dp else 10.dp))
        }
        // Всегда в одну строку: не влезает — многоточие, а не перенос посреди слова.
        Text(text, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = fg,
            maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
    }
}

/** «Об исполнителе» целиком: фото лентой, слушатели с приростом, описание, ссылки. */
@Composable
private fun AboutPage(app: YaApp, nav: Nav, p: Page.About, title: String) {
    val cs = MaterialTheme.colorScheme
    val ctx = androidx.compose.ui.platform.LocalContext.current
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopBar(title, nav)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 120.dp)) {
            if (p.photos.isNotEmpty()) item {
                LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(p.photos) { u -> Art(app, u, Modifier.size(if (p.photos.size == 1) 300.dp else 240.dp), corner = 28.dp) }
                }
            }
            p.listeners?.let { n ->
                item {
                    Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp)) {
                        Text("${grouped(n.toLong())} слушателей за месяц", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        p.delta?.takeIf { it != 0L }?.let { d ->
                            Text(
                                (if (d > 0) "+" else "−") + grouped(kotlin.math.abs(d)) + " за месяц",
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (d > 0) cs.primary else cs.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            p.description?.let { d ->
                item {
                    Text(
                        d, style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 24.sp), color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp),
                    )
                }
            }
            if (p.links.isNotEmpty()) {
                item { Section("Ссылки", 20.dp) }
                items(p.links) { l ->
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 8.dp).clip(RoundedCornerShape(16.dp))
                            .clickable { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(l.url))) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Ic.Share, null, tint = cs.primary, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(l.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            l.subtitle?.takeIf { it.isNotEmpty() }?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
            if (p.description == null && p.links.isEmpty() && p.photos.isEmpty()) item { Empty("Яндекс пока ничего не рассказал об этом исполнителе") }
        }
    }
}

@Composable
fun PlaylistCard(app: YaApp, p: PlaylistItem, width: Dp?, onClick: () -> Unit) {
    val (cover, tap) = rememberCoverTap(p.cover)
    Box(
        (if (width != null) Modifier.width(width + 12.dp) else Modifier.fillMaxWidth())
            .padding(6.dp),
    ) {
      Column(Modifier.bounceClick(RoundedCornerShape(26.dp), onClick = { tap(); onClick() })) {
        Box(
            if (width != null) Modifier.size(width) else Modifier.fillMaxWidth().aspectRatio(1f),
            contentAlignment = Alignment.Center,
        ) {
            Art(app, p.cover, Modifier.fillMaxSize().then(cover), corner = 20.dp)
            if (p.cover == null) Icon(Ic.Queue, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(40.dp))
        }
        Spacer(Modifier.height(8.dp))
        val sub = (p.description ?: p.owner).takeIf { it.isNotBlank() }
        val info = listOfNotNull(
            sub?.let { MaterialTheme.typography.bodySmall },
            MaterialTheme.typography.labelSmall.takeIf { p.trackCount > 0u },
        )
        CardText(*info.toTypedArray()) {
            Text(p.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (sub != null) {
                Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (p.trackCount > 0u) {
                Text(tracksWord(p.trackCount.toInt()), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
        }
      }
    }
}

@Composable
private fun CollectionPageMenu(title: String, share: String?, download: (() -> Unit)?, downloading: Boolean, plate: Color) {
    var expanded by remember(title, share) { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    Box {
        ShapeIconButton(Ic.More, "Действия: $title", { expanded = true }, size = 48.dp, container = plate)
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            if (download != null || downloading) {
                DropdownMenuItem(
                    text = { Text(if (downloading) "Скачивание…" else "Скачать") },
                    leadingIcon = { Icon(Ic.Download, null) },
                    enabled = download != null,
                    onClick = { expanded = false; download?.invoke() },
                )
            }
            if (share != null) DropdownMenuItem(text = { Text("Поделиться") },
                leadingIcon = { Icon(Ic.Share, null) }, onClick = { expanded = false; shareText(context, share) })
        }
    }
}

@Composable
fun ArtistCircle(app: YaApp, a: ArtistItem, onClick: () -> Unit) {
    Column(
        Modifier.width(100.dp).bounceClick(RoundedCornerShape(24.dp), onClick = onClick).padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Art(app, a.photo, Modifier.size(84.dp), corner = 42.dp)
        Spacer(Modifier.height(6.dp))
        Text(a.name, style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
    }
}

// ── поиск ───────────────────────────────────────────────────────────────────

@Composable
fun SearchTab(app: YaApp, nav: Nav) {
    var query by rememberSaveable { mutableStateOf("") }
    var submittedQuery by rememberSaveable { mutableStateOf("") }
    var pageId by rememberSaveable { mutableStateOf<Long?>(null) }
    val pages by app.pages.collectAsStateWithLifecycle()
    val settings by app.settings.collectAsStateWithLifecycle()
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    fun run(q: String) {
        val text = q.trim()
        if (text.isEmpty()) return
        focus.clearFocus()
        query = text
        pageId?.let { app.closePage(it.toULong()) }
        submittedQuery = text
        pageId = app.core.search(text).toLong()
    }
    // Строка поиска — внизу, под большим пальцем: над мини-плеером, а с клавиатурой — прямо над ней.
    var gap by remember { mutableIntStateOf(0) }
    val above = if (LocalNow.current.id != null) 92.dp else 12.dp
    val imeInsets = WindowInsets.ime // сам объект берётся в композиции, значение — в layout-лямбде ниже
    Box(
        Modifier.fillMaxSize().onGloballyPositioned { c ->
            // Сколько от низа вкладки до низа экрана (навигация и системная полоса) — клавиатура считается от низа экрана.
            val root = c.findRootCoordinates().size.height
            gap = root - c.boundsInRoot().bottom.toInt()
        },
    ) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            Header("Поиск", "") {}
            val text = query.trim()
            val id = pageId?.toULong()?.takeIf { text == submittedQuery }
            when {
                text.isEmpty() -> SearchHistory(app, settings?.searchHistory.orEmpty(), ::run)
                id == null -> Empty("Поиск по новому запросу") {
                    TextButton(onClick = { run(text) }) { Text("Найти") }
                }
                else -> when (val p = pages[id]) {
                    is Page.Search -> key(id) { SearchResults(app, nav, p, Source.Page(id)) }
                    is Page.Failed -> Empty(p.error) { TextButton(onClick = { run(submittedQuery) }) { Text("Повторить") } }
                    null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        LoadingIndicator(Modifier.size(72.dp))
                    }
                    else -> {}
                }
            }
        }
        // Подъём над клавиатурой считается в фазе layout: пока она выезжает, вкладка не рекомпозируется каждый кадр.
        Box(Modifier.align(Alignment.BottomCenter).offset {
            androidx.compose.ui.unit.IntOffset(0, -maxOf(above.roundToPx(), imeInsets.getBottom(this) - gap + 8.dp.roundToPx()))
        }) {
            SearchPill(query, {
                query = it
                if (it.isBlank()) {
                    pageId?.let { id -> app.closePage(id.toULong()) }
                    pageId = null
                    submittedQuery = ""
                }
            }, "Треки, альбомы, исполнители", onSubmit = { run(query) }, floating = true)
        }
    }
}

@Composable
private fun SearchHistory(app: YaApp, history: List<String>, run: (String) -> Unit) {
    if (history.isEmpty()) {
        Empty("Найдите трек, альбом или исполнителя")
        return
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 190.dp)) {
        item { Section("Недавние запросы") }
        items(history, key = { it }) { q ->
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp).clip(RoundedCornerShape(20.dp)).clickable { run(q) }
                    .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Ic.History, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(14.dp))
                Text(q, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                ShapeIconButton(Ic.Close, "Забыть", { app.core.forgetSearch(q) }, size = 48.dp, container = Color.Transparent,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun SearchResults(app: YaApp, nav: Nav, p: Page.Search, src: Source) {
    val now = LocalNow.current
    if (p.tracks.isEmpty() && p.albums.isEmpty() && p.artists.isEmpty() && p.playlists.isEmpty() && p.waves.isEmpty()) {
        Empty("Ничего не нашлось по запросу «${p.query}»")
        return
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 190.dp)) {
        // Волны под запрос («грустное», «рок», «для сна») — первыми, как в официальном поиске.
        if (p.waves.isNotEmpty()) {
            item { Section("Волны") }
            item {
                LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(p.waves, key = { it.seeds.joinToString() }) { w -> WaveCard(app, w) { app.core.startWaveWith(w.seeds, w.name) } }
                }
            }
        }
        if (p.artists.isNotEmpty()) {
            item { Section("Исполнители") }
            item {
                LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(p.artists, key = { it.id }) { a -> ArtistCircle(app, a) { nav.artist(a.id, a.name) } }
                }
            }
        }
        if (p.tracks.isNotEmpty()) {
            item { Section("Треки") }
            itemsIndexed(p.tracks, contentType = { _, _ -> "track" }) { i, t ->
                TrackRow(
                    app, t, current = now.id == t.id, playing = now.playing,
                    onLongClick = { nav.menu = MenuTarget(t, src, i) },
                ) { app.core.playFrom(src, i.toUInt()) }
            }
        }
        albumRow(app, nav, "Альбомы", p.albums)
        if (p.playlists.isNotEmpty()) {
            item { Section("Плейлисты") }
            item {
                LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(p.playlists, key = { it.uid + ":" + it.kind }) { pl -> PlaylistCard(app, pl, 148.dp) { nav.playlist(pl) } }
                }
            }
        }
    }
}

/** Волна из поиска: иконка агента, название и чем она подобрана; тап — включить. */
@Composable
private fun WaveCard(app: YaApp, w: uniffi.yamusic_android.WavePreset, onClick: () -> Unit) {
    // Концентрично: иконка 16 + отступ 10 = 26.
    Row(
        Modifier.widthIn(min = 200.dp, max = 280.dp).bounceClick(RoundedCornerShape(26.dp), onClick = onClick)
            .background(MaterialTheme.colorScheme.secondaryContainer).padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(52.dp).clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest), contentAlignment = Alignment.Center) {
            if (w.icon != null) Art(app, w.icon, Modifier.fillMaxSize(), plain = true)
            else Icon(Ic.Wave, null, tint = MaterialTheme.colorScheme.primary)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.padding(end = 8.dp)) {
            Text(w.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSecondaryContainer)
            Text(w.description ?: "Моя волна", style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * «Потянуть вниз — обновить» поверх любого списка: привычный жест работает везде, даже там,
 * где содержимое и так обновляется само. Старое остаётся на экране, пока не придёт новое.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Refreshable(app: YaApp, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    androidx.compose.material3.pulltorefresh.PullToRefreshBox(app.refreshing, { app.refresh() }, modifier.fillMaxSize(), content = content)
}

/** Любимые исполнители — раздел «Коллекции». */
@Composable
fun LikedArtists(app: YaApp, nav: Nav) {
    val pages by app.pages.collectAsStateWithLifecycle()
    LaunchedEffect(app.artistsId) { if (app.artistsId == null) app.artistsId = app.core.likedArtists() }
    // Пока перечитывается (лайкнули ещё одного) — на экране прежний список, а не пустота.
    var last by remember { mutableStateOf<Page?>(null) }
    app.artistsId?.let { pages[it] }?.let { last = it }
    Refreshable(app) {
        when (val p = last) {
            null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingIndicator() }
            is Page.Artists -> if (p.artists.isEmpty()) {
                // Пустое состояние тоже тянется: иначе жесту не за что зацепиться.
                Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    Empty("Откройте исполнителя и нажмите сердце вверху — он появится здесь")
                }
            } else {
                ArtistsGrid(app, nav, p.artists)
            }
            is Page.Failed -> Empty(p.error) {
                TextButton(onClick = { app.artistsId?.let(app::closePage); last = null; app.artistsId = null }) { Text("Повторить") }
            }
            else -> {}
        }
    }
}

@Composable
private fun ArtistsGrid(app: YaApp, nav: Nav, artists: List<ArtistItem>) {
    LazyVerticalGrid(GridCells.Adaptive(104.dp), Modifier.fillMaxSize(), contentPadding = gridPadding()) {
        items(artists, key = { it.id }) { a ->
            Box(Modifier.animateItem(), contentAlignment = Alignment.TopCenter) { ArtistCircle(app, a) { nav.artist(a.id, a.name) } }
        }
    }
}

// ── новинки ─────────────────────────────────────────────────────────────────

@Composable
fun ReleasesTab(app: YaApp, nav: Nav) {
    val pages by app.pages.collectAsStateWithLifecycle()
    val (_, personal) = app.playlists.collectAsStateWithLifecycle().value
    val waiting = app.presaves.collectAsStateWithLifecycle().value.values.sortedBy { it.releaseMs ?: Long.MAX_VALUE }
    LaunchedEffect(Unit) { if (app.releasesId == null) app.releasesId = app.core.releases() }
    // Пока новинки перечитываются (потянули вниз) — на экране прежние.
    var last by remember { mutableStateOf<Page?>(null) }
    app.releasesId?.let { pages[it] }?.let { last = it }
    val page = last
    Refreshable(app, Modifier.statusBarsPadding()) {
    LazyVerticalGrid(GridCells.Adaptive(156.dp), Modifier.fillMaxSize(), contentPadding = gridPadding()) {
        fun full(block: @Composable () -> Unit) = item(span = { GridItemSpan(maxLineSpan) }) { block() }
        full { Header("Новинки", "") {} }
        full {
            // Чарт — акцентная плашка, история — тихая: главное и второстепенное различаются.
            Column(Modifier.padding(horizontal = 6.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ShortcutCard(Ic.Chart, "Чарт", "Популярное прямо сейчас", accent = true) { nav.chart() }
                ShortcutCard(Ic.History, "Вы недавно слушали", "Треки со всех ваших устройств", accent = false) { nav.history() }
            }
        }
        if (personal.isNotEmpty()) {
            full { Section("Настроили для вас", 8.dp) }
            full {
                LazyRow(Modifier.bleed(16.dp), contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(personal, key = { it.uid + ":" + it.kind }) { pl -> PlaylistCard(app, pl, 148.dp) { nav.playlist(pl) } }
                }
            }
        }
        if (waiting.isNotEmpty()) {
            full { Section("Ждёте", 8.dp) }
            full {
                // Ряд, как «Настроили для вас»: соседняя карточка выглядывает до края экрана.
                val screen = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.dp - 32.dp
                // Шире, чтобы подписи не жались; следующая выглядывает на ~40dp.
                val w = if (waiting.size == 1) screen else screen - 40.dp
                // Листается с фиксацией на каждой карточке: после броска встаёт к левому краю ряда.
                val row = androidx.compose.foundation.lazy.rememberLazyListState()
                LazyRow(
                    Modifier.bleed(16.dp), state = row,
                    contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
                    flingBehavior = androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior(
                        row, androidx.compose.foundation.gestures.snapping.SnapPosition.Start,
                    ),
                ) {
                    items(waiting, key = { it.id }) { u ->
                        UpcomingCard(
                            app, u, showArtist = true, Modifier.width(w).animateItem(), titleLines = 3,
                            onClick = u.artistId?.let { id -> { nav.artist(id, u.artists) } },
                        )
                    }
                }
            }
        }
        full { Section("Новые релизы", 8.dp) }
        when (page) {
            null -> full { Box(Modifier.fillMaxWidth().height(200.dp), contentAlignment = Alignment.Center) { LoadingIndicator() } }
            is Page.Albums -> albumGrid(app, nav, page.albums)
            is Page.Failed -> full {
                Box(Modifier.height(200.dp)) {
                    Empty(page.error) {
                        TextButton(onClick = {
                            app.releasesId?.let(app::closePage)
                            last = null
                            app.releasesId = app.core.releases()
                        }) { Text("Повторить") }
                    }
                }
            }
            else -> {}
        }
    }
    }
}

/** Плашка-переход: значок в скруглённом квадрате, заголовок, пояснение (28 = 16 + 12, концентрично). */
@Composable
private fun ShortcutCard(icon: ImageVector, title: String, hint: String, accent: Boolean, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().bounceClick(RoundedCornerShape(28.dp), onClick = onClick)
            .background(if (accent) cs.primaryContainer else cs.surfaceContainer).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(52.dp).clip(RoundedCornerShape(16.dp)).background(if (accent) cs.primary else cs.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) { Icon(icon, null, tint = if (accent) cs.onPrimary else cs.primary) }
        Spacer(Modifier.width(14.dp))
        Column {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(hint, color = cs.onSurfaceVariant)
        }
    }
}

// ── коллекция: плейлисты ────────────────────────────────────────────────────

@Composable
fun PlaylistsGrid(app: YaApp, nav: Nav) {
    val (own, personal) = app.playlists.collectAsStateWithLifecycle().value
    val pages by app.pages.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { if (app.albumsId == null) app.albumsId = app.core.likedAlbums() }
    // Пока альбомы перечитываются (потянули вниз или лайкнули новый) — на экране прежние.
    var lastAlbums by remember { mutableStateOf<List<AlbumItem>>(emptyList()) }
    (app.albumsId?.let { pages[it] } as? Page.Albums)?.let { lastAlbums = it.albums }
    val albums = lastAlbums
    LaunchedEffect(Unit) { if (app.savedId == null) app.savedId = app.core.likedPlaylists() }
    var lastSaved by remember { mutableStateOf<List<PlaylistItem>>(emptyList()) }
    (app.savedId?.let { pages[it] } as? Page.Playlists)?.let { lastSaved = it.playlists }
    val saved = lastSaved
    if (own.isEmpty() && personal.isEmpty() && albums.isEmpty() && saved.isEmpty()) {
        Empty("Плейлисты, которые вы создадите или сохраните в Яндекс Музыке, появятся здесь")
        return
    }
    Refreshable(app) {
    LazyVerticalGrid(GridCells.Adaptive(156.dp), Modifier.fillMaxSize(), contentPadding = gridPadding()) {
        fun full(block: @Composable () -> Unit) = item(span = { GridItemSpan(maxLineSpan) }) { block() }
        if (own.isNotEmpty()) {
            full { Section("Мои плейлисты", 8.dp) }
            items(own, key = { "o" + it.uid + ":" + it.kind }) { pl ->
                Box(Modifier.animateItem()) { PlaylistCard(app, pl, null) { nav.playlist(pl) } }
            }
        }
        if (personal.isNotEmpty()) {
            full { Section("Настроили для вас", 8.dp) }
            items(personal, key = { "p" + it.uid + ":" + it.kind }) { pl ->
                Box(Modifier.animateItem()) { PlaylistCard(app, pl, null) { nav.playlist(pl) } }
            }
        }
        if (albums.isNotEmpty()) {
            full { Section("Альбомы", 8.dp) }
            items(albums, key = { "a" + it.id }) { a ->
                Box(Modifier.animateItem()) { AlbumCard(app, a, null) { nav.album(a.id, a.title) } }
            }
        }
        if (saved.isNotEmpty()) {
            full { Section("Сохранённые плейлисты", 8.dp) }
            items(saved, key = { "s" + it.uid + ":" + it.kind }) { pl ->
                Box(Modifier.animateItem()) { PlaylistCard(app, pl, null) { nav.playlist(pl) } }
            }
        }
        // Скрытое — в самом низу и тихо: нужно редко, глаза не мозолит.
        full {
            Box(Modifier.fillMaxWidth().padding(top = 24.dp), contentAlignment = Alignment.Center) {
                TextButton(onClick = { nav.disliked() }) {
                    Text("Скрытые треки", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    }
}

/**
 * Скачанное: сверху — сколько места занято (своё и подобранное для офлайн-волны — двумя цветами
 * одной полосы, против лимита докачки), ниже — треки, недавно игранные первыми. Работает без сети.
 */
@Composable
fun Downloaded(app: YaApp, nav: Nav) {
    // Снимок библиотеки берётся при каждом заходе на сегмент; ушли — страница в ядре закрывается.
    val id = remember { app.core.downloaded() }
    DisposableEffect(id) { onDispose { app.closePage(id) } }
    val pages by app.pages.collectAsStateWithLifecycle()
    val st by app.settings.collectAsStateWithLifecycle()
    val now = LocalNow.current
    val p = pages[id] as? Page.Tracks
    val tracks = p?.tracks.orEmpty()
    val src = Source.Page(id)
    val list = androidx.compose.foundation.lazy.rememberLazyListState()
    val nowAt = remember(tracks, now.id) { tracks.indexOfFirst { it.id == now.id }.takeIf { it >= 0 } }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 120.dp)) {
            item(contentType = "storage") { st?.let { StorageBar(it) } }
            when {
                p == null -> item { Box(Modifier.fillMaxWidth().padding(48.dp), contentAlignment = Alignment.Center) { LoadingIndicator() } }
                tracks.isEmpty() -> item {
                    Empty("Здесь появится то, что вы слушали: каждый сыгранный трек сохраняется и потом играет без сети")
                }
                else -> itemsIndexed(tracks, contentType = { _, _ -> "track" }) { i, t ->
                    TrackRow(
                        app, t, current = now.id == t.id, playing = now.playing,
                        onLongClick = { nav.menu = MenuTarget(t, src, i) },
                    ) { app.core.playFrom(src, i.toUInt()) }
                }
            }
        }
        if (tracks.isNotEmpty()) FloatingPlay { app.core.playFrom(src, 0u) }
        ListJumps(app, list, tracks.size, 1, nowAt, nowAt?.let { tracks[it].thumb })
    }
}

/** Полоса места: всё скачанное, из него подобранное для офлайн-волны — другим цветом. */
@Composable
private fun StorageBar(s: SettingsData) {
    val cs = MaterialTheme.colorScheme
    fun gb(v: Float) = "%.1f".format(v)
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.Bottom) {
            Icon(Ic.Download, null, Modifier.size(28.dp), tint = cs.primary)
            Spacer(Modifier.width(10.dp))
            Text("${gb(s.libraryGb)} ГБ", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Black)
            Spacer(Modifier.width(8.dp))
            Text(tracksWord(s.libraryTracks.toInt()), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 3.dp))
        }
        Spacer(Modifier.height(10.dp))
        // Шкала — до большего из «всё скачанное» и «всё скачанное + свободный лимит докачки».
        val own = (s.libraryGb - s.smartUsedGb).coerceAtLeast(0f)
        val scale = maxOf(s.libraryGb, own + if (s.smartDownload) s.smartLimitGb else 0f, 0.1f)
        val ownF by animateFloatAsState(own / scale, label = "own")
        val smartF by animateFloatAsState(s.smartUsedGb / scale, label = "smart")
        val ownColor = cs.primary
        val smartColor = cs.tertiary
        val track = cs.surfaceContainerHighest
        Canvas(Modifier.fillMaxWidth().height(12.dp).clip(RoundedCornerShape(6.dp))) {
            drawRect(track)
            drawRect(ownColor, size = androidx.compose.ui.geometry.Size(size.width * ownF, size.height))
            drawRect(
                smartColor,
                topLeft = androidx.compose.ui.geometry.Offset(size.width * ownF, 0f),
                size = androidx.compose.ui.geometry.Size(size.width * smartF, size.height),
            )
        }
        Spacer(Modifier.height(8.dp))
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Legend(ownColor, "Сыгранное и своё, ${gb(own)} ГБ")
            if (s.smartDownload || s.smartUsedGb > 0f) Legend(smartColor, "Для офлайн-волны, ${gb(s.smartUsedGb)} из ${s.smartLimitGb.toInt()} ГБ")
        }
    }
}

@Composable
private fun Legend(color: Color, text: String) {
    // Точка — у первой строки, даже если подпись переносится.
    Row(verticalAlignment = Alignment.Top) {
        Box(Modifier.padding(top = 5.dp).size(8.dp).clip(RoundedCornerShape(4.dp)).background(color))
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Выбор одного из вариантов: связанная группа кнопок MD3E (выбранная — полностью круглая). */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun Segments(
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabledIndices: Set<Int> = options.indices.toSet(),
) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
        options.forEachIndexed { i, o ->
            ToggleButton(
                checked = i == selected,
                onCheckedChange = { onSelect(i) },
                enabled = i in enabledIndices,
                modifier = Modifier.weight(1f),
                shapes = when (i) {
                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                    options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                },
                // Невыбранные кнопки — на ступень выше карточки, иначе сливаются с ней.
                colors = ToggleButtonDefaults.colors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    checkedContainerColor = MaterialTheme.colorScheme.primary,
                    checkedContentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                contentPadding = PaddingValues(horizontal = 4.dp),
            ) {
                // Четыре и больше — мельче; не влезло и так — шрифт сжимается до 9sp, а не режется по краю кнопки.
                val base = if (options.size >= 4) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge
                Text(o, style = base, maxLines = 1, softWrap = false, overflow = TextOverflow.Clip,
                    autoSize = TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = base.fontSize, stepSize = 0.5.sp))
            }
        }
    }
}

// ── настройки ───────────────────────────────────────────────────────────────

private val QUALITIES = listOf("lossless" to "Lossless", "auto" to "Авто", "hq" to "Высокое", "nq" to "Экономия")

/** Что значит выбранное качество; [auto] — пояснение для «Авто» в конкретном месте. */
private fun qualityHint(q: String, auto: String): String = when (q) {
    "lossless" -> "Lossless — FLAC без потерь, самое большое по размеру"
    "hq" -> "Высокое — AAC 256 кбит/с"
    "nq" -> "Экономия — AAC 64 кбит/с, для мобильного интернета"
    else -> auto
}
private val CROSSFADES = listOf(0f, 3f, 6f, 10f)
private val SWITCH_FADES = listOf(0f, 0.4f, 0.8f, 1.5f)
private val CACHE_LIMITS = listOf(0.5f, 1f, 2f, 5f)
private val SMART_LIMITS = listOf(1f, 2f, 5f, 10f, 20f)

enum class SettingsPage {
    Main, Offline, Spectrum, Protocols, TrackProgress, BitPerfect, Neural,
    NeuralRecognition, NeuralAlignment, NeuralPortraits;

    val parent: SettingsPage
        get() = when (this) {
            NeuralRecognition, NeuralAlignment, NeuralPortraits -> Neural
            else -> Main
        }
}

internal enum class SettingsDivider(val label: String) {
    Space("Пробел"),
    Line("Линия"),
    Dots("Точки"),
}

private val LocalSettingsDivider = compositionLocalOf { SettingsDivider.Space }

@Composable
fun SettingsTab(app: YaApp, transition: Transition<SettingsPage>, navigate: (SettingsPage) -> Unit) {
    val st by app.settings.collectAsStateWithLifecycle()
    val s = st
    if (s == null) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            Header("Настройки", "") {}
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingIndicator() }
        }
        return
    }
    transition.AnimatedContent(
        modifier = Modifier.fillMaxSize().clipToBounds(),
        transitionSpec = {
            val dir = if (targetState == initialState.parent) -1 else 1
            (slideInHorizontally { it * dir / 4 } + fadeIn()) togetherWith (slideOutHorizontally { -it * dir / 4 } + fadeOut())
        },
    ) { page ->
        CompositionLocalProvider(LocalSettingsDivider provides app.settingsDivider()) {
            when (page) {
                SettingsPage.Main -> MainSettings(app, s, navigate)
                SettingsPage.Offline -> OfflineSettings(app, s) { navigate(SettingsPage.Main) }
                SettingsPage.Spectrum -> SpectrumSettings(app, s) { navigate(SettingsPage.Main) }
                SettingsPage.Protocols -> ProtocolSettings(app, s) { navigate(SettingsPage.Main) }
                SettingsPage.Neural, SettingsPage.NeuralRecognition, SettingsPage.NeuralAlignment,
                SettingsPage.NeuralPortraits -> NeuralSettings(app, page, navigate)
                SettingsPage.BitPerfect -> BitPerfectSettings(app) { navigate(SettingsPage.Main) }
                SettingsPage.TrackProgress -> TrackProgressSettings(app.trackProgressStyle(), app::setTrackProgressStyle) {
                    navigate(SettingsPage.Main)
                }
            }
        }
    }
}

@Composable
private fun MainSettings(app: YaApp, s: SettingsData, navigate: (SettingsPage) -> Unit) {
    Column(Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState()).padding(bottom = 120.dp)) {
        Header("Настройки", "") {}
        Section("Звук", "Качество стрима, громкость и переходы между треками.") {
            SubmenuRow("Bit-perfect", "Что меняет звук в плеере и после него") {
                navigate(SettingsPage.BitPerfect)
            }
            Group("Качество", qualityHint(s.quality, "Авто — формат выбирает Яндекс по скорости сети")) {
                Segments(QUALITIES.map { it.second }, QUALITIES.indexOfFirst { it.first == s.quality }.coerceAtLeast(0), {
                    app.core.setQuality(QUALITIES[it].first)
                }, Modifier.fillMaxWidth())
            }
            Group("Плавный переход", if (s.crossfadeSecs < 0.5f) "Выключен — треки идут встык" else "Конец трека наплывает на начало следующего ${s.crossfadeSecs.roundToInt()} с") {
                Segments(
                    CROSSFADES.map { if (it == 0f) "Выкл" else "${it.toInt()} с" },
                    CROSSFADES.indexOfFirst { kotlin.math.abs(it - s.crossfadeSecs) < 0.5f }.coerceAtLeast(0),
                    { app.core.setCrossfade(CROSSFADES[it]) },
                    Modifier.fillMaxWidth(),
                )
            }
            Group("Смена трека", when {
                s.switchFadeSecs < 0.05f -> "Резко — новый трек обрывает прежний"
                else -> "Кнопкой, свайпом или выбором в списке: прежний трек затухает поверх нового"
            }) {
                Segments(
                    SWITCH_FADES.map { if (it == 0f) "Резко" else "${"%.1f".format(it).replace('.', ',')} с" },
                    SWITCH_FADES.indexOfFirst { kotlin.math.abs(it - s.switchFadeSecs) < 0.05f }.coerceAtLeast(0),
                    { app.core.setSwitchFade(SWITCH_FADES[it]) },
                    Modifier.fillMaxWidth(),
                )
            }
            Group(null, null) {
                Toggle("Выравнивание громкости",
                    if (s.normalize) "Выравнивает громкость треков с данными R128" else "Сохраняет исходную громкость трека",
                    s.normalize,
                ) { app.core.setNormalize(it) }
                // Ползунок раскрывается плавно, как эквалайзер ниже, а не выталкивает соседей рывком.
                androidx.compose.animation.AnimatedVisibility(s.normalize) {
                    Column {
                        var lufs by remember(s.targetLufs) { mutableFloatStateOf(s.targetLufs) }
                        Spacer(Modifier.height(12.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Целевая громкость", Modifier.weight(1f))
                            Text("${lufs.roundToInt()} LUFS", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                        }
                        Slider(
                            lufs,
                            { lufs = it.roundToInt().toFloat() },
                            valueRange = -23f..-8f,
                            steps = 14,
                            onValueChangeFinished = { app.core.setTargetLufs(lufs) },
                        )
                    }
                }
            }
            Group(null, null) {
                Toggle("Эквалайзер",
                    when {
                        !s.eqEnabled -> "Фильтры эквалайзера отключены"
                        s.eqGains.all { kotlin.math.abs(it) <= 0.05f } -> "Плоская кривая, фильтры обходятся"
                        else -> "${s.eqGains.size} полос для настройки частот"
                    },
                    s.eqEnabled,
                ) { app.core.setEqEnabled(it) }
                androidx.compose.animation.AnimatedVisibility(s.eqEnabled) {
                    Column {
                        Spacer(Modifier.height(12.dp))
                        Segments(EQ_BANDS.map { "$it" }, EQ_BANDS.indexOf(s.eqGains.size).coerceAtLeast(0), {
                            app.core.setEqBands(EQ_BANDS[it].toUInt())
                        }, Modifier.fillMaxWidth())
                        Spacer(Modifier.height(8.dp))
                        EqBands(app.core, s.eqGains, s.eqEnabled)
                        Spacer(Modifier.height(4.dp))
                        EqReset(app.core, s.eqGains)
                    }
                }
            }
        }
        Section("Воспроизведение", "Как запускаются треки, что играет после списка и что попадает в историю.") {
            Group(null, null) {
                Toggle("Быстрый старт",
                    if (s.fastStart) "Из сети трек начинает играть в AAC, lossless подменяет его без паузы; следующие треки прогреваются заранее"
                    else "Выключен — трек играет сразу в выбранном качестве, старт из сети может быть дольше",
                    s.fastStart,
                ) {
                    app.core.setFastStart(it)
                }
            }
            Group(null, null) {
                Toggle("Волна после списка",
                    if (s.waveAfterList) "Плейлист, альбом или «Мне нравится» доиграли — дальше волна по ним"
                    else "Выключена — после последнего трека списка воспроизведение останавливается",
                    s.waveAfterList,
                ) {
                    app.core.setWaveAfterList(it)
                }
            }
            Group(null, null) {
                Toggle("История прослушиваний",
                    if (s.reportPlays) "Отправляется в Яндекс — рекомендации волны точнее"
                    else "Не отправляется — волна не учитывает, что вы слушаете здесь",
                    s.reportPlays,
                ) { app.core.setReportPlays(it) }
            }
        }
        Section("Локальные функции", "Модели обрабатывают звук и фотографии на устройстве.") {
            SubmenuRow("Нейросети", "Распознавание и разметка текста, портреты и сборки моделей") {
                navigate(SettingsPage.Neural)
            }
        }
        Section("Пресейвы", "Когда напоминать о выходе сохранённых заранее релизов.") {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            var hour by remember { mutableIntStateOf(ReleaseAlarms.hour(ctx)) }
            Group("Уведомление о выходе", "В день выхода в $hour:00 — релизы выходят в полночь по Москве, ночью не будим") {
                HourSlider("В", hour) { hour = it; ReleaseAlarms.setHour(ctx, it) }
            }
        }
        Section("Экспорт треков", "Куда сохранять файлы, чтобы открыть их в других плеерах.") {
            val mode by app.exportMode.collectAsStateWithLifecycle()
            val tree by app.exportTree.collectAsStateWithLifecycle()
            val pickFolder = androidx.activity.compose.rememberLauncherForActivityResult(
                androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree(),
            ) { uri -> if (uri != null) app.setExportTree(uri) }
            val modes = listOf(EXPORT_MUSIC, EXPORT_FOLDER, EXPORT_ASK)
            Group("Куда экспортировать", when (mode) {
                EXPORT_FOLDER -> "В папку ${app.treeLabel(tree) ?: "—"}. Нажмите «Папка» ещё раз, чтобы выбрать другую"
                EXPORT_ASK -> "На каждый трек — системное окно «Сохранить как»"
                else -> "В Музыка/yamusicrs — там файлы видят плееры и компьютер по USB"
            }) {
                Segments(listOf("Музыка", "Папка", "Спрашивать"), modes.indexOf(mode).coerceAtLeast(0), {
                    when {
                        // Папку выбирают всегда заново по нажатию: так её и меняют.
                        modes[it] == EXPORT_FOLDER -> runCatching { pickFolder.launch(tree?.let(android.net.Uri::parse)) }
                        else -> app.setExportMode(modes[it])
                    }
                }, Modifier.fillMaxWidth())
            }
        }
        Section("Устройства и сеть", "Воспроизведение на других устройствах, музыка без сети и работа в фоне.") {
            Group(null, null) {
                SubmenuRow(
                    "Офлайн и докачка",
                    when {
                        s.offlineMode -> "Сейчас офлайн: играет только скачанное"
                        s.smartDownload -> "Треки для офлайн-волны докачиваются: ${"%.1f".format(s.smartUsedGb)} из ${s.smartLimitGb.toInt()} ГБ"
                        else -> "Офлайн-режим, докачка треков для офлайн-волны"
                    },
                ) { navigate(SettingsPage.Offline) }
            }
            Group(null, null) {
                SubmenuRow("Протоколы", "Локальная сеть и Ynison") { navigate(SettingsPage.Protocols) }
            }
            Group(null, null) {
                val ctx = androidx.compose.ui.platform.LocalContext.current
                // Проверяем заново при каждом возвращении на экран (решение принимается в системном окне).
                var free by remember { mutableStateOf(unrestricted(ctx)) }
                androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
                    free = unrestricted(ctx)
                    onPauseOrDispose {}
                }
                Toggle(
                    "Работа в фоне",
                    if (free) "Система не ограничивает приложение — музыку в фоне не прервёт"
                    else "Система может остановить музыку в фоне ради батареи. Включите, чтобы этого не было",
                    free,
                ) { if (!free) askBackground(ctx, onlyOnce = false) }
            }
        }
        Section("Визуал", "Оформление плеера, текста песен, обложек и меню настроек.") {
            Group(null, null) {
                val wordHighlight by app.lyricWordHighlight.collectAsStateWithLifecycle()
                Toggle(
                    "Подсветка по словам",
                    "Если есть таймкоды только строк, подсвечивается строка целиком",
                    wordHighlight,
                    app::setLyricWordHighlight,
                )
            }
            Group("Разделители в меню", "Как оформить промежутки между пунктами настроек.") {
                val options = SettingsDivider.entries
                Segments(
                    options.map { it.label },
                    app.settingsDivider().ordinal,
                    { app.setSettingsDivider(options[it]) },
                    Modifier.fillMaxWidth(),
                )
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                SubmenuRow("Полоса прогресса трека", "Текущий стиль — «${app.trackProgressStyle().label}»") {
                    navigate(SettingsPage.TrackProgress)
                }
            }
            Group(null, null) {
                SubmenuRow("Визуализация", "Фон плеера, столбики и сглаживание") {
                    navigate(SettingsPage.Spectrum)
                }
            }
            Group(null, null) {
                Toggle("Обложки анонсов без отступа",
                    if (app.flushCovers()) "Обложка во всю высоту карточки «Скоро выйдет» и «Ждёте»"
                    else "Обложка в рамке карточки, со скруглёнными углами",
                    app.flushCovers(),
                ) { app.setFlushCovers(it) }
            }
            Group(null, null) {
                Toggle("Компактная шапка",
                    if (app.compactHeader()) "Альбом и плейлист: обложка слева, сведения рядом — треки видны сразу"
                    else "Альбом и плейлист: большая обложка по центру, сведения под ней",
                    app.compactHeader(),
                ) { app.setCompactHeader(it) }
            }
            Group(null, null) {
                Toggle("«Похожее» у альбомов",
                    if (s.albumSimilar) "Под треками альбома — похожие волны, альбомы и исполнители"
                    else "Выключено — альбом открывается без лишнего запроса",
                    s.albumSimilar,
                ) { app.core.setAlbumSimilar(it) }
            }
            Group(null, null) {
                Toggle("Полная дата выхода",
                    if (s.fullReleaseDate) "В шапке альбома — день, месяц и год" else "В шапке альбома — только год",
                    s.fullReleaseDate,
                ) {
                    app.core.setFullReleaseDate(it)
                }
            }
        }
        val ctx = androidx.compose.ui.platform.LocalContext.current
        val version = remember { runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() }
        Text(
            "yamusicrs ${version.orEmpty()}",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth().padding(24.dp),
            textAlign = TextAlign.Center,
        )
    }
}

private const val ULTRA_NAME = "Parakeet Ultra"
private const val GIGA_NAME = "GigaAM"
private const val SYLLA_NAME = "Sylla"
private const val ECHORA_NAME = "Echora Kara"
private const val PP_MATTING_NAME = "PP-MattingV2"

private data class NeuralTaskSelection(val recognition: String?, val alignment: String?, val portraits: String?)

@Composable
private fun neuralTaskSelection(app: YaApp): NeuralTaskSelection {
    val ultra by app.ultraReady.collectAsStateWithLifecycle()
    val giga by app.gigaReady.collectAsStateWithLifecycle()
    val sylla by app.syllaAotReady.collectAsStateWithLifecycle()
    val preferRecognition by app.preferUltraRecognition.collectAsStateWithLifecycle()
    val preferAlignment by app.preferUltraAlignment.collectAsStateWithLifecycle()
    val ppReady by app.ppReady.collectAsStateWithLifecycle()
    val portraitModel by app.artistModel.collectAsStateWithLifecycle()
    val echoraReady by app.echoraReady.collectAsStateWithLifecycle()
    val preferEchora by app.preferEchora.collectAsStateWithLifecycle()
    val portraitAccelerator by app.artistAccelerator.collectAsStateWithLifecycle()
    val portraitDownload by app.artistCutoutDownload.collectAsStateWithLifecycle()
    val deleting by app.deletingNeuralModel.collectAsStateWithLifecycle()
    val portrait = remember(app, portraitAccelerator, portraitDownload, deleting) {
        app.portraitBuildFiles()[portraitAccelerator]?.installed == true
    }
    return NeuralTaskSelection(
        recognition = if (ultra && (preferRecognition || !giga)) ULTRA_NAME else GIGA_NAME.takeIf { giga },
        alignment = when {
            echoraReady && preferEchora -> ECHORA_NAME
            ultra && (preferAlignment || !sylla) -> ULTRA_NAME
            else -> SYLLA_NAME.takeIf { sylla }
        },
        portraits = if (portraitModel == NeuralVariant.PpMatting && ppReady) "$PP_MATTING_NAME · TPU"
            else "MODNet · ${portraitAccelerator.title}".takeIf { portrait },
    )
}

private enum class NeuralTask(
    val page: SettingsPage, val title: String, val description: String, val icon: ImageVector,
) {
    Recognition(SettingsPage.NeuralRecognition, "Распознавание текста", "Получает текст и таймкоды из вокала", Ic.Wave),
    Alignment(SettingsPage.NeuralAlignment, "Разметка текста", "Добавляет таймкоды к готовому тексту", Ic.Lyrics),
    Portraits(SettingsPage.NeuralPortraits, "Портреты исполнителей", "Убирает фон с фото на экране волны", Ic.Person),
}

@Composable
internal fun NeuralSettings(app: YaApp, page: SettingsPage, navigate: (SettingsPage) -> Unit) {
    val task = NeuralTask.entries.find { it.page == page }
    BoxWithConstraints(Modifier.fillMaxSize().statusBarsPadding().displayCutoutPadding()) {
        val margin = if (maxWidth >= 600.dp) 24.dp else 16.dp
        if (maxWidth >= 840.dp && maxHeight >= 480.dp) {
            val listWidth = if (maxWidth >= 1200.dp) 412.dp else 360.dp
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.Center) {
                Box(Modifier.width(listWidth).fillMaxHeight()) {
                    NeuralTaskList(app, task, margin, navigate)
                }
                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Box(Modifier.width(456.dp).fillMaxHeight()) {
                    if (task == null) {
                        Column(Modifier.padding(24.dp).padding(top = 80.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            NeuralHeading("Выберите задачу")
                            NeuralSupporting("Здесь появятся настройки модели и сохранённые результаты")
                        }
                    } else {
                        NeuralTaskSettings(app, task.page, margin, back = null)
                    }
                }
            }
        } else if (task == null) {
            NeuralTaskList(app, null, margin, navigate)
        } else {
            NeuralTaskSettings(app, task.page, margin) { navigate(SettingsPage.Neural) }
        }
    }
}

@Composable
private fun NeuralTaskList(app: YaApp, selected: NeuralTask?, margin: Dp, navigate: (SettingsPage) -> Unit) {
    val selection = neuralTaskSelection(app)
    val gigaAccelerator by app.gigaAccelerator.collectAsStateWithLifecycle()
    val syllaVariant by app.syllaVariant.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxSize()) {
        MediumFlexibleTopAppBar(
            title = { Text("Нейросети") },
            subtitle = { Text("Модели для текстов и портретов") },
            navigationIcon = {
                IconButton(onClick = { navigate(SettingsPage.Main) }) { Icon(Ic.Back, "Назад") }
            },
            windowInsets = WindowInsets(0, 0, 0, 0),
        )
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 420.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = margin).padding(top = 16.dp, bottom = 120.dp),
                verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
            ) {
                NeuralTask.entries.forEachIndexed { index, task ->
                    val model = when (task) {
                        NeuralTask.Recognition -> selection.recognition?.let {
                            "$it · ${if (it == ULTRA_NAME) "TPU" else gigaAccelerator.title}"
                        }
                        NeuralTask.Alignment -> selection.alignment?.let {
                            "$it · ${if (it == ULTRA_NAME || it == ECHORA_NAME) "TPU" else syllaVariant.accelerators.single().title}"
                        }
                        NeuralTask.Portraits -> selection.portraits
                    }
                    val rowColors = MaterialTheme.colorScheme
                    SegmentedListItem(
                        selected = selected == task,
                        onClick = { navigate(task.page) },
                        shapes = ListItemDefaults.segmentedShapes(index = index, count = NeuralTask.entries.size),
                        colors = ListItemDefaults.colors(
                            containerColor = rowColors.surfaceContainerLow,
                            selectedContainerColor = rowColors.secondaryContainer,
                            selectedContentColor = rowColors.onSecondaryContainer,
                            selectedSupportingContentColor = rowColors.onSecondaryContainer,
                            selectedLeadingContentColor = rowColors.onSecondaryContainer,
                        ),
                        leadingContent = { Icon(task.icon, null) },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(task.description)
                                Text(model ?: "Модель не установлена", style = MaterialTheme.typography.labelMedium)
                            }
                        },
                    ) { Text(task.title) }
                }
            }
        }
    }
}

@Composable
private fun NeuralHeading(text: String) {
    Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun NeuralSupporting(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private data class LocalNeuralOption(
    val title: String,
    val detail: String,
    val selected: Boolean,
    val choose: () -> Unit,
)

@Composable
internal fun NeuralTaskSettings(app: YaApp, page: SettingsPage, margin: Dp = 16.dp, back: (() -> Unit)?) {
    val task = NeuralTask.entries.first { it.page == page }
    val selection = neuralTaskSelection(app)
    val deleting by app.deletingNeuralModel.collectAsStateWithLifecycle()
    val ultraReady by app.ultraReady.collectAsStateWithLifecycle()
    val ultraImport by app.ultraImport.collectAsStateWithLifecycle()
    val ultraProgress by app.ultraProgress.collectAsStateWithLifecycle()
    val gigaAccelerator by app.gigaAccelerator.collectAsStateWithLifecycle()
    val gigaDownload by app.gigaDownload.collectAsStateWithLifecycle()
    val gigaProgress by app.gigaProgress.collectAsStateWithLifecycle()
    val syllaVariant by app.syllaVariant.collectAsStateWithLifecycle()
    val syllaVersion by app.syllaModelVersion.collectAsStateWithLifecycle()
    val syllaDownloading by app.syllaDownloading.collectAsStateWithLifecycle()
    val syllaDownloadProgress by app.syllaDownloadProgress.collectAsStateWithLifecycle()
    val syllaDownloadStatus by app.syllaDownloadStatus.collectAsStateWithLifecycle()
    val syllaProgress by app.syllaProgress.collectAsStateWithLifecycle()
    val auto by app.syllaAuto.collectAsStateWithLifecycle()
    val portraitModel by app.artistModel.collectAsStateWithLifecycle()
    val ppReady by app.ppReady.collectAsStateWithLifecycle()
    val echoraReady by app.echoraReady.collectAsStateWithLifecycle()
    val tensorDownload by app.tensorPackageDownload.collectAsStateWithLifecycle()
    val portraitAccelerator by app.artistAccelerator.collectAsStateWithLifecycle()
    val portraitDownload by app.artistCutoutDownload.collectAsStateWithLifecycle()
    val portraitEnabled by app.artistCutoutEnabled.collectAsStateWithLifecycle()
    val recognition = page == SettingsPage.NeuralRecognition
    val portraits = page == SettingsPage.NeuralPortraits
    val active = when {
        recognition -> selection.recognition
        portraits -> selection.portraits
        else -> selection.alignment
    }
    val gigaFiles = remember(app, gigaDownload, deleting) { if (recognition) app.gigaBuildFiles() else emptyMap() }
    val syllaFiles = remember(app, syllaVariant, syllaVersion, syllaDownloading, deleting) {
        if (!recognition && !portraits) app.syllaBuildFiles() else emptyMap()
    }
    val portraitFiles = remember(app, portraitDownload, deleting) { if (portraits) app.portraitBuildFiles() else emptyMap() }
    val busy = deleting || tensorDownload != null || when {
        portraits -> portraitDownload != null
        recognition -> gigaDownload != null || gigaProgress != null || ultraImport != null || ultraProgress != null
        else -> syllaDownloading || syllaProgress != null || ultraImport != null || ultraProgress != null
    }
    val installed = buildList {
        if (recognition) {
            gigaFiles.forEach { (accelerator, files) ->
                if (files.installed && NeuralVariant.GigaCtc.unavailableReason(accelerator) == null) {
                    add(LocalNeuralOption(GIGA_NAME, "${accelerator.title} · ${neuralBuildSize(files.bytes)}",
                        active == GIGA_NAME && accelerator == gigaAccelerator) { app.chooseRecognition(false, accelerator) })
                }
            }
        } else if (portraits) {
            portraitFiles.forEach { (accelerator, files) ->
                if (files.installed && NeuralVariant.Modnet.unavailableReason(accelerator) == null) {
                    val target = if (accelerator == NeuralAccelerator.Cpu) "CPU и GPU" else accelerator.title
                    add(LocalNeuralOption("MODNet", "$target · ${neuralBuildSize(files.bytes)}",
                        portraitModel == NeuralVariant.Modnet && accelerator == portraitAccelerator) { app.selectArtistAccelerator(accelerator) })
                }
            }
        } else {
            syllaFiles.forEach { (variant, files) ->
                val accelerator = variant.accelerators.single()
                if (files.installed && variant.unavailableReason(accelerator) == null) {
                    add(LocalNeuralOption(variant.title, "${accelerator.title} · ${neuralBuildSize(files.bytes)}",
                        active == SYLLA_NAME && variant == syllaVariant) { app.chooseAlignment(false, variant) })
                }
            }
        }
        if (portraits && ppReady) {
            add(LocalNeuralOption(PP_MATTING_NAME, "TPU · 512 × 512 · ${neuralBuildSize(app.ppMattingBytes)}",
                portraitModel == NeuralVariant.PpMatting) { app.selectPpMatting() })
        }
        if (!recognition && !portraits && echoraReady) {
            add(LocalNeuralOption(ECHORA_NAME, "TPU · ${neuralBuildSize(app.echoraBytes)}",
                active == ECHORA_NAME) { app.selectEchora() })
        }
        if (!portraits && ultraReady && tensorG4Supported) {
            add(LocalNeuralOption(ULTRA_NAME, "TPU · ${neuralBuildSize(app.ultraBytes)}", active == ULTRA_NAME) {
                if (recognition) app.chooseRecognition(true, gigaAccelerator) else app.chooseAlignment(true, syllaVariant)
            })
        }
    }
    var zipVariant by rememberSaveable { mutableStateOf<NeuralVariant?>(null) }
    var zipAccelerator by rememberSaveable { mutableStateOf(NeuralAccelerator.Cpu) }
    val openPack = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) when (val variant = zipVariant) {
            null -> app.importUltra(uri)
            NeuralVariant.GigaCtc -> app.importGiga(zipAccelerator, uri)
            NeuralVariant.Modnet -> app.importArtistCutout(zipAccelerator, uri)
            NeuralVariant.PpMatting, NeuralVariant.Echora -> app.installTensorPackage(variant, uri)
            else -> app.importSyllaModel(variant, uri)
        }
    }
    fun importZip(variant: NeuralVariant?, accelerator: NeuralAccelerator = NeuralAccelerator.Cpu) {
        zipVariant = variant
        zipAccelerator = accelerator
        openPack.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
    }
    var results by rememberSaveable { mutableStateOf<NeuralResultGroup?>(null) }

    var showBuilds by rememberSaveable { mutableStateOf(false) }
    var chooseResultGroup by rememberSaveable { mutableStateOf(false) }
    val resultGroup = when (task) {
        NeuralTask.Recognition -> NeuralResultGroup.Giga
        NeuralTask.Alignment -> NeuralResultGroup.Sylla
        NeuralTask.Portraits -> NeuralResultGroup.Portraits
    }
    val runProgress = if (portraits) null else if (active == ULTRA_NAME || active == ECHORA_NAME) ultraProgress
        else if (recognition) gigaProgress else syllaProgress
    val downloadProgress = listOfNotNull(
        tensorDownload?.takeIf { (variant, _) ->
            (portraits && variant == NeuralVariant.PpMatting) ||
                (!portraits && !recognition && variant == NeuralVariant.Echora)
        }?.second,
        when (task) {
            NeuralTask.Portraits -> portraitDownload
            NeuralTask.Recognition -> gigaDownload
            NeuralTask.Alignment -> syllaDownloadProgress.takeIf { syllaDownloading }
        },
        if (portraits) null else ultraImport?.let { it to app.ultraBytes },
    )
    val downloadStatus = syllaDownloadStatus.takeIf { task == NeuralTask.Alignment }

    val localModule: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            NeuralHeading("На устройстве")
            NeuralSupporting("Выберите установленную модель для этой задачи")
            if (installed.isEmpty()) Text("Установленных моделей пока нет", style = MaterialTheme.typography.bodyMedium)
            else Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                installed.forEach { option ->
                    Surface(
                        shape = MaterialTheme.shapes.large,
                        color = if (option.selected) MaterialTheme.colorScheme.secondaryContainer
                            else MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = if (option.selected) MaterialTheme.colorScheme.onSecondaryContainer
                            else MaterialTheme.colorScheme.onSurface,
                    ) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 56.dp)
                                .selectable(option.selected, enabled = !busy, role = Role.RadioButton, onClick = option.choose)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(option.selected, onClick = null, enabled = !busy)
                            Column(Modifier.padding(start = 12.dp)) {
                                Text(option.title, style = MaterialTheme.typography.titleSmall)
                                Text(option.detail, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
            if (active == ECHORA_NAME) {
                DeleteNeuralBuild("$ECHORA_NAME · TPU", !busy) { app.deleteTensorPackage(NeuralVariant.Echora) }
            } else if (portraits && portraitModel == NeuralVariant.PpMatting) {
                DeleteNeuralBuild("$PP_MATTING_NAME · TPU", !busy) { app.deleteTensorPackage(NeuralVariant.PpMatting) }
            } else if (active == ULTRA_NAME) {
                DeleteNeuralBuild("Parakeet Ultra · общая сборка для распознавания и разметки", !busy, app::deleteUltra)
            } else if (active == GIGA_NAME) {
                DeleteNeuralBuild("GigaAM · ${gigaAccelerator.title}", !busy) {
                    app.deleteNeuralModel(NeuralVariant.GigaCtc, gigaAccelerator)
                }
            } else if (active == SYLLA_NAME) {
                if (syllaVariant.accelerators.single() == NeuralAccelerator.Tpu) {
                    FilledTonalButton(onClick = { app.downloadSyllaModel(syllaVariant) }, enabled = !busy) {
                        Text("Обновить Sylla")
                    }
                }
                DeleteNeuralBuild(syllaVariant.title, !busy) {
                    app.deleteNeuralModel(syllaVariant, syllaVariant.accelerators.single())
                }
            } else if (portraits && active != null) {
                val target = if (portraitAccelerator == NeuralAccelerator.Tpu) "TPU" else "CPU и GPU"
                DeleteNeuralBuild("MODNet · $target", !busy) {
                    app.deleteNeuralModel(NeuralVariant.Modnet, portraitAccelerator)
                }
            }
        }
    }
    val downloadModule: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            NeuralHeading("Загрузка и импорт")
            NeuralSupporting("Скачайте модель или установите её из ZIP")
            if (recognition) {
                gigaFiles.filter { (accelerator, files) ->
                    !files.installed && NeuralVariant.GigaCtc.unavailableReason(accelerator) == null
                }.forEach { (accelerator, files) ->
                    DownloadNeuralRow(GIGA_NAME, accelerator.title, files.bytes, !busy,
                        download = { app.downloadGiga(accelerator) },
                        importZip = { importZip(NeuralVariant.GigaCtc, accelerator) })
                }
            } else if (portraits) {
                listOf(NeuralAccelerator.Cpu, NeuralAccelerator.Tpu).forEach { accelerator ->
                    val files = portraitFiles[accelerator]
                    if (files?.installed == false && NeuralVariant.Modnet.unavailableReason(accelerator) == null) {
                        val target = if (accelerator == NeuralAccelerator.Cpu) "CPU и GPU" else "TPU"
                        DownloadNeuralRow("MODNet", target, files.bytes, !busy,
                            download = { app.downloadArtistCutout(accelerator) },
                            importZip = { importZip(NeuralVariant.Modnet, accelerator) })
                    }
                }
            } else {
                syllaFiles.forEach { (variant, files) ->
                    val accelerator = variant.accelerators.single()
                    if (!files.installed && variant.unavailableReason(accelerator) == null) {
                        DownloadNeuralRow(variant.title, accelerator.title, files.bytes, !busy,
                            download = { app.downloadSyllaModel(variant) },
                            importZip = { importZip(variant) })
                    }
                }
            }
            if (tensorG4Supported && portraits && !ppReady) {
                DownloadNeuralRow(PP_MATTING_NAME, "TPU · 512 × 512", app.ppMattingBytes, !busy,
                    download = { app.installTensorPackage(NeuralVariant.PpMatting) },
                    importZip = { importZip(NeuralVariant.PpMatting, NeuralAccelerator.Tpu) })
            }
            if (tensorG4Supported && !recognition && !portraits && !echoraReady) {
                DownloadNeuralRow(ECHORA_NAME, "TPU · для некоммерческого использования", app.echoraBytes, !busy,
                    download = { app.installTensorPackage(NeuralVariant.Echora) },
                    importZip = { importZip(NeuralVariant.Echora, NeuralAccelerator.Tpu) })
            }
            if (!portraits && !ultraReady) {
                if (tensorG4Supported) {
                    DownloadNeuralRow(ULTRA_NAME, "TPU", app.ultraBytes, !busy,
                        download = app::downloadUltra, importZip = { importZip(null) })
                } else {
                    Text("Parakeet Ultra доступен на Tensor G4", style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (portraits && portraitFiles[NeuralAccelerator.Cpu]?.installed == true &&
                (!tensorG4Supported || portraitFiles[NeuralAccelerator.Tpu]?.installed == true && ppReady)) {
                Text("Все доступные сборки установлены", style = MaterialTheme.typography.bodyMedium)
            }
            if (recognition && ultraReady && gigaFiles.entries
                    .filter { NeuralVariant.GigaCtc.unavailableReason(it.key) == null }.all { it.value.installed }) {
                Text("Все доступные сборки установлены", style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(task.title) },
            navigationIcon = {
                if (back != null) IconButton(onClick = back) { Icon(Ic.Back, "Назад") }
            },
            windowInsets = WindowInsets(0, 0, 0, 0),
        )
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 420.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = margin).padding(top = 12.dp, bottom = 120.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                NeuralSupporting(task.description)
                val model = installed.firstOrNull { it.selected }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = MaterialTheme.shapes.extraLarge,
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        NeuralHeading(when {
                            model != null -> "Активная модель"
                            installed.isEmpty() -> "Модель не установлена"
                            else -> "Модель не выбрана"
                        })
                        if (model != null) {
                            Text(model.title, style = MaterialTheme.typography.headlineSmall)
                            NeuralSupporting("Установлена · ${model.detail}")
                        } else {
                            NeuralSupporting(when {
                                installed.isNotEmpty() -> "Выберите одну из установленных сборок"
                                portraits -> "Установите модель, чтобы убирать фон с фото"
                                else -> "Скачайте подходящую сборку или импортируйте ZIP"
                            })
                        }
                        Button(onClick = { showBuilds = true }, shapes = ButtonDefaults.shapesFor(40.dp)) {
                            Text(if (model == null) "Выбрать модель" else "Все сборки")
                        }
                        runProgress?.let {
                            LinearProgressIndicator(progress = { it.toFloat() / 100 }, modifier = Modifier.fillMaxWidth())
                            NeuralSupporting("Обработка трека · $it%")
                        }
                        downloadProgress.forEach { NeuralDownloadProgress(it.first, it.second) }
                        downloadStatus?.let { NeuralSupporting(it) }
                    }
                }
                if (!recognition && model != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val manual = active == ULTRA_NAME || active == ECHORA_NAME
                        NeuralHeading(when {
                            portraits -> "Обработка портретов"
                            manual -> "Разметка по запросу"
                            else -> "Автоматическая разметка"
                        })
                        NeuralSupporting(when {
                            portraits -> "Настройте портреты на экране волны"
                            manual -> "Запустите разметку готового текста из меню трека"
                            else -> "Настройте разметку треков без LRC"
                        })
                        if (!manual) {
                            val checked = if (portraits) portraitEnabled else auto
                            val rowColor = MaterialTheme.colorScheme.surfaceContainerLow
                            SegmentedListItem(
                                checked = checked,
                                onCheckedChange = if (portraits) app::setArtistCutout else app::setSyllaAuto,
                                modifier = Modifier.semantics { role = Role.Switch },
                                shapes = ListItemDefaults.segmentedShapes(index = 0, count = 1),
                                colors = ListItemDefaults.colors(
                                    containerColor = rowColor,
                                    selectedContainerColor = rowColor,
                                    selectedContentColor = MaterialTheme.colorScheme.onSurface,
                                ),
                                trailingContent = { Switch(checked = checked, onCheckedChange = null) },
                            ) { Text(if (portraits) "Убирать фон" else "Размечать автоматически") }
                        }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    NeuralHeading("Результаты")
                    SegmentedListItem(
                        onClick = {
                            if (portraits) results = resultGroup else chooseResultGroup = true
                        },
                        shapes = ListItemDefaults.segmentedShapes(index = 0, count = 1),
                        leadingContent = { Icon(Ic.Library, null) },
                        supportingContent = {
                            Text(if (portraits) "Просмотр обработанных фото" else "Просмотр и удаление сохранённых текстов")
                        },
                    ) { Text(if (portraits) "Сохранённые портреты" else "Сохранённые тексты") }
                }
            }
        }
    }
    if (showBuilds) {
        ModalBottomSheet(
            onDismissRequest = { showBuilds = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            Column(
                Modifier.align(Alignment.CenterHorizontally).widthIn(max = 420.dp).fillMaxWidth()
                    .verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                if (downloadProgress.isNotEmpty() || downloadStatus != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        downloadProgress.forEach { NeuralDownloadProgress(it.first, it.second) }
                        downloadStatus?.let { NeuralSupporting(it) }
                    }
                }
                if (installed.isNotEmpty()) localModule()
                downloadModule()
            }
        }
    }
    if (chooseResultGroup) {
        ModalBottomSheet(onDismissRequest = { chooseResultGroup = false }) {
            Column(
                Modifier.align(Alignment.CenterHorizontally).widthIn(max = 420.dp).fillMaxWidth().padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NeuralHeading("Сохранённые тексты")
                NeuralSupporting("Выберите модель, чтобы посмотреть её результаты")
                val groups = if (recognition) listOf(resultGroup, NeuralResultGroup.Ultra)
                    else listOf(resultGroup, NeuralResultGroup.Ultra, NeuralResultGroup.Echora)
                groups.forEachIndexed { index, group ->
                    SegmentedListItem(
                        onClick = { chooseResultGroup = false; results = group },
                        shapes = ListItemDefaults.segmentedShapes(index = index, count = groups.size),
                    ) { Text(group.title) }
                }
            }
        }
    }
    results?.let { NeuralResultsSheet(app, it) { results = null } }
}

@Composable
private fun DownloadNeuralRow(
    title: String, accelerator: String, bytes: Long, enabled: Boolean, download: () -> Unit, importZip: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.large,
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            NeuralSupporting("$accelerator · ${neuralBuildSize(bytes)}")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = download, enabled = enabled) { Text("Скачать") }
                TextButton(onClick = importZip, enabled = enabled) { Text("Импорт ZIP") }
            }
        }
    }
}

@Composable
private fun DeleteNeuralBuild(name: String, enabled: Boolean, delete: () -> Unit) {
    var confirming by remember(name) { mutableStateOf(false) }
    TextButton(onClick = { confirming = true }, enabled = enabled) {
        Text("Удалить сборку", color = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else Color.Unspecified)
    }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("Удалить сборку?") },
            text = { Text("$name. Сборку можно будет скачать заново.") },
            confirmButton = {
                TextButton(onClick = {
                    confirming = false
                    delete()
                }, enabled = enabled) {
                    Text("Удалить", color = if (enabled) MaterialTheme.colorScheme.error else Color.Unspecified)
                }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text("Отмена") } },
        )
    }
}

@Composable
private fun NeuralDownloadProgress(received: Long, total: Long) {
    val known = total > 0L
    LinearProgressIndicator(progress = { if (known) (received.toFloat() / total).coerceIn(0f, 1f) else 0f }, modifier = Modifier.fillMaxWidth())
    Text(if (known) "${neuralBuildSize(received)} из ${neuralBuildSize(total)} · ${(received * 100 / total).toInt()}%" else "Загрузка модели…",
        style = MaterialTheme.typography.bodyMedium)
}

private fun neuralBuildSize(bytes: Long): String {
    val gigabytes = bytes >= 1_000_000_000L
    val unit = if (gigabytes) "ГБ" else "МБ"
    val divisor = if (gigabytes) 1_000_000_000.0 else 1_000_000.0
    val size = java.text.NumberFormat.getNumberInstance().apply {
        maximumFractionDigits = if (gigabytes) 2 else 0
    }.format(bytes / divisor)
    return "$size $unit"
}

@Composable
private fun BitPerfectSettings(app: YaApp, back: () -> Unit) {
    val guide = remember(app) { app.core.bitPerfectGuide() }
    Column(Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState()).padding(bottom = 120.dp)) {
        TopBar("Bit-perfect", back)
        Section("Звук после приложения", "Что происходит с потоком на пути до устройства.") {
            Text(guide.output, style = MaterialTheme.typography.bodyMedium)
        }
        for (section in guide.sections) {
            Section(section.title, section.description) {
                for (entry in section.entries) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(entry.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            entry.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun TrackProgressSettings(
    selected: TrackProgressStyle,
    select: (TrackProgressStyle) -> Unit,
    back: () -> Unit,
) {
    var demoPosition by remember { mutableFloatStateOf(0.72f) }
    Column(Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState()).padding(bottom = 120.dp)) {
        TopBar("Полоса прогресса трека", back)
        Column(Modifier.selectableGroup()) {
            Section("Стиль полосы", "Подвигайте любой образец, чтобы сравнить все стили. Выберите стиль нажатием на его название.") {
                for (style in TrackProgressStyle.entries) {
                    Column(
                        Modifier.fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth()
                                .heightIn(min = 40.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .selectable(selected = selected == style, role = Role.RadioButton, onClick = { select(style) }),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(style.label, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                            RadioButton(selected == style, onClick = null, modifier = Modifier.padding(vertical = 6.dp))
                        }
                        TrackProgressPreview(style, position = { demoPosition }, move = { demoPosition = it })
                    }
                }
            }
        }
    }
}

@Composable
private fun TrackProgressPreview(style: TrackProgressStyle, position: () -> Float, move: (Float) -> Unit) {
    var dragging by remember(style) { mutableStateOf(false) }
    val onMove by rememberUpdatedState(move)
    TrackProgress(
        style = style,
        fraction = position,
        playing = true,
        pressed = dragging,
        modifier = Modifier
            .semantics {
                contentDescription = "Образец «${style.label}»"
                progressBarRangeInfo = ProgressBarRangeInfo(position(), 0f..1f)
                setProgress {
                    onMove(it.coerceIn(0f, 1f))
                    true
                }
            }
            .pointerInput(style) {
                detectTapGestures { onMove((it.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)) }
            }
            .pointerInput(style) {
                detectHorizontalDragGestures(
                    onDragStart = {
                        dragging = true
                        onMove((it.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f))
                    },
                    onDragEnd = { dragging = false },
                    onDragCancel = { dragging = false },
                ) { change, _ ->
                    onMove((change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f))
                }
            },
    )
}

private val SMART_WINDOWS = listOf("Всегда", "Ночью", "Свои часы")

@Composable
private fun ProtocolSettings(app: YaApp, s: SettingsData, back: () -> Unit) {
    var pairing by rememberSaveable { mutableStateOf(false) }
    val lan = s.protocols.firstOrNull { it.id == "lan" }
    Column(Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState()).padding(bottom = 120.dp)) {
        TopBar("Протоколы", back)
        Section("Воспроизведение на устройствах", "Где искать плееры, на которые можно передать музыку.") {
            s.protocols.forEach { protocol ->
                key(protocol.id) {
                    val title = if (protocol.id == "lan") "Локальная сеть" else protocol.title
                    val hint = when {
                        protocol.enabled -> protocol.status.replaceFirstChar { it.uppercase() }
                        protocol.id == "lan" -> "Общий плеер между устройствами YaMusicRS"
                        else -> "Устройства аккаунта Яндекс Музыки"
                    }
                    Toggle(title, hint, protocol.enabled) { app.core.setProtocol(protocol.id, it) }
                }
            }
            if (lan?.enabled == true) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SubmenuRow("Устройства", "Сопряжение по отпечатку") { pairing = true }
            }
        }
    }
    if (pairing && lan?.enabled == true) {
        LanPairingSheet(app, s) { pairing = false }
    }
}

@Composable
private fun LanPairingSheet(app: YaApp, s: SettingsData, close: () -> Unit) {
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    ModalBottomSheet(
        onDismissRequest = close,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.extraLarge,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
                .padding(start = 16.dp, end = 16.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Устройства", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(horizontal = 8.dp))
            val fingerprint = s.lanFingerprint
            if (fingerprint != null) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Text("Отпечаток этого устройства", style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(fingerprint, style = MaterialTheme.typography.titleMedium,
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                    }
                }
            }
            if (s.lanDevices.isEmpty()) {
                Text(
                    "Открой этот экран на другом устройстве в той же сети.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(8.dp),
                )
            }
            s.lanDevices.forEach { device ->
                key(device.id) {
                    val status = when {
                        device.paired -> "Подключено"
                        !device.online -> "Вне сети"
                        device.trusted -> "Ждёт подтверждения"
                        else -> null
                    }
                    DeviceRow(Ic.Cast, device.name, status, selected = false, enabled = device.online || device.trusted) {
                        selectedId = device.id
                    }
                }
            }
        }
    }
    s.lanDevices.firstOrNull { it.id == selectedId }?.let { device ->
        AlertDialog(
            onDismissRequest = { selectedId = null },
            title = { Text(device.name.ifBlank { "Устройство" }) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (device.trusted) "Разорвать сопряжение?" else "Сверь этот отпечаток на другом устройстве.")
                    Text(device.fingerprint, style = MaterialTheme.typography.titleMedium,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                }
            },
            confirmButton = {
                FilledTonalButton(
                    onClick = {
                        app.core.setLanTrust(device.id, !device.trusted)
                        selectedId = null
                    },
                    enabled = device.online || device.trusted,
                ) { Text(if (device.trusted) "Забыть" else "Сопрячь") }
            },
            dismissButton = { TextButton(onClick = { selectedId = null }) { Text("Отмена") } },
        )
    }
}

@Composable
private fun SpectrumSettings(app: YaApp, s: SettingsData, back: () -> Unit) {
    Column(Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState()).padding(bottom = 120.dp)) {
        TopBar("Визуализация", back)
        Section("Фон плеера", "Что показывать за обложкой на экране трека.") {
            Group(null, when (s.visualizer) {
                "spectrum" -> "Столбики показывают частоты музыки: басы слева, верхние частоты справа."
                "both" -> "Столбики спектра поверх мягких пятен цвета обложки."
                else -> "Мягкие пятна цвета обложки."
            }) {
                val kinds = listOf("blob", "spectrum", "both")
                Segments(
                    listOf("Блоб", "Спектр", "Оба"),
                    kinds.indexOf(s.visualizer).coerceAtLeast(0),
                    { app.core.setVisualizer(kinds[it]) },
                    Modifier.fillMaxWidth(),
                )
            }
        }
        Section("Спектр", "Как столбики визуализации реагируют на музыку.") {
            var bars by remember(s.spectrumBars) { mutableFloatStateOf(s.spectrumBars.toFloat()) }
            Group("Столбики · ${bars.roundToInt()}", "Больше столбиков — уже частотные полосы и больше деталей.") {
                Slider(
                    bars,
                    { bars = it },
                    valueRange = 8f..32f,
                    steps = 23,
                    onValueChangeFinished = { app.core.setSpectrumBars(bars.roundToInt().toUByte()) },
                )
            }
            var smoothing by remember(s.spectrumSmoothing) { mutableFloatStateOf(s.spectrumSmoothing.toFloat()) }
            Group("Сглаживание · ${smoothing.roundToInt()}%", "Меньше — резче видны удары. Больше — столбики спадают плавнее.") {
                Slider(
                    smoothing,
                    { smoothing = it },
                    valueRange = 0f..90f,
                    steps = 17,
                    onValueChangeFinished = { app.core.setSpectrumSmoothing(smoothing.roundToInt().toUByte()) },
                )
            }
            Group(null, null) {
                Toggle("Авточувствительность", "Подстраивает высоту столбиков под громкость трека. Тихие записи выглядят живее.", s.spectrumAutosens) {
                    app.core.setSpectrumAutosens(it)
                }
            }
        }
    }
}

/** Офлайн-режим и докачка для офлайн-волны: подменю настроек. «Назад» — сверху и жестом. */
@Composable
private fun OfflineSettings(app: YaApp, s: SettingsData, back: () -> Unit) {
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopBar("Офлайн и докачка", back)
        var confirm by remember { mutableStateOf<Boolean?>(null) }
        confirm?.let { smartOnly ->
            AlertDialog(
                onDismissRequest = { confirm = null },
                title = { Text(if (smartOnly) "Удалить подобранное?" else "Удалить всё скачанное?") },
                text = {
                    Text(
                        if (smartOnly) "Исчезнут треки, которые Яндекс подобрал для офлайн-волны. Сыгранное и своё останется."
                        else "Все скачанные треки пропадут с телефона, без сети играть будет нечего. Они скачаются снова, когда вы их включите.",
                    )
                },
                confirmButton = { TextButton(onClick = { app.core.clearDownloads(smartOnly); confirm = null }) { Text("Удалить") } },
                dismissButton = { TextButton(onClick = { confirm = null }) { Text("Отмена") } },
            )
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 120.dp)) {
            Section("Скачанное", "Сколько места занимают треки и что можно удалить с телефона.") { Group(
                null,
                "${tracksWord(s.libraryTracks.toInt())}, ${"%.1f".format(s.libraryGb)} ГБ; из них подобрано для офлайн-волны ${"%.1f".format(s.smartUsedGb)} ГБ",
            ) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { confirm = true }, Modifier.fillMaxWidth(), enabled = s.smartUsedGb > 0f) { Text("Удалить подобранное") }
                    OutlinedButton(onClick = { confirm = false }, Modifier.fillMaxWidth(), enabled = s.libraryTracks > 0u) { Text("Удалить всё") }
                }
            } }
            Section(
                "Модель офлайн-волны",
                "По ней офлайн-волна выбирает треки из скачанного. Перекачайте, если волна без сети ведёт себя странно",
            ) {
                FilledTonalButton(
                    onClick = { app.core.redownloadOfflineModel() },
                    Modifier.fillMaxWidth(),
                    enabled = !s.offlineMode && s.libraryTracks >= 3u,
                ) { Text("Перекачать модель") }
            }
            Section("Что сохранять", "Какие треки оставлять для прослушивания без сети и сколько места отдать кешу.") {
                Group(null, null) {
                    Toggle(
                        "Сохранять всё сыгранное",
                        if (s.keepPlayed) "Каждый сыгранный трек остаётся на телефоне и играет без сети"
                        else "Насовсем — только «Мне нравится» и свои плейлисты; остальное сыгранное лежит во временном кеше",
                        s.keepPlayed,
                    ) { app.core.setKeepPlayed(it) }
                }
                androidx.compose.animation.AnimatedVisibility(!s.keepPlayed) {
                    Group("Кеш сыгранного", "Занято ${"%.1f".format(s.cacheUsedGb)} ГБ; давно не игранное удаляется само, когда места не хватает") {
                        Segments(
                            CACHE_LIMITS.map { if (it < 1f) "0,5 ГБ" else "${it.toInt()} ГБ" },
                            CACHE_LIMITS.indexOfFirst { it >= s.cacheLimitGb - 0.01f }.let { if (it < 0) CACHE_LIMITS.size - 1 else it },
                            { app.core.setCacheLimit(CACHE_LIMITS[it]) },
                            Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(12.dp))
                        OutlinedButton(onClick = { app.core.clearCache() }, enabled = s.cacheUsedGb > 0f) { Text("Очистить кеш") }
                    }
                }
            }
            Section("Режим", "Можно ограничить воспроизведение музыкой, уже скачанной на телефон.") { Group(null, null) {
                Toggle(
                    "Офлайн-режим",
                    if (s.offlineMode) "Включён — играет только скачанное: Коллекция, плейлисты и офлайн-волна"
                    else "Выключен — сеть используется как обычно; включите, чтобы слушать только скачанное",
                    s.offlineMode,
                ) { app.core.setOfflineMode(it) }
            } }
            Section("Докачка для офлайн-волны", "Заполняйте офлайн-волну рекомендациями, пока интернет доступен.") { Group(null, null) {
                Toggle(
                    "Докачивать для офлайн-волны",
                    if (s.smartDownload) "Яндекс подбирает треки для офлайн-волны, они тихо скачиваются. " +
                        "Подобранное, но не сыгранное, он может потом попросить удалить; своё не удаляется"
                    else "Выключена — для офлайн-волны будет только то, что вы уже скачали",
                    s.smartDownload,
                ) { app.core.setSmartDownload(it) }
            }
            androidx.compose.animation.AnimatedVisibility(s.smartDownload) {
                SettingsItems {
                    Group("Качество докачки", qualityHint(s.smartQuality, "Авто — как решит Яндекс по скорости сети") + ". Отдельно от качества стрима") {
                        Segments(QUALITIES.map { it.second }, QUALITIES.indexOfFirst { it.first == s.smartQuality }.coerceAtLeast(0), {
                            app.core.setSmartQuality(QUALITIES[it].first)
                        }, Modifier.fillMaxWidth())
                    }
                    Group("Место", "Сколько отдать подобранным трекам; занято ${"%.1f".format(s.smartUsedGb)} ГБ") {
                        Segments(
                            SMART_LIMITS.map { "${it.toInt()} ГБ" },
                            SMART_LIMITS.indexOfFirst { it >= s.smartLimitGb - 0.01f }.let { if (it < 0) SMART_LIMITS.size - 1 else it },
                            { app.core.setSmartLimit(SMART_LIMITS[it]) },
                            Modifier.fillMaxWidth(),
                        )
                    }
                    val from = s.smartFromHour.toInt()
                    val to = s.smartToHour.toInt()
                    val mode = when {
                        from == to -> 0
                        from == 1 && to == 7 -> 1
                        else -> 2
                    }
                    Group(
                        "Когда качать",
                        when (mode) {
                            0 -> "В любое время, как только Яндекс подберёт треки"
                            1 -> "С 1 до 7 ночи — пока телефон заряжается и не нужен"
                            else -> "С $from:00 до $to:00 по местному времени"
                        },
                    ) {
                        Segments(SMART_WINDOWS, mode, {
                            when (it) {
                                0 -> app.core.setSmartWindow(0u, 0u)
                                1 -> app.core.setSmartWindow(1u, 7u)
                                else -> if (mode != 2) app.core.setSmartWindow(22u, 8u)
                            }
                        }, Modifier.fillMaxWidth())
                        androidx.compose.animation.AnimatedVisibility(mode == 2) {
                            Column {
                                Spacer(Modifier.height(12.dp))
                                HourSlider("С", from) { app.core.setSmartWindow(it.toUByte(), to.toUByte()) }
                                HourSlider("До", to) { app.core.setSmartWindow(from.toUByte(), it.toUByte()) }
                            }
                        }
                    }
                    Group(null, null) {
                        Toggle("Только по Wi-Fi",
                            if (s.smartWifiOnly) "По мобильной сети не качаем — как в официальном приложении" else "Качаем и по мобильной сети — это тратит трафик",
                            s.smartWifiOnly,
                        ) {
                            app.core.setSmartWifiOnly(it)
                        }
                    }
                }
            } }
        }
    }
}

/** Час суток ползунком; отпустили — значение уходит в ядро. */
@Composable
private fun HourSlider(label: String, hour: Int, set: (Int) -> Unit) {
    var h by remember(hour) { mutableFloatStateOf(hour.toFloat()) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(32.dp), style = MaterialTheme.typography.labelLarge)
        Slider(h, { h = it.roundToInt().toFloat() }, Modifier.weight(1f), valueRange = 0f..23f, steps = 22,
            onValueChangeFinished = { set(h.toInt()) })
        Text("${h.toInt()}:00", Modifier.width(52.dp), textAlign = TextAlign.End, color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Bold)
    }
}

/** Пункт, открывающий подменю: заголовок, что там сейчас, стрелка. */
@Composable
private fun SubmenuRow(title: String, hint: String, open: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = open)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Icon(Ic.Back, null, Modifier.size(24.dp).graphicsLayer { rotationZ = 180f }, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Раздел настроек: подпись и один скруглённый контейнер, внутри пункты через равные промежутки. */
@Composable
private fun Section(title: String, description: String, content: @Composable () -> Unit) {
    Text(
        title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 32.dp, end = 24.dp, top = 20.dp, bottom = 3.dp),
    )
    Text(
        description,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 32.dp, end = 32.dp, bottom = 8.dp),
    )
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        SettingsItems(Modifier.fillMaxWidth().padding(20.dp), content)
    }
}

@Composable
private fun SettingsItems(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val style = LocalSettingsDivider.current
    val color = MaterialTheme.colorScheme.outlineVariant
    SubcomposeLayout(modifier) { constraints ->
        val itemConstraints = constraints.copy(minHeight = 0)
        val items = subcompose("items", content)
            .map { it.measure(itemConstraints) }
            .filter { it.height > 0 }
        val width = constraints.constrainWidth(items.maxOfOrNull { it.width } ?: 0)
        val gap = 22.dp.roundToPx()
        val gapCount = (items.size - 1).coerceAtLeast(0)
        val dividers = if (style == SettingsDivider.Space) emptyList() else List(gapCount) { index ->
            subcompose(index) {
                Canvas(Modifier) {
                    val y = size.height / 2
                    if (style == SettingsDivider.Line) {
                        drawLine(color, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
                    } else {
                        val step = 6.dp.toPx()
                        var x = step / 2
                        while (x <= size.width - step / 2) {
                            drawCircle(color, 1.dp.toPx(), Offset(x, y))
                            x += step
                        }
                    }
                }
            }.single().measure(Constraints.fixed(width, gap))
        }
        layout(width, constraints.constrainHeight(items.sumOf { it.height } + gapCount * gap)) {
            var y = 0
            items.forEachIndexed { index, item ->
                item.placeRelative(0, y)
                y += item.height
                dividers.getOrNull(index)?.placeRelative(0, y)
                y += gap
            }
        }
    }
}

/** Пункт внутри раздела: название, пояснение, затем сам элемент управления. */
@Composable
private fun Group(title: String?, hint: String?, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        title?.let { Text(it, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold) }
        hint?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(12.dp))
        }
        content()
    }
}

@Composable
private fun Toggle(title: String, hint: String, on: Boolean, set: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { set(!on) }, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            on, set,
            thumbContent = if (on) ({ Icon(Ic.Check, null, Modifier.size(SwitchDefaults.IconSize)) }) else null,
        )
    }
}

// ── меню трека ──────────────────────────────────────────────────────────────

/** Долгое нажатие на трек: в очередь, лайк, переходы к исполнителю, альбому, похожим. */
@Composable
fun TrackMenu(app: YaApp, nav: Nav) {
    val m = nav.menu ?: return
    val likes by app.likes.collectAsStateWithLifecycle()
    val lyr by app.lyrics.collectAsStateWithLifecycle()
    val player by app.state.collectAsStateWithLifecycle()
    val hasLyrics = lyr?.let { it.trackId == m.track.id && it.lyrics != null } == true
    val plainLyrics = lyr?.let { it.trackId == m.track.id && it.lyrics?.synced == false } == true
    val neural = neuralTaskSelection(app)
    val isCurrentTrack = player?.track?.id == m.track.id
    val liked = remember(likes, m.track.id) { likes.any { it.id == m.track.id } }
    val t = m.track
    val results by app.neuralLyricsResults.collectAsStateWithLifecycle()
    var confirmDelete by remember(t.id) { mutableStateOf(false) }
    LaunchedEffect(t.id) { app.core.requestNeuralLyricsResults(t.id) }
    ModalBottomSheet(
        onDismissRequest = { nav.menu = null },
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Row(Modifier.padding(horizontal = 24.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Art(app, t.thumb, Modifier.size(56.dp), corner = 16.dp)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(titleLine(t, MaterialTheme.colorScheme.onSurfaceVariant), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(t.artists, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (t.artistList.isNotEmpty()) {
                    Spacer(Modifier.width(12.dp))
                    AvatarStack(app, t.artistList, 36.dp, MaterialTheme.colorScheme.surfaceContainer, max = 3)
                }
            }
            Spacer(Modifier.height(8.dp))
            fun close() { nav.menu = null }
            if (m.source !is Source.Queue) {
                MenuItem(Ic.PlayNext, "Играть следующим") { app.core.enqueueFrom(m.source, m.index.toUInt(), true); close() }
                MenuItem(Ic.AddQueue, "Добавить в очередь") { app.core.enqueueFrom(m.source, m.index.toUInt(), false); close() }
            }
            MenuItem(if (liked) Ic.Heart else Ic.HeartOutline, if (liked) "Убрать из «Мне нравится»" else "Мне нравится") {
                app.core.likeFrom(m.source, m.index.toUInt()); close()
            }
            // Один пункт на всех: у нескольких исполнителей он открывает их список (подменю).
            when {
                t.artistList.size > 1 -> MenuItem(Ic.Person, "Исполнители") { nav.artistOf(t) }
                t.artistList.size == 1 -> t.artistList[0].let { a -> MenuItem(Ic.Person, a.name, lead = { Avatar(app, a, 36.dp) }) { nav.artist(a.id, a.name) } }
                t.artistId != null -> MenuItem(Ic.Person, t.artists) { nav.artist(t.artistId, t.artists) }
            }
            if (t.albumId != null) MenuItem(Ic.Album, t.album.ifEmpty { "Альбом" }) { nav.album(t.albumId, t.album) }
            MenuItem(Ic.Similar, "Похожие треки") { nav.similar(t) }
            MenuItem(Ic.Queue, "В плейлист") { close(); nav.toPlaylist = m }
            MenuItem(Ic.Download, "Сохранить файлом") { close(); nav.export = m }
            val ctx = androidx.compose.ui.platform.LocalContext.current
            MenuItem(Ic.Share, "Поделиться") {
                shareText(ctx, if (t.albumId != null) "/album/${t.albumId}/track/${t.id}" else "/track/${t.id}"); close()
            }
            if (hasLyrics) MenuItem(Ic.Lyrics, "Текст песни целиком") { close(); nav.lyrics = true }
            MenuItem(Ic.Lyrics, "Распознать текст", trailing = {
                Text(neural.recognition ?: "Модель не выбрана", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }) {
                app.transcribeLyrics(m.source, m.index.toUInt()); close()
            }
            if (plainLyrics && isCurrentTrack ||
                (neural.alignment == ULTRA_NAME || neural.alignment == ECHORA_NAME) && (!isCurrentTrack || hasLyrics)) {
                MenuItem(Ic.Lyrics, "Разметить текст", trailing = {
                    Text(neural.alignment ?: "Модель не выбрана", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }) {
                    app.alignLyrics(m.source, m.index.toUInt(), t.id); close()
                }
            }
            if (!results[t.id.substringBefore(':')].isNullOrEmpty()) {
                MenuItem(Ic.Close, "Удалить результаты моделей") { confirmDelete = true }
            }
            if (m.hidden) MenuItem(Ic.Dislike, "Вернуть в рекомендации") {
                app.core.undislikeFrom(m.source, m.index.toUInt()); app.undisliked.add(t.id); close()
            }
        }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Удалить результаты моделей?") },
            text = { Text("Распознанный текст и таймкоды трека «${t.title}» будут удалены с устройства для всех моделей.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    nav.menu = null
                    app.core.deleteAllNeuralLyrics(t.id)
                }) { Text("Удалить", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Отмена") } },
        )
    }
}

/** Форматы экспорта: (код ядра, название, пояснение). */
private val EXPORTS = listOf(
    Triple("flac", "FLAC", "Без потерь, как на сервере; самый большой"),
    Triple("mp3", "MP3 320", "Играет где угодно: магнитола, старый плеер"),
    Triple("aac", "AAC 256", "M4A — как «Высокое» качество"),
    Triple("small", "HE-AAC 64", "Самый маленький файл"),
    Triple("wav", "WAV", "Распакованный звук без сжатия — для монтажа"),
)

/** Сохранить трек обычным файлом в «Музыку» телефона: выбор формата. */
@Composable
fun ExportSheet(app: YaApp, nav: Nav) {
    val m = nav.export ?: return
    ModalBottomSheet(
        onDismissRequest = { nav.export = null },
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
    ) {
        Column(Modifier.padding(bottom = 24.dp)) {
            val mode by app.exportMode.collectAsStateWithLifecycle()
            val tree by app.exportTree.collectAsStateWithLifecycle()
            val where = when (mode) {
                EXPORT_ASK -> "Куда сохранить «${titleShort(m.track)}», спросит система, когда файл будет готов."
                EXPORT_FOLDER -> "«${titleShort(m.track)}» ляжет в ${app.treeLabel(tree) ?: "выбранную папку"}."
                else -> "«${titleShort(m.track)}» ляжет в Музыка/yamusicrs."
            }
            Column(Modifier.padding(horizontal = 24.dp, vertical = 8.dp)) {
                Text("Сохранить файлом", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Black)
                Text(
                    "$where Форматы берутся с сервера как есть, без пережатия; WAV — распаковка.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            EXPORTS.forEach { (code, name, hint) ->
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp).clip(RoundedCornerShape(20.dp)).clickable {
                        app.core.exportFrom(m.source, m.index.toUInt(), code)
                        nav.export = null
                    }.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(name, Modifier.width(104.dp), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary)
                    Text(hint, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** «Сохранить как» с именем и типом файла на каждый вызов (у CreateDocument тип один на контракт). */
private class SaveAs : androidx.activity.result.contract.ActivityResultContract<PendingSave, android.net.Uri?>() {
    override fun createIntent(context: android.content.Context, input: PendingSave) =
        android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(android.content.Intent.CATEGORY_OPENABLE)
            .setType(input.mime)
            .putExtra(android.content.Intent.EXTRA_TITLE, input.name)

    override fun parseResult(resultCode: Int, intent: android.content.Intent?) =
        intent?.data?.takeIf { resultCode == android.app.Activity.RESULT_OK }
}

/** Режим «спрашивать»: по одному системному окну на каждый готовый файл. */
@Composable
fun SaveAsHost(app: YaApp) {
    val queue by app.pendingSave.collectAsStateWithLifecycle()
    // Путь файла, для которого окно уже открыто: переживает поворот, окно не открывается дважды.
    var asking by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    val launcher = androidx.activity.compose.rememberLauncherForActivityResult(SaveAs()) { uri ->
        app.pendingSave.value.firstOrNull { it.path == asking }?.let { app.finishSave(it, uri) }
        asking = null
    }
    val next = queue.firstOrNull()
    LaunchedEffect(next, asking) {
        if (next != null && asking == null) {
            asking = next.path
            runCatching { launcher.launch(next) }.onFailure {
                ylog("окно «Сохранить как» не открылось: $it")
                app.finishSave(next, null)
                asking = null
            }
        }
    }
}

/** В какой свой плейлист положить трек; первой строкой — новый. */
@Composable
fun PlaylistPicker(app: YaApp, nav: Nav) {
    val m = nav.toPlaylist ?: return
    val (own, _) = app.playlists.collectAsStateWithLifecycle().value
    val mine = remember(own) { own.filter { it.mine } }
    var naming by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    ModalBottomSheet(
        onDismissRequest = { nav.toPlaylist = null },
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
    ) {
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            item {
                Text("В плейлист", Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Black)
            }
            item {
                AnimatedContent(naming, label = "newPlaylist") { typing ->
                    if (!typing) {
                        MenuItem(Ic.AddQueue, "Новый плейлист") { naming = true }
                    } else {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                name, { name = it }, Modifier.weight(1f), singleLine = true, shape = RoundedCornerShape(20.dp),
                                label = { Text("Название") },
                            )
                            Spacer(Modifier.width(10.dp))
                            Button(enabled = name.isNotBlank(), onClick = {
                                app.core.newPlaylistWith(m.source, m.index.toUInt(), name.trim())
                                nav.toPlaylist = null
                            }) { Text("Создать") }
                        }
                    }
                }
            }
            items(mine, key = { it.kind }) { pl ->
                MenuItem(Ic.Queue, pl.title, lead = { Art(app, pl.cover, Modifier.size(36.dp), corner = 10.dp) }) {
                    app.core.addToPlaylist(m.source, m.index.toUInt(), pl.kind, pl.title)
                    nav.toPlaylist = null
                }
            }
            if (mine.isEmpty()) item {
                Text("Своих плейлистов пока нет — создайте первый строкой выше", Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** У трека несколько исполнителей — к какому перейти. */
@Composable
fun ArtistPicker(app: YaApp, nav: Nav) {
    val list = nav.artists ?: return
    ModalBottomSheet(
        onDismissRequest = { nav.artists = null },
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
    ) {
        Column(Modifier.padding(bottom = 24.dp)) {
            Row(Modifier.padding(horizontal = 24.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Исполнители", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Black)
                AvatarStack(app, list, 40.dp, MaterialTheme.colorScheme.surfaceContainer, max = 4)
            }
            list.forEach { a -> MenuItem(Ic.Person, a.name, lead = { Avatar(app, a, 40.dp) }) { nav.artist(a.id, a.name) } }
        }
    }
}

/** Текст играющего трека целиком: выделяется пальцем, копируется кнопкой. */
@Composable
fun LyricsSheet(app: YaApp, nav: Nav) {
    if (!nav.lyrics) return
    val lyr by app.lyrics.collectAsStateWithLifecycle()
    val l = lyr?.lyrics
    if (l == null) {
        nav.lyrics = false
        return
    }
    val text = remember(l) { l.lines.joinToString("\n") { it.text } }
    val clip = androidx.compose.ui.platform.LocalClipboardManager.current
    var copied by remember(l) { mutableStateOf(false) }
    ModalBottomSheet(
        onDismissRequest = { nav.lyrics = false },
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 16.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Текст песни", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Black)
                FilledTonalButton(onClick = {
                    clip.setText(androidx.compose.ui.text.AnnotatedString(text))
                    copied = true
                }) { Text(if (copied) "Скопировано" else "Скопировать") }
            }
            androidx.compose.foundation.text.selection.SelectionContainer {
                Text(
                    text,
                    style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 26.sp),
                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                        .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 32.dp),
                )
            }
        }
    }
}

@Composable
private fun MenuItem(
    icon: ImageVector,
    text: String,
    lead: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp).clip(RoundedCornerShape(20.dp)).clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (lead != null) {
            Box(Modifier.size(24.dp).wrapContentSize(unbounded = true)) { lead() }
        } else {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(24.dp))
        }
        Spacer(Modifier.width(18.dp))
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (trailing != null) {
            Spacer(Modifier.width(10.dp))
            trailing()
        }
    }
}

// ── очередь (лист со сцены) ─────────────────────────────────────────────────

@Composable
fun QueueSheet(app: YaApp, nav: Nav, queuePos: Int?) {
    if (!nav.queue) return
    val q by app.queue.collectAsStateWithLifecycle()
    val now = LocalNow.current
    val (title, items) = q
    val list = androidx.compose.foundation.lazy.rememberLazyListState(((queuePos ?: 0) - 2).coerceAtLeast(0))
    ModalBottomSheet(
        onDismissRequest = { nav.queue = false },
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Header("Очередь", title) {}
        // Повтор трека и перемешивание — как r и s в TUI.
        val st by app.state.collectAsStateWithLifecycle()
        Row(Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(st?.repeatOne == true, { app.core.setRepeatOne(st?.repeatOne != true) }, { Text("Повтор трека") })
            FilterChip(st?.shuffle == true, { app.core.setShuffle(st?.shuffle != true) }, { Text("Вперемешку со следующего списка") })
        }
        if (items.isEmpty()) {
            Box(Modifier.fillMaxWidth().height(200.dp)) { Empty("Включите волну, альбом или плейлист — треки встанут сюда") }
            return@ModalBottomSheet
        }
        LazyColumn(Modifier.fillMaxWidth(), state = list, contentPadding = PaddingValues(bottom = 24.dp)) {
            itemsIndexed(items, contentType = { _, _ -> "track" }) { i, t ->
                TrackRow(
                    app, t, current = queuePos == i && now.id == t.id, playing = now.playing,
                    dim = queuePos?.let { i < it } == true,
                    onLongClick = if (st?.lanOutput == null) ({ nav.menu = MenuTarget(t, Source.Queue, i) }) else null,
                ) { app.core.playFrom(Source.Queue, i.toUInt()) }
            }
        }
    }
}

// ── Устройства и пульт ──────────────────────────────────────────────────────

private fun deviceIcon(kind: String) = when (kind) {
    "ANDROID", "IOS" -> Ic.Phone
    "WEB", "WEB_DESKTOP" -> Ic.Computer
    "SMART_SPEAKER" -> Ic.Speaker
    else -> Ic.Cast
}

/** Выбор устройства для общей сессии. */
@Composable
fun DevicesSheet(app: YaApp, nav: Nav, s: uniffi.yamusic_android.PlayerState, openProtocols: () -> Unit) {
    if (!nav.devices) return
    val st by app.settings.collectAsStateWithLifecycle()
    val paired = st?.lanDevices.orEmpty().filter { it.paired }
    val lanOutput = s.lanOutput
    val ynisonDevices = if (lanOutput == null) s.devices.filter { it.canPlay } else emptyList()
    val here = lanOutput == null && s.remote == null && ynisonDevices.none { it.active }
    val close = { nav.devices = false }
    ModalBottomSheet(
        onDismissRequest = close,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.extraLarge,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
                .padding(start = 16.dp, end = 16.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                "Слушать на…",
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.padding(start = 8.dp, top = 4.dp, bottom = 12.dp),
            )
            DeviceRow(Ic.Phone, "Этот телефон", if (here) "Выбрано" else null, here) {
                if (lanOutput != null) app.core.selectLanOutput(null)
                else if (!here) app.core.transfer("")
                close()
            }
            paired.forEach { device ->
                key(device.id) {
                    val active = lanOutput?.id == device.id
                    DeviceRow(Ic.Cast, device.name, if (active) "Выбрано" else null, active) {
                        if (!active) app.core.selectLanOutput(device.id)
                        close()
                    }
                }
            }
            ynisonDevices.forEach { device ->
                key(device.id) {
                    DeviceRow(deviceIcon(device.kind), device.title, if (device.active) "Выбрано" else "Ynison", device.active) {
                        if (!device.active) app.core.transfer(device.id)
                        close()
                    }
                }
            }
            if (paired.isEmpty() && ynisonDevices.isEmpty()) {
                TextButton(onClick = {
                    close()
                    openProtocols()
                }, modifier = Modifier.align(Alignment.End)) {
                    Text("Подключить устройство")
                }
            }
        }
    }
}

@Composable
private fun DeviceRow(
    icon: ImageVector,
    title: String,
    sub: String?,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val shape = MaterialTheme.shapes.large
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().semantics { this.selected = selected },
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        contentColor = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
        shape = shape,
    ) {
        Row(
            Modifier.heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, null, Modifier.size(24.dp))
            Column(Modifier.weight(1f)) {
                Text(title.ifBlank { "Устройство без имени" }, style = MaterialTheme.typography.titleMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                sub?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
            if (selected) Icon(Ic.Check, null, Modifier.size(20.dp))
        }
    }
}

/**
 * Пульт: музыка играет на другом устройстве — пилюля вместо мини-плеера. Обложка и название
 * оттуда, кнопки управляют им; тап — выбрать, где слушать.
 */
@Composable
fun RemotePill(app: YaApp, nav: Nav, r: uniffi.yamusic_android.RemoteNow) {
    // Позиция тикает от последнего ответа хаба.
    val clock = remember(r.positionMs, r.paused) { System.currentTimeMillis() }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(r.paused) {
        while (!r.paused) {
            kotlinx.coroutines.delay(500)
            now = System.currentTimeMillis()
        }
    }
    val pos = if (r.paused) r.positionMs.toLong() else r.positionMs.toLong() + (now - clock).coerceAtLeast(0)
    val frac = if (r.durationMs > 0u) (pos.toFloat() / r.durationMs.toFloat()).coerceIn(0f, 1f) else 0f
    val fill = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
    Surface(
        onClick = { nav.devices = true },
        shape = RoundedCornerShape(32.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shadowElevation = 12.dp,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Box {
            Box(Modifier.matchParentSize().drawBehindFill(frac, fill))
            Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(contentAlignment = Alignment.BottomEnd) {
                    Art(app, r.cover, Modifier.size(52.dp), corner = 24.dp)
                    Icon(Ic.Cast, null, tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp).clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(2.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(r.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("Играет на «${r.device}»", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (r.hasPrev) ShapeIconButton(Ic.Prev, "Назад", { app.core.remotePrev() }, size = 44.dp, container = Color.Transparent)
                PlayButton(!r.paused, 52.dp, onClick = { app.core.remotePlayPause() })
                if (r.hasNext) ShapeIconButton(Ic.Next, "Дальше", { app.core.remoteNext() }, size = 44.dp, container = Color.Transparent)
            }
        }
    }
}

private fun Modifier.drawBehindFill(frac: Float, color: Color) = this.then(
    Modifier.drawBehind { drawRect(color, size = androidx.compose.ui.geometry.Size(size.width * frac, size.height)) },
)
