package xyz.neodustry.yamusicrs

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import java.io.File
import java.net.URL
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.yamusic_android.Core
import uniffi.yamusic_android.CoreListener
import uniffi.yamusic_android.GigaOutput
import uniffi.yamusic_android.LyricsData
import uniffi.yamusic_android.Source
import uniffi.yamusic_android.Page
import uniffi.yamusic_android.PlayerState
import uniffi.yamusic_android.PlaylistItem
import uniffi.yamusic_android.SettingsData
import uniffi.yamusic_android.SyllaOutput
import uniffi.yamusic_android.ToastAction
import uniffi.yamusic_android.TrackItem
import uniffi.yamusic_android.UpcomingItem
import uniffi.yamusic_android.WavePreset

/** Сообщение поверх экрана: ошибка или то, что иначе не видно (экспорт); `action` — кнопка. */
data class UiToast(val text: String, val error: Boolean, val action: ToastAction? = null, val id: Long = System.nanoTime())

/** Режимы «Сохранить файлом» (см. [YaApp.exportMode]). */
const val EXPORT_MUSIC = "music"
const val EXPORT_FOLDER = "folder"
const val EXPORT_ASK = "ask"

/** Экспортированный файл во временной папке ждёт окна «Сохранить как». */
data class PendingSave(val path: String, val name: String, val mime: String)

/** Текст играющего трека: `lyrics == null` — текста нет. */
data class TrackLyrics(val trackId: String, val lyrics: LyricsData?)

/** Строка в общий лог (logcat + файл …/files/logs/yamusicrs.log, его adb читает всегда). */
fun ylog(text: String) {
    android.util.Log.i("yamusicrs", text)
    YaApp.instance?.takeIf { it.ready }?.core?.log(text)
}

internal val SYLLA_VARIANTS = listOf(NeuralVariant.SyllaSingle, NeuralVariant.SyllaBatch, NeuralVariant.SyllaCpu, NeuralVariant.SyllaGpu)

/** Ядро на весь процесс: его делят экран и медиасервис. Колбэки приходят из потока движка. */
class YaApp : Application(), CoreListener {
    internal val deletingNeuralModel = MutableStateFlow(false)
    val artistCutoutEnabled = MutableStateFlow(false)
    val artistCutoutDownload = MutableStateFlow<Pair<Long, Long>?>(null)
    internal val artistAccelerator = MutableStateFlow(defaultAccelerator())
    internal val artistModel = MutableStateFlow(NeuralVariant.Modnet)
    internal val tensorPackageDownload = MutableStateFlow<Pair<NeuralVariant, Pair<Long, Long>>?>(null)
    internal val ppReady = MutableStateFlow(false)
    internal val echoraReady = MutableStateFlow(false)
    internal val preferEchora = MutableStateFlow(false)
    private val echoraPackage by lazy {
        TensorModelPackage(this, "echora-kara-g4", "echora-g4-assets.json",
            "https://huggingface.co/MichaaAI/echora-kara-300m-litert-g4/resolve/c4002b35ce0a131238335319126aeddfccc20b61/echora-kara-g4.zip")
    }
    private val echoraRunner by lazy { EchoraKara(this, echoraPackage) }
    internal val echoraBytes get() = echoraPackage.bytes
    internal val ppMattingBytes get() = artistCutout.ppWeights.bytes

    private val artistCutout by lazy { ArtistCutout(this) }

    internal fun selectArtistAccelerator(accelerator: NeuralAccelerator) {
        if (deletingNeuralModel.value || artistCutoutDownload.value != null ||
            NeuralVariant.Modnet.unavailableReason(accelerator) != null) return
        artistAccelerator.value = accelerator
        artistModel.value = NeuralVariant.Modnet
        prefs().edit().putString("artist_accelerator", accelerator.name).remove("artist_pp_matting").apply()
    }

    internal fun selectPpMatting() {
        if (deletingNeuralModel.value || artistCutoutDownload.value != null ||
            tensorPackageDownload.value != null || !ppReady.value) return
        artistModel.value = NeuralVariant.PpMatting
        prefs().edit().putBoolean("artist_pp_matting", true).apply()
    }

    private fun useEchoraAlignment() = echoraReady.value && preferEchora.value

    internal fun selectEchora() {
        if (!echoraReady.value || deletingNeuralModel.value || ultraProgress.value != null ||
            syllaProgress.value != null || syllaDownloading.value || ultraImport.value != null ||
            tensorPackageDownload.value != null) return
        preferEchora.value = true
        prefs().edit().putBoolean("alignment_echora", true).apply()
        syncAutoAlignment()
    }

    internal fun installTensorPackage(variant: NeuralVariant, uri: android.net.Uri? = null) {
        if (!tensorG4Supported || deletingNeuralModel.value || tensorPackageDownload.value != null) return
        val pack = if (variant == NeuralVariant.Echora) echoraPackage else artistCutout.ppWeights
        if (pack.installed()) return
        tensorPackageDownload.value = variant to (0L to pack.bytes)
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    pack.install(uri) { tensorPackageDownload.value = variant to (it to pack.bytes) }
                }
                (if (variant == NeuralVariant.Echora) echoraReady else ppReady).value = true
                toast.value = UiToast("${variant.title} установлена", false)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                toast.value = UiToast("Не удалось установить ${variant.title}: ${e.message}", true)
            } finally {
                tensorPackageDownload.value = null
            }
        }
    }

    internal fun deleteTensorPackage(variant: NeuralVariant) {
        if (deletingNeuralModel.value || tensorPackageDownload.value != null ||
            (variant == NeuralVariant.Echora && ultraProgress.value != null)) return
        deletingNeuralModel.value = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (variant == NeuralVariant.Echora) {
                        synchronized(echoraRunner) { echoraPackage.delete() }
                    } else {
                        artistCutout.deletePpMatting()
                    }
                }
                if (variant == NeuralVariant.Echora) {
                    echoraReady.value = false
                    preferEchora.value = false
                    prefs().edit().remove("alignment_echora").apply()
                } else {
                    ppReady.value = false
                    if (artistModel.value == NeuralVariant.PpMatting) {
                        artistModel.value = NeuralVariant.Modnet
                        prefs().edit().remove("artist_pp_matting").apply()
                        if (!artistCutout.weights(artistAccelerator.value).installed()) {
                            artistCutoutEnabled.value = false
                        }
                    }
                }
                toast.value = UiToast("Сборка удалена", false)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                toast.value = UiToast("Не удалось удалить сборку: ${e.message}", true)
            } finally {
                deletingNeuralModel.value = false
                if (variant == NeuralVariant.Echora) syncAutoAlignment()
            }
        }
    }

    internal fun downloadArtistCutout(accelerator: NeuralAccelerator) = installArtistCutout(accelerator, null)

    internal fun importArtistCutout(accelerator: NeuralAccelerator, archive: android.net.Uri) =
        installArtistCutout(accelerator, archive)

    private fun installArtistCutout(accelerator: NeuralAccelerator, archive: android.net.Uri?) {
        if (deletingNeuralModel.value || artistCutoutDownload.value != null ||
            NeuralVariant.Modnet.unavailableReason(accelerator) != null) return
        val weights = artistCutout.weights(accelerator)
        if (weights.installed()) return
        artistCutoutDownload.value = 0L to weights.size
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val progress = { bytes: Long -> artistCutoutDownload.value = bytes to weights.size }
                    installWeights(weights, archive, progress)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                toast.value = UiToast("Не удалось установить MODNet: ${e.message}", true)
            } finally {
                artistCutoutDownload.value = null
            }
        }
    }

    fun setArtistCutout(enabled: Boolean) {
        if (deletingNeuralModel.value || artistCutoutDownload.value != null || tensorPackageDownload.value != null) return
        val installed = if (artistModel.value == NeuralVariant.PpMatting) ppReady.value
            else artistCutout.weights(artistAccelerator.value).installed()
        artistCutoutEnabled.value = enabled && installed
        prefs().edit().putBoolean("artist_cutout", enabled).apply()
    }

    internal suspend fun cutoutArtist(
        artistId: String, name: String, url: String, image: android.graphics.Bitmap, accelerator: NeuralAccelerator,
        model: NeuralVariant,
    ): android.graphics.Bitmap = artistCutout.render(artistId, name, url, image, accelerator, model)

    internal val neuralPortraits get() = artistCutout.portraits

    internal fun deleteNeuralPortrait(key: String) {
        scope.launch {
            try {
                artistCutout.deletePortrait(key)
                toast.value = UiToast("Портрет удалён", false)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                toast.value = UiToast(e.message ?: "Не удалось удалить портрет", true)
            }
        }
    }

    private val gigaAm by lazy { GigaAm(this) }
    private val ultraModel by lazy { UltraModel(this) }
    private val ultraRunner by lazy { UltraRunner(this, ultraModel) }
    internal val ultraReady = MutableStateFlow(false)
    internal val preferUltraRecognition = MutableStateFlow(false)
    internal val preferUltraAlignment = MutableStateFlow(false)

    private fun useUltraRecognition() = ultraReady.value && (preferUltraRecognition.value || !gigaReady.value)
    private fun useUltraAlignment() = ultraReady.value && (preferUltraAlignment.value || !syllaAotReady.value)

    internal fun chooseRecognition(ultra: Boolean, accelerator: NeuralAccelerator) {
        if (deletingNeuralModel.value || gigaDownload.value != null || gigaProgress.value != null || ultraProgress.value != null) return
        if (ultra) {
            if (!ultraReady.value) return
        } else {
            if (NeuralVariant.GigaCtc.unavailableReason(accelerator) != null || !gigaAm.weights(accelerator).installed()) return
            selectGigaAccelerator(accelerator)
        }
        preferUltraRecognition.value = ultra
        prefs().edit().putBoolean("recognition_ultra", ultra).apply()
    }

    internal fun chooseAlignment(ultra: Boolean, variant: NeuralVariant) {
        if (deletingNeuralModel.value || syllaDownloading.value || syllaProgress.value != null || ultraProgress.value != null) return
        if (ultra) {
            if (!ultraReady.value) return
        } else {
            if (variant !in SYLLA_VARIANTS || variant.unavailableReason(variant.accelerators.single()) != null ||
                syllaModels.installedBuild(variant) == null) return
            selectSyllaVariant(variant)
        }
        preferUltraAlignment.value = ultra
        preferEchora.value = false
        prefs().edit().putBoolean("alignment_ultra", ultra).remove("alignment_echora").apply()
        syncAutoAlignment()
        scheduleAutoAlignment()
    }

    private fun syncAutoAlignment() {
        if (ready) {
            val echora = useEchoraAlignment()
            core.preferEchoraKara(echora)
            core.setSyllaAuto(syllaAuto.value && syllaAotReady.value && !useUltraAlignment() && !echora)
        }
    }
    internal val ultraBytes get() = ultraModel.bytes
    internal val ultraImport = MutableStateFlow<Long?>(null)
    internal val ultraProgress = MutableStateFlow<UInt?>(null)

    internal fun importUltra(uri: android.net.Uri) = installUltra(uri)

    internal fun downloadUltra() = installUltra(null)

    private fun installUltra(uri: android.net.Uri?) {
        if (ultraImport.value != null || ultraProgress.value != null) return
        ultraImport.value = 0L
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (uri == null) ultraModel.download { ultraImport.value = it }
                    else ultraModel.install(uri) { ultraImport.value = it }
                }
                toast.value = UiToast("Parakeet Ultra установлен", false)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                toast.value = UiToast(e.message ?: "Не удалось установить Parakeet Ultra", true)
            } finally {
                ultraReady.value = ultraModel.installed()
                syncAutoAlignment()
                ultraImport.value = null
            }
        }
    }

    internal fun deleteUltra() {
        if (ultraImport.value != null || ultraProgress.value != null || deletingNeuralModel.value) return
        deletingNeuralModel.value = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { ultraModel.delete() }
                toast.value = UiToast("Сборка удалена", false)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                toast.value = UiToast(e.message ?: "Не удалось удалить Parakeet Ultra", true)
            } finally {
                ultraReady.value = ultraModel.installed()
                syncAutoAlignment()
                deletingNeuralModel.value = false
            }
        }
    }

    internal fun runUltraFrom(source: Source, index: UInt, align: Boolean) {
        if (!ultraReady.value || ultraImport.value != null || deletingNeuralModel.value || ultraProgress.value != null) return
        core.runParakeetUltra(source, index, align)
    }
    internal val gigaAccelerator = MutableStateFlow(defaultAccelerator())
    val gigaReady = MutableStateFlow(false)
    val gigaDownload = MutableStateFlow<Pair<Long, Long>?>(null)
    val gigaProgress = MutableStateFlow<UInt?>(null)
    val syllaProgress = MutableStateFlow<UInt?>(null)
    val neuralLyricsResults = MutableStateFlow<Map<String, Set<uniffi.yamusic_android.NeuralLyricsKind>>>(emptyMap())
    internal val neuralCatalogVersion = MutableStateFlow(0L)
    internal val neuralTrackCatalog = MutableStateFlow<Pair<ULong, List<uniffi.yamusic_android.NeuralTrackResult>>?>(null)
    internal val neuralTrackPreview = MutableStateFlow<Pair<ULong, LyricsData?>?>(null)
    internal fun gigaBuildFiles() = NeuralVariant.GigaCtc.accelerators.associateWith {
        gigaAm.weights(it).buildFiles()
    }

    internal fun portraitBuildFiles() = NeuralVariant.Modnet.accelerators.associateWith {
        artistCutout.weights(it).buildFiles()
    }

    internal fun syllaBuildFiles() = syllaModels.buildFiles()

    internal fun deleteNeuralModel(variant: NeuralVariant, accelerator: NeuralAccelerator) {
        if (deletingNeuralModel.value) return
        val busy = when (variant) {
            NeuralVariant.GigaCtc -> gigaDownload.value != null || gigaProgress.value != null
            NeuralVariant.Modnet -> artistCutoutDownload.value != null
            else -> syllaDownloading.value || syllaProgress.value != null
        }
        if (busy) return
        val isSylla = variant in SYLLA_VARIANTS
        deletingNeuralModel.value = true
        if (isSylla && ready) core.setSyllaAuto(false)
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    when (variant) {
                        NeuralVariant.GigaCtc -> gigaAm.delete(accelerator)
                        NeuralVariant.Modnet -> artistCutout.delete(accelerator)
                        else -> synchronized(syllaRunner) { syllaModels.delete(variant) }
                    }
                }
                toast.value = UiToast("Сборка удалена", false)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                toast.value = UiToast("Не удалось удалить сборку: ${e.message}", true)
            } finally {
                try {
                    when (variant) {
                        NeuralVariant.GigaCtc -> gigaReady.value = gigaAm.weights(gigaAccelerator.value).installed()
                        NeuralVariant.Modnet -> if (artistModel.value == NeuralVariant.Modnet &&
                            !artistCutout.weights(artistAccelerator.value).installed()) {
                            artistCutoutEnabled.value = false
                            prefs().edit().putBoolean("artist_cutout", false).apply()
                        }
                        else -> {
                            syllaDownloadStatus.value = null
                            refreshSyllaModelStatus()
                        }
                    }
                } finally {
                    deletingNeuralModel.value = false
                    if (isSylla) syncAutoAlignment()
                }
            }
        }
    }

    private val syllaRunner by lazy { SyllaRunner(this) }
    internal val syllaVariant = MutableStateFlow(if (tensorG4Supported) NeuralVariant.SyllaSingle else NeuralVariant.SyllaCpu)
    private val syllaModels by lazy {
        val manifests = listOf("sylla-g4-single-window.json", "sylla-g4-batch-four.json", "sylla-cpu.json", "sylla-gpu.json")
            .associate { filename ->
                val manifest = assets.open(filename).bufferedReader().use { SyllaModels.Manifest(it.readText()) }
                manifest.variant to manifest
            }
        SyllaModels(File(filesDir, "models/sylla-600m-litert-g4"), manifests)
    }
    private val lyricsLock = Any()
    private var preparedLyrics: TrackLyrics? = null
    val state = MutableStateFlow<PlayerState?>(null)
    val likes = MutableStateFlow<List<TrackItem>>(emptyList())
    val queue = MutableStateFlow<Pair<String, List<TrackItem>>>("" to emptyList())
    val wheel = MutableStateFlow<List<WavePreset>>(emptyList())
    val lyrics = MutableStateFlow<TrackLyrics?>(null)
    /** Ответы на открытые страницы по id; нет ключа — ещё грузится. */
    val pages = MutableStateFlow<Map<ULong, Page>>(emptyMap())
    /** Свои плейлисты и «Настроили для вас». */
    val playlists = MutableStateFlow<Pair<List<PlaylistItem>, List<PlaylistItem>>>(emptyList<PlaylistItem>() to emptyList())
    val settings = MutableStateFlow<SettingsData?>(null)
    val syllaAotReady = MutableStateFlow(false)
    val syllaModelVersion = MutableStateFlow<Int?>(null)
    val syllaDownloadStatus = MutableStateFlow<String?>(null)
    val syllaDownloadProgress = MutableStateFlow<Pair<Long, Long>?>(null)
    val syllaDownloading = MutableStateFlow(false)
    val syllaAuto = MutableStateFlow(false)
    val lyricWordHighlight = MutableStateFlow(true)
    /** Исполнитель играющего трека: фото и ближайший концерт (для экрана волны). */
    val artist = MutableStateFlow<uniffi.yamusic_android.ArtistCard?>(null)
    /** Страница «Новые релизы» вкладки «Новинки» (запрашивается один раз). */
    var releasesId by androidx.compose.runtime.mutableStateOf<ULong?>(null)
    /** Палитра под обложку играющего трека, как тема TUI. */
    val palette = MutableStateFlow(Pal.Default)

    /** Что показать поверх экрана (см. [UiToast]). */
    val toast = MutableStateFlow<UiToast?>(null)

    /** Идёт обновление по жесту «потянуть вниз». */
    var refreshing by androidx.compose.runtime.mutableStateOf(false)
        private set

    /**
     * Пресейвы, о которых знаем: полный список из «Новинок», карточки исполнителей и свои нажатия.
     * Отсюда «Ждёте» и колокольчики — пресейв на любой вкладке сразу виден на остальных.
     */
    val presaves = MutableStateFlow<Map<String, UpcomingItem>>(emptyMap())

    fun setPresave(u: UpcomingItem, on: Boolean) {
        presaves.update { if (on) it + (u.id to u.copy(presaved = true)) else it - u.id }
        core.setPresave(u.id, u.title, on)
        ReleaseAlarms.set(this, u, on)
    }

    /** Сохранённые чужие плейлисты (вкладка «Плейлисты»). */
    var savedId by androidx.compose.runtime.mutableStateOf<ULong?>(null)

    /** Треки, возвращённые в рекомендации со страницы «Скрытые треки» (пропадают из неё сразу). */
    val undisliked = androidx.compose.runtime.mutableStateListOf<String>()

    /** Альбомы в коллекции (вкладка «Плейлисты»). */
    var albumsId by androidx.compose.runtime.mutableStateOf<ULong?>(null)

    /** Страница любимых исполнителей (вкладка «Коллекция»). */
    var artistsId by androidx.compose.runtime.mutableStateOf<ULong?>(null)

    /**
     * Потянули вниз: лайки, плейлисты, подборки, пресеты волны, новинки и исполнители перечитываются
     * с сервера. Старое остаётся на экране, пока не придёт новое.
     */
    fun refresh() {
        if (refreshing) return
        refreshing = true
        core.refresh()
        val (oldReleases, oldArtists) = releasesId to artistsId
        val oldAlbums = albumsId
        val oldSaved = savedId
        if (oldSaved != null) savedId = core.likedPlaylists()
        if (oldReleases != null) releasesId = core.releases()
        if (oldArtists != null) artistsId = core.likedArtists()
        if (oldAlbums != null) albumsId = core.likedAlbums()
        scope.launch {
            // Индикатор держится, пока не пришли новые страницы (но не меньше 0,6 с и не больше 6 с).
            val t0 = System.currentTimeMillis()
            kotlinx.coroutines.withTimeoutOrNull(6000) {
                pages.first { p ->
                    (releasesId == oldReleases || releasesId in p) && (artistsId == oldArtists || artistsId in p) &&
                        (albumsId == oldAlbums || albumsId in p) && (savedId == oldSaved || savedId in p)
                }
            }
            kotlinx.coroutines.delay((600 - (System.currentTimeMillis() - t0)).coerceAtLeast(0))
            // Прежние страницы закрываем, когда новые уже на экране: список не мигает пустым.
            if (oldReleases != null && oldReleases != releasesId) closePage(oldReleases)
            if (oldArtists != null && oldArtists != artistsId) closePage(oldArtists)
            if (oldAlbums != null && oldAlbums != albumsId) closePage(oldAlbums)
            if (oldSaved != null && oldSaved != savedId) closePage(oldSaved)
            refreshing = false
        }
    }

    /** Фото исполнителей, доспрошенные у ядра (id → адрес); у кого нет — не попадают. */
    val artistPhotos = androidx.compose.runtime.mutableStateMapOf<String, String>()
    private val askedPhotos = HashSet<String>()

    /** Спросить фото тех, кого ещё не спрашивали. */
    fun askPhotos(ids: List<String>) {
        val fresh = synchronized(askedPhotos) { ids.filter { it.isNotEmpty() && askedPhotos.add(it) } }
        if (fresh.isNotEmpty()) core.requestArtistPhotos(fresh)
    }

    /** id скачанных треков (без суффикса альбома). */
    var downloaded by androidx.compose.runtime.mutableStateOf<Set<String>>(emptySet())
    internal val collectionDownload = MutableStateFlow<uniffi.yamusic_android.CollectionDownload?>(null)

    override fun onDownloaded(ids: List<String>) {
        downloaded = ids.toHashSet()
    }

    override fun onBulkDownload(progress: uniffi.yamusic_android.CollectionDownload?) {
        collectionDownload.value = progress
    }

    fun isDownloaded(id: String) = id.substringBefore(':') in downloaded

    override fun onArtistPhoto(id: String, photo: String?) {
        if (photo != null) artistPhotos[id] = photo
    }

    lateinit var core: Core
        private set

    internal val ready get() = ::core.isInitialized

    companion object {
        @Volatile
        var instance: YaApp? = null
            private set
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Обложки и миниатюры в памяти: четверть кучи (48–192 МБ) — листание не выталкивает соседей. */
    private val covers = object : LruCache<String, Bitmap>(
        maxOf(48L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 4).coerceAtMost(192L * 1024 * 1024).toInt(),
    ) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    /**
     * Тип сети и оценка канала — ядру для качества «Авто» (их же шлёт мобильный клиент)
     * и для докачки «только по Wi-Fi». Ethernet и прочее сервер видит как Wi-Fi, как у официального.
     */
    private fun watchNetwork() {
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return
        cm.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) {
                val kind = when {
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
                    else -> "other"
                }
                val kbps = caps.linkDownstreamBandwidthKbps.takeIf { it > 0 } ?: -1
                core.setNetwork(kind, kbps)
            }

            override fun onLost(network: android.net.Network) {
                core.setNetwork("none", -1)
            }
        })
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        val music = getExternalFilesDir("music") ?: File(filesDir, "music")
        val name = listOf(android.os.Build.MANUFACTURER, android.os.Build.MODEL)
            .filter { it.isNotBlank() }.distinct().joinToString(" ")
            .replaceFirstChar { it.uppercase() }
        // Палитра прошлого запуска — сразу: тема не перекрашивается на глазах, пока грузится обложка.
        loadPalette()?.let { palette.value = it }
        loadExportPrefs()
        artistAccelerator.value = readAccelerator("artist_accelerator", NeuralVariant.Modnet)
        ppReady.value = tensorG4Supported && artistCutout.ppWeights.installed()
        echoraReady.value = tensorG4Supported && echoraPackage.installed()
        if (ppReady.value && prefs().getBoolean("artist_pp_matting", false)) artistModel.value = NeuralVariant.PpMatting
        preferEchora.value = prefs().getBoolean("alignment_echora", false)
        gigaAccelerator.value = readAccelerator("giga_accelerator", NeuralVariant.GigaCtc)
        gigaReady.value = gigaAm.weights(gigaAccelerator.value).installed()
        preferUltraRecognition.value = prefs().getBoolean("recognition_ultra", false)
        preferUltraAlignment.value = prefs().getBoolean("alignment_ultra", false)
        ultraReady.value = tensorG4Supported && ultraModel.installed()
        if (prefs().getBoolean("artist_cutout", false)) setArtistCutout(true)
        syllaAuto.value = prefs().getBoolean("lyric_alignment_auto", false)
        lyricWordHighlight.value = prefs().getBoolean("lyric_word_highlight", true)
        val currentVariant = prefs().getString("sylla_variant", null)
        NeuralVariant.entries.find { it.name == currentVariant && it in SYLLA_VARIANTS }?.let {
            if (it.unavailableReason(it.accelerators.single()) == null) syllaVariant.value = it
        }
        refreshSyllaModelStatus()
        core = Core(filesDir.absolutePath, cacheDir.absolutePath, music.absolutePath, name, this)
        syncAutoAlignment()
        watchNetwork()
        scope.launch {
            state.map { it?.track?.cover }.distinctUntilChanged().collectLatest { url ->
                val bmp = url?.let { cover(it) } ?: return@collectLatest
                val pal = withContext(Dispatchers.Default) { Pal.from(bmp) }
                palette.value = pal
                savePalette(pal)
            }
        }
        scope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(8000)
            trimCovers()
        }
    }

    private fun prefs() = getSharedPreferences("ui", MODE_PRIVATE)

    private fun defaultAccelerator() = if (tensorG4Supported) NeuralAccelerator.Tpu else NeuralAccelerator.Cpu

    private fun readAccelerator(key: String, model: NeuralVariant): NeuralAccelerator {
        val stored = prefs().getString(key, null)
        return NeuralAccelerator.entries.find { it.name == stored && model.unavailableReason(it) == null }
            ?: defaultAccelerator()
    }

    private fun refreshSyllaModelStatus(): SyllaModels.Manifest? {
        val installed = syllaModels.selectInstalled(syllaVariant.value)
        syllaAotReady.value = installed != null
        syllaModelVersion.value = installed?.version
        return installed
    }

    internal fun selectSyllaVariant(variant: NeuralVariant) {
        if (deletingNeuralModel.value || syllaDownloading.value || syllaProgress.value != null || variant !in SYLLA_VARIANTS ||
            variant.unavailableReason(variant.accelerators.single()) != null) return
        syllaVariant.value = variant
        prefs().edit().putString("sylla_variant", variant.name).apply()
        syllaDownloadStatus.value = null
        runCatching { refreshSyllaModelStatus() }.onFailure {
            syllaAotReady.value = false
            syllaModelVersion.value = null
            syllaDownloadStatus.value = it.message
        }
        syncAutoAlignment()
    }

    internal fun downloadSyllaModel(variant: NeuralVariant) = installSyllaModel(variant, null)

    internal fun importSyllaModel(variant: NeuralVariant, archive: android.net.Uri) = installSyllaModel(variant, archive)

    private fun installSyllaModel(variant: NeuralVariant, archive: android.net.Uri?) {
        if (deletingNeuralModel.value || syllaDownloading.value ||
            variant !in SYLLA_VARIANTS || variant.unavailableReason(variant.accelerators.single()) != null) return
        syllaDownloadProgress.value = null
        syllaDownloading.value = true
        syllaDownloadStatus.value = "Проверка сборки…"
        scope.launch {
            try {
                val current = syllaVariant.value == variant
                val updated = withContext(Dispatchers.IO) {
                    val progress = { downloaded: Long, total: Long -> syllaDownloadProgress.value = downloaded to total }
                    if (archive == null) {
                        val installed = syllaModels.installedBuild(variant)
                        val model = syllaModels.latest(variant)
                        if (model.version <= (installed?.version ?: 0)) return@withContext false
                        syllaModels.install(model, activateAfter = current, progress)
                    } else {
                        openNeuralZip(archive).use { syllaModels.importZip(variant, it, activateAfter = current, progress) }
                    }
                    true
                }
                if (current) refreshSyllaModelStatus()
                syllaDownloadStatus.value = if (updated) "Модель установлена" else "Установлена последняя версия"
                syncAutoAlignment()
                if (updated && current) scheduleAutoAlignment()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                syllaDownloadStatus.value = "Не удалось установить Sylla: ${e.message ?: "неизвестная ошибка"}"
            } finally {
                syllaDownloading.value = false
            }
        }
    }

    internal fun setSyllaAuto(enabled: Boolean) {
        if (deletingNeuralModel.value) return
        syllaAuto.value = enabled
        prefs().edit().putBoolean("lyric_alignment_auto", enabled).apply()
        if (ready) {
            syncAutoAlignment()
            if (enabled) scheduleAutoAlignment()
        }
    }

    private fun scheduleAutoAlignment() {
        if (deletingNeuralModel.value || !syllaAuto.value || !syllaAotReady.value || !ready || useUltraAlignment() || useEchoraAlignment()) return
        val current = state.value ?: return
        current.track?.let { core.autoAlignLyrics(it.id, false) }
        val nextIndex = current.queuePos?.toInt()?.plus(1) ?: return
        queue.value.second.getOrNull(nextIndex)?.let { core.autoAlignLyrics(it.id, true) }
    }

    internal fun setLyricWordHighlight(enabled: Boolean) {
        lyricWordHighlight.value = enabled
        prefs().edit().putBoolean("lyric_word_highlight", enabled).apply()
    }

    internal fun selectGigaAccelerator(accelerator: NeuralAccelerator) {
        if (deletingNeuralModel.value || gigaDownload.value != null || gigaProgress.value != null ||
            NeuralVariant.GigaCtc.unavailableReason(accelerator) != null) return
        gigaAccelerator.value = accelerator
        gigaReady.value = gigaAm.weights(accelerator).installed()
        prefs().edit().putString("giga_accelerator", accelerator.name).apply()
    }

    private fun openNeuralZip(uri: android.net.Uri) =
        checkNotNull(contentResolver.openInputStream(uri)) { "Не удалось открыть ZIP" }

    private fun installWeights(weights: NeuralModelFile, archive: android.net.Uri?, progress: (Long) -> Unit) {
        if (archive == null) weights.download(progress)
        else openNeuralZip(archive).use { weights.importZip(it, progress) }
    }

    internal fun downloadGiga(accelerator: NeuralAccelerator) = installGiga(accelerator, null)

    internal fun importGiga(accelerator: NeuralAccelerator, archive: android.net.Uri) = installGiga(accelerator, archive)

    private fun installGiga(accelerator: NeuralAccelerator, archive: android.net.Uri?) {
        if (deletingNeuralModel.value || NeuralVariant.GigaCtc.unavailableReason(accelerator) != null ||
            gigaDownload.value != null) return
        val weights = gigaAm.weights(accelerator)
        if (weights.installed()) return
        gigaDownload.value = 0L to weights.size
        scope.launch {
            try {
                withContext(Dispatchers.IO) { installWeights(weights, archive) { gigaDownload.value = it to weights.size } }
                gigaReady.value = gigaAm.weights(gigaAccelerator.value).installed()
                toast.value = UiToast("Модель GigaAM установлена", false)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                toast.value = UiToast("Не удалось установить GigaAM: ${e.message}", true)
            } finally {
                gigaDownload.value = null
            }
        }
    }

    internal fun transcribeLyrics(source: Source, index: UInt) {
        if (deletingNeuralModel.value) return
        if (useUltraRecognition()) {
            runUltraFrom(source, index, align = false)
            return
        }
        val accelerator = gigaAccelerator.value
        if (!gigaReady.value) {
            toast.value = UiToast("Выберите установленную модель в разделе «Распознавание»", true)
            return
        }
        core.transcribeLyrics(source, index, accelerator == NeuralAccelerator.Tpu)
    }

    internal fun alignLyrics(source: Source, index: UInt, trackId: String) {
        if (deletingNeuralModel.value) return
        if (useEchoraAlignment()) {
            core.runEchoraKara(source, index)
            return
        }
        if (useUltraAlignment()) {
            runUltraFrom(source, index, align = true)
            return
        }
        if (!syllaAotReady.value) {
            toast.value = UiToast("Выберите установленную модель в разделе «Разметка»", true)
            return
        }
        core.alignLyrics(trackId)
    }

    private val progressStyle by lazy {
        val saved = prefs().getString("track_progress_style", null)
        androidx.compose.runtime.mutableStateOf(
            TrackProgressStyle.entries.firstOrNull { it.name == saved } ?: TrackProgressStyle.Wave,
        )
    }

    internal fun trackProgressStyle(): TrackProgressStyle = progressStyle.value

    internal fun setTrackProgressStyle(style: TrackProgressStyle) {
        progressStyle.value = style
        prefs().edit().putString("track_progress_style", style.name).apply()
    }

    private val divider by lazy {
        val saved = prefs().getString("settings_divider", null)
        androidx.compose.runtime.mutableStateOf(
            SettingsDivider.entries.firstOrNull { it.name == saved } ?: SettingsDivider.Space,
        )
    }

    internal fun settingsDivider(): SettingsDivider = divider.value

    internal fun setSettingsDivider(value: SettingsDivider) {
        divider.value = value
        prefs().edit().putString("settings_divider", value.name).apply()
    }

    /** Обложка анонса во всю высоту карточки, без отступа (настройка «Вид»). */
    private val flushState by lazy { androidx.compose.runtime.mutableStateOf(prefs().getBoolean("flush_covers", false)) }
    fun flushCovers(): Boolean = flushState.value

    /** Компактная шапка альбома и плейлиста (настройка «Вид»). */
    private val compactState by lazy { androidx.compose.runtime.mutableStateOf(prefs().getBoolean("compact_header", false)) }
    fun compactHeader(): Boolean = compactState.value
    fun setCompactHeader(on: Boolean) {
        compactState.value = on
        prefs().edit().putBoolean("compact_header", on).apply()
    }
    fun setFlushCovers(on: Boolean) {
        flushState.value = on
        prefs().edit().putBoolean("flush_covers", on).apply()
    }

    private fun savePalette(p: Pal) {
        val ints = (listOf(p.accent, p.accent2, p.surface) + p.blob).joinToString(",") { it.value.toString() }
        prefs().edit().putString("palette", ints).apply()
    }

    private fun loadPalette(): Pal? = runCatching {
        val v = prefs().getString("palette", null)?.split(',')?.map { androidx.compose.ui.graphics.Color(it.toULong()) } ?: return null
        if (v.size < 4) null else Pal(v[0], v[1], v[2], v.drop(3))
    }.getOrNull()

    override fun onState(state: PlayerState) {
        synchronized(lyricsLock) {
            this.state.value = state
            preparedLyrics?.takeIf { it.trackId == state.track?.id }?.let {
                lyrics.value = it
                preparedLyrics = null
            }
        }
    }

    override fun onLikes(likes: List<TrackItem>) {
        this.likes.value = likes
    }

    override fun onQueue(title: String, items: List<TrackItem>) {
        queue.value = title to items
    }

    /**
     * Обычные сообщения ядра («качество такое-то», «в очередь») на телефоне и так видны на экране —
     * они идут в лог. Показываем то, чего иначе не узнать: ошибки и сообщения с кнопкой.
     */
    override fun onToast(text: String, error: Boolean, action: ToastAction?) {
        if (error) android.util.Log.w("yamusicrs", text) else android.util.Log.i("yamusicrs", text)
        // Значки Nerd Font из сообщений TUI в шрифте телефона — пустые квадраты.
        val clean = text.filterNot { it in '\uE000'..'\uF8FF' }.trim()
        // «Продолжаем с того же места» при каждом запуске — шум: трек и так стоит в мини-плеере.
        if (action == ToastAction.RESUME && !error) return
        if (clean.isNotEmpty()) toast.value = UiToast(clean, error, action)
    }

    fun say(text: String, error: Boolean = false) {
        toast.value = UiToast(text, error)
    }

    /**
     * Экспорт готов: ядро положило файл во временную папку, переносим в общую «Музыку»
     * (Music/yamusicrs) — оттуда его видят плееры, файловый менеджер и компьютер по USB.
     */
    override fun onExported(path: String, name: String) {
        if (exportMode.value == EXPORT_ASK) {
            // Окно «Сохранить как» откроет интерфейс (ему нужна активность), см. SaveAsHost.
            pendingSave.update { it + PendingSave(path, name, mimeOf(name)) }
            return
        }
        val tree = exportTree.value?.takeIf { exportMode.value == EXPORT_FOLDER }
        scope.launch(Dispatchers.IO) {
            val src = File(path)
            val where = runCatching { if (tree != null) toTree(src, name, android.net.Uri.parse(tree)) else publish(src, name) }
            src.delete()
            where.fold(
                { say("Сохранено: $it") },
                { e -> ylog("экспорт не перенёсся: $e"); say("Не удалось сохранить «$name»: ${e.message}", error = true) },
            )
        }
    }

    /** Куда кладётся «Сохранить файлом»: в «Музыку», в выбранную папку или спрашивать каждый раз. */
    val exportMode = MutableStateFlow(EXPORT_MUSIC)
    /** Папка (URI дерева SAF с постоянным доступом) для режима [EXPORT_FOLDER]. */
    val exportTree = MutableStateFlow<String?>(null)
    /** Готовые файлы ждут, пока пользователь выберет, куда их сохранить (по одному окну). */
    val pendingSave = MutableStateFlow<List<PendingSave>>(emptyList())

    private fun loadExportPrefs() {
        exportMode.value = prefs().getString("export_mode", EXPORT_MUSIC) ?: EXPORT_MUSIC
        exportTree.value = prefs().getString("export_tree", null)
    }

    fun setExportMode(mode: String) {
        exportMode.value = mode
        prefs().edit().putString("export_mode", mode).apply()
    }

    /** Папка выбрана в системном окне: закрепляем доступ к ней между запусками. */
    fun setExportTree(uri: android.net.Uri) {
        val flags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { contentResolver.takePersistableUriPermission(uri, flags) }
        exportTree.value?.takeIf { it != uri.toString() }?.let { old ->
            runCatching { contentResolver.releasePersistableUriPermission(android.net.Uri.parse(old), flags) }
        }
        exportTree.value = uri.toString()
        prefs().edit().putString("export_tree", uri.toString()).putString("export_mode", EXPORT_FOLDER).apply()
        exportMode.value = EXPORT_FOLDER
    }

    /** Ответ окна «Сохранить как»: `null` — отменили. */
    fun finishSave(p: PendingSave, dst: android.net.Uri?) {
        pendingSave.update { it - p }
        scope.launch(Dispatchers.IO) {
            val src = File(p.path)
            if (dst == null) {
                src.delete()
                say("Сохранение отменено")
                return@launch
            }
            val r = runCatching {
                contentResolver.openOutputStream(dst, "wt").use { out -> src.inputStream().use { it.copyTo(out ?: error("нет доступа на запись")) } }
            }
            src.delete()
            r.fold(
                { say("Сохранено: ${p.name}") },
                { e -> ylog("экспорт не записался: $e"); say("Не удалось сохранить «${p.name}»: ${e.message}", error = true) },
            )
        }
    }

    /** Человеческое имя папки из URI дерева: «primary:Music/Rips» → «Music/Rips». */
    fun treeLabel(tree: String?): String? = tree?.let {
        runCatching {
            val id = android.provider.DocumentsContract.getTreeDocumentId(android.net.Uri.parse(it))
            val (vol, rel) = id.substringBefore(':') to id.substringAfter(':', "")
            when {
                vol == "primary" -> rel.ifEmpty { "Память телефона" }
                rel.isEmpty() -> vol
                else -> "$vol/$rel"
            }
        }.getOrNull()
    }

    private fun toTree(src: File, name: String, tree: android.net.Uri): String {
        val parent = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, android.provider.DocumentsContract.getTreeDocumentId(tree))
        val doc = android.provider.DocumentsContract.createDocument(contentResolver, parent, mimeOf(name), name)
            ?: error("папка не приняла файл — выберите её заново в настройках")
        try {
            contentResolver.openOutputStream(doc).use { out -> src.inputStream().use { it.copyTo(out ?: error("нет доступа на запись")) } }
        } catch (e: Exception) {
            runCatching { android.provider.DocumentsContract.deleteDocument(contentResolver, doc) }
            throw e
        }
        return "${treeLabel(tree.toString()) ?: "папка"}/$name"
    }

    private fun mimeOf(name: String) = when (name.substringAfterLast('.').lowercase()) {
        "flac" -> "audio/flac"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "wav" -> "audio/x-wav"
        else -> "audio/aac"
    }

    private fun publish(src: File, name: String): String {
        if (android.os.Build.VERSION.SDK_INT < 29) {
            // До Android 10 в общую «Музыку» без разрешения не попасть — кладём в свою папку на накопителе.
            val dir = File(getExternalFilesDir(null), "export").apply { mkdirs() }
            src.copyTo(File(dir, name), overwrite = true)
            return "Android/data/$packageName/files/export/$name"
        }
        val mime = mimeOf(name)
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Audio.Media.DISPLAY_NAME, name)
            put(android.provider.MediaStore.Audio.Media.MIME_TYPE, mime)
            put(android.provider.MediaStore.Audio.Media.RELATIVE_PATH, "Music/yamusicrs")
            put(android.provider.MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val col = android.provider.MediaStore.Audio.Media.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = contentResolver.insert(col, values) ?: error("хранилище не приняло файл")
        try {
            contentResolver.openOutputStream(uri).use { out -> src.inputStream().use { it.copyTo(out ?: error("нет доступа на запись")) } }
            contentResolver.update(uri, android.content.ContentValues().apply { put(android.provider.MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
        return "Музыка/yamusicrs/$name"
    }

    override fun onWheel(presets: List<WavePreset>) {
        wheel.value = presets
    }

    override fun onLyrics(trackId: String, lyrics: LyricsData?) {
        synchronized(lyricsLock) {
            if (state.value?.track?.id != trackId) {
                if (preparedLyrics?.trackId != trackId) preparedLyrics = TrackLyrics(trackId, lyrics)
                return
            }
            val shown = this.lyrics.value
            if (shown?.trackId == trackId && shown.lyrics?.synced == true && lyrics?.synced != true) return
            this.lyrics.value = TrackLyrics(trackId, lyrics)
        }
    }

    override fun onPreparedLyrics(trackId: String, lyrics: LyricsData?) {
        synchronized(lyricsLock) {
            if (lyrics == null) {
                val baseId = trackId.substringBefore(':')
                if (preparedLyrics?.trackId?.substringBefore(':') == baseId) preparedLyrics = null
                if (this.lyrics.value?.trackId?.substringBefore(':') == baseId) this.lyrics.value = null
                return
            }
            val result = TrackLyrics(trackId, lyrics)
            if (state.value?.track?.id == trackId) this.lyrics.value = result
            else preparedLyrics = result
        }
    }

    override fun onNeuralLyricsResults(trackId: String, kinds: List<uniffi.yamusic_android.NeuralLyricsKind>) {
        val baseId = trackId.substringBefore(':')
        val results = kinds.toSet()
        neuralLyricsResults.update { current ->
            if (results.isEmpty()) current - baseId else current + (baseId to results)
        }
        neuralCatalogVersion.update { it + 1 }
    }

    override fun onNeuralTrackCatalog(request: ULong, results: List<uniffi.yamusic_android.NeuralTrackResult>) {
        neuralTrackCatalog.update { current -> if (current != null && current.first > request) current else request to results }
    }

    override fun onNeuralTrackPreview(request: ULong, result: LyricsData?) {
        neuralTrackPreview.update { current -> if (current != null && current.first > request) current else request to result }
    }

    override fun onUltraProgress(progress: UInt?) {
        ultraProgress.value = progress
    }

    override fun runUltra(
        audioPath: String, metadata: uniffi.yamusic_android.UltraMetadata, reference: LyricsData?, align: Boolean,
    ): GigaOutput {
        // Ultra calls back into Rust repeatedly. Running those nested JNA callbacks on the
        // Rust-created CoreListener callback thread makes ART abort when JNA detaches it.
        val task = FutureTask {
            try {
                GigaOutput(ultraRunner.run(audioPath, metadata, reference, align) { ultraProgress.value = it }, null)
            } catch (e: Exception) {
                GigaOutput(null, e.message ?: e::class.java.simpleName)
            } catch (e: LinkageError) {
                GigaOutput(null, "Не удалось загрузить Android-рантайм Parakeet Ultra")
            }
        }
        Thread(task, "parakeet-ultra").apply {
            isDaemon = true
            start()
        }
        return try {
            task.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            GigaOutput(null, "Обработка Parakeet Ultra прервана")
        } catch (e: ExecutionException) {
            val cause = e.cause ?: e
            GigaOutput(null, cause.message ?: cause::class.java.simpleName)
        }
    }

    override fun runEchora(audioPath: String, reference: LyricsData): GigaOutput = try {
        GigaOutput(echoraRunner.align(audioPath, reference) { ultraProgress.value = it }, null)
    } catch (e: Exception) {
        GigaOutput(null, e.message ?: e::class.java.simpleName)
    } catch (e: LinkageError) {
        GigaOutput(null, "Не удалось загрузить Android-рантайм Echora Kara")
    }

    override fun onSyllaProgress(progress: UInt?) {
        syllaProgress.value = progress
    }

    override fun runGiga(audioPath: String, useTpu: Boolean): GigaOutput = try {
        val accelerator = if (useTpu) NeuralAccelerator.Tpu else NeuralAccelerator.Cpu
        GigaOutput(gigaAm.transcribe(audioPath, accelerator) { gigaProgress.value = it }, null)
    } catch (e: Exception) {
        GigaOutput(null, e.message ?: e::class.java.simpleName)
    } catch (e: LinkageError) {
        GigaOutput(null, "Не удалось загрузить Android-рантайм GigaAM")
    }

    override fun onGigaProgress(progress: UInt?) {
        gigaProgress.value = progress
    }

    override fun runSylla(modelDir: String, features: ByteArray): SyllaOutput =
        runCatching { SyllaOutput(syllaRunner.run(modelDir, features) { syllaProgress.value = it }, null) }
            .getOrElse {
                val message = it.message ?: it::class.java.simpleName
                ylog("Sylla LiteRT: $message")
                SyllaOutput(ByteArray(0), message)
            }

    override fun onPage(id: ULong, page: Page) {
        pages.update { it + (id to page) }
        // Пресейвы — в будильники уведомлений о выходе.
        when (page) {
            is Page.Albums -> if (id == releasesId) {
                presaves.value = page.upcoming.associateBy { it.id }
                ReleaseAlarms.sync(this, page.upcoming)
            }
            is Page.Artist -> page.upcoming?.let { u ->
                presaves.update { if (u.presaved) it + (u.id to u) else it - u.id }
                ReleaseAlarms.set(this, u, u.presaved)
            }
            else -> {}
        }
    }

    override fun onPlaylists(own: List<PlaylistItem>, personal: List<PlaylistItem>) {
        playlists.value = own to personal
    }

    override fun onArtist(card: uniffi.yamusic_android.ArtistCard) {
        artist.value = card
    }

    private val lanMulticastLock by lazy {
        getSystemService(android.net.wifi.WifiManager::class.java)?.createMulticastLock("yamusicrs-lan")
            ?.apply { setReferenceCounted(false) }
    }

    override fun onSettings(settings: SettingsData) {
        this.settings.value = settings
        lanMulticastLock?.let { lock ->
            val listening = settings.lanFingerprint != null
            if (listening && !lock.isHeld) lock.acquire()
            if (!listening && lock.isHeld) lock.release()
        }
        Viz.core = core
        Viz.kind = settings.visualizer
    }

    /** Страница больше не нужна: забыть и ответ, и треки в ядре. */
    fun closePage(id: ULong) {
        core.closePage(id)
        pages.update { it - id }
    }

    private val coverDir by lazy { File(cacheDir, "covers").apply { mkdirs() } }

    /** Идущие загрузки: десять строк с одной обложкой — один запрос. */
    private val loading = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Deferred<Bitmap?>>()

    private fun coverFile(url: String): File {
        val h = java.security.MessageDigest.getInstance("SHA-1").digest(url.toByteArray())
        return File(coverDir, h.joinToString("") { "%02x".format(it) })
    }

    /**
     * Картинка по https: из памяти, с диска или из сети. На диске (cache/covers) она переживает
     * перезапуск — при старте обложки и палитра есть сразу, и без сети тоже.
     */
    suspend fun cover(url: String): Bitmap? {
        covers.get(url)?.let { return it }
        // Загрузка живёт в области приложения: строку пролистали — картинка всё равно доедет в кеш.
        val job = loading.getOrPut(url) {
            scope.async(Dispatchers.IO) {
                val f = coverFile(url)
                val bmp = f.takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path) }?.also { f.setLastModified(System.currentTimeMillis()) }
                    ?: runCatching {
                        val bytes = URL(url).openConnection().apply { connectTimeout = 10_000; readTimeout = 15_000 }
                            .getInputStream().use { it.readBytes() }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.also {
                            val tmp = File(coverDir, f.name + ".part")
                            tmp.writeBytes(bytes)
                            tmp.renameTo(f)
                        }
                    }.getOrNull()
                if (bmp != null) covers.put(url, bmp)
                bmp
            }.also { j -> j.invokeOnCompletion { loading.remove(url, j) } }
        }
        return job.await()
    }

    /** Кеш обложек на диске — не больше 200 МБ: давно не открывавшиеся удаляются. */
    private fun trimCovers() {
        val files = coverDir.listFiles()?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= 200L * 1024 * 1024) break
            total -= f.length()
            f.delete()
        }
    }

    fun cached(url: String?): Bitmap? = url?.let { covers.get(it) }
}
