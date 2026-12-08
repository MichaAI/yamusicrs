package xyz.neodustry.yamusicrs

import android.os.Build
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.never
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import uniffi.yamusic_android.Core
import uniffi.yamusic_android.NeuralLyricsKind
import uniffi.yamusic_android.Source
import uniffi.yamusic_android.TrackItem

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = android.app.Application::class, qualifiers = "w400dp-h900dp-xhdpi")
class NeuralTaskSettingsTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun recognitionSeparatesInstalledSelectionFromModelAcquisition() {
        val (app, preferUltra) = recognitionApp()
        rule.setContent {
            YaTheme(Pal.Default) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    NeuralTaskSettings(app, SettingsPage.NeuralRecognition) {}
                }
            }
        }
        rule.onNodeWithText("Активная модель").assertIsDisplayed()
        rule.onNodeWithText("GigaAM").assertIsDisplayed()
        rule.onNodeWithText("Загрузка и импорт").assertDoesNotExist()
        rule.onRoot().shot("neural_recognition")
        rule.onNodeWithText("Все сборки").performClick()
        rule.onNodeWithText("На устройстве").assertIsDisplayed()
        rule.onNodeWithText("Загрузка и импорт").assertIsDisplayed()
        rule.onNodeWithText("Parakeet Ultra").performClick()
        verify(app).chooseRecognition(true, NeuralAccelerator.Cpu)
        rule.runOnIdle { preferUltra.value = true }
        rule.onNodeWithText("Скачать").performClick()
        verify(app).downloadGiga(NeuralAccelerator.Tpu)
    }

    @Test
    fun sceneTrackMenuCanDeleteAllResultsForAQueuedTrack() {
        val (app, _) = recognitionApp()
        val core = mock(Core::class.java)
        val results = MutableStateFlow<Map<String, Set<NeuralLyricsKind>>>(emptyMap())
        `when`(app.core).thenReturn(core)
        `when`(app.likes).thenReturn(MutableStateFlow(emptyList()))
        `when`(app.lyrics).thenReturn(MutableStateFlow(null))
        `when`(app.state).thenReturn(MutableStateFlow(null))
        `when`(app.neuralLyricsResults).thenReturn(results)
        val track = TrackItem(
            id = "42:17", title = "Я буду драться", version = "", artists = "ксюшенька.",
            album = "", cover = null, thumb = null, durationMs = 120_000uL, available = true,
            albumId = null, artistId = null, artistList = emptyList(), explicit = false,
        )
        val nav = Nav(app).apply {
            stage = true
            menu = MenuTarget(track, Source.Queue, 1)
        }
        rule.setContent { YaTheme(Pal.Default) { TrackMenu(app, nav) } }
        verify(core).requestNeuralLyricsResults(track.id)
        rule.onNodeWithText("Удалить результаты моделей").assertDoesNotExist()
        rule.runOnIdle { results.value = mapOf("42" to setOf(NeuralLyricsKind.ULTRA_ALIGNMENT)) }
        val deleteItem = rule.onNodeWithText("Удалить результаты моделей")
        rule.onNode(hasScrollAction()).performTouchInput { swipeUp(startY = 220f, endY = -360f) }
        deleteItem.performScrollTo().assertIsDisplayed().performClick()
        rule.onNode(isDialog() and hasAnyDescendant(hasText("Удалить результаты моделей?")))
            .assertIsDisplayed().shot("track_lyrics_delete")
        rule.onNodeWithText("Отмена").performClick()
        verify(core, never()).deleteAllNeuralLyrics(track.id)
        rule.onNodeWithText("Удалить результаты моделей").performClick()
        rule.onNodeWithText("Удалить").performClick()
        verify(core).deleteAllNeuralLyrics(track.id)
    }

    @Test
    @Config(qualifiers = "w1280dp-h900dp-xhdpi")
    fun wideSettingsKeepTasksVisibleBesideTheSelectedModel() {
        val (app, _) = recognitionApp()
        val page = mutableStateOf(SettingsPage.Neural)
        val width = mutableStateOf(1240.dp)
        rule.setContent {
            YaTheme(Pal.Default) {
                Surface(
                    Modifier.width(width.value).fillMaxHeight().testTag("neural-settings"),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    NeuralSettings(app, page.value) { page.value = it }
                }
            }
        }
        rule.onNodeWithText("Выберите задачу").assertIsDisplayed()
        rule.onNodeWithText("Распознавание текста").performClick()
        rule.onNodeWithText("Активная модель").assertIsDisplayed()
        rule.onNodeWithText("Разметка текста").assertIsDisplayed()
        rule.onNodeWithText("Портреты исполнителей").assertIsDisplayed()
        rule.onNodeWithTag("neural-settings").shot("neural_recognition_large")
        rule.runOnIdle { width.value = 1000.dp }
        rule.onNodeWithText("Разметка текста").assertIsDisplayed()
        rule.onNodeWithTag("neural-settings").shot("neural_recognition_expanded")
        rule.runOnIdle { width.value = 700.dp }
        rule.onNodeWithText("Активная модель").assertIsDisplayed()
        rule.onNodeWithText("Разметка текста").assertDoesNotExist()
        rule.onNodeWithTag("neural-settings").shot("neural_recognition_medium")
    }

    @Test
    fun tensorModelsCanBeSelectedForTheirOwnTasks() {
        val (app, _) = recognitionApp()
        val echora = MutableStateFlow(false)
        val portrait = MutableStateFlow(NeuralVariant.Modnet)
        val page = mutableStateOf(SettingsPage.NeuralAlignment)
        `when`(app.echoraReady).thenReturn(MutableStateFlow(true))
        `when`(app.echoraBytes).thenReturn(1_009_000_000L)
        `when`(app.preferEchora).thenReturn(echora)
        `when`(app.ppReady).thenReturn(MutableStateFlow(true))
        `when`(app.ppMattingBytes).thenReturn(21_100_000L)
        `when`(app.artistModel).thenReturn(portrait)
        rule.setContent {
            YaTheme(Pal.Default) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    androidx.compose.runtime.key(page.value) {
                        NeuralTaskSettings(app, page.value) {}
                    }
                }
            }
        }
        rule.onNodeWithText("Все сборки").performClick()
        rule.onNodeWithText("Echora Kara").performClick()
        verify(app).selectEchora()
        rule.runOnIdle {
            echora.value = true
            page.value = SettingsPage.NeuralPortraits
        }
        rule.onNodeWithText("Выбрать модель").performClick()
        rule.onNodeWithText("PP-MattingV2").performClick()
        verify(app).selectPpMatting()
        rule.runOnIdle {
            portrait.value = NeuralVariant.PpMatting
            page.value = SettingsPage.NeuralAlignment
        }
        rule.onNodeWithText("Echora Kara").assertIsDisplayed()
        rule.onRoot().shot("neural_echora")
        rule.runOnIdle { page.value = SettingsPage.NeuralPortraits }
        rule.onNodeWithText("PP-MattingV2").assertIsDisplayed()
        rule.onRoot().shot("neural_pp_matting")
    }

    private fun recognitionApp(): Pair<YaApp, MutableStateFlow<Boolean>> {
        ReflectionHelpers.setStaticField(Build::class.java, "SOC_MODEL", "Tensor G4")
        val app = mock(YaApp::class.java)
        `when`(app.deletingNeuralModel).thenReturn(MutableStateFlow(false))
        `when`(app.ultraReady).thenReturn(MutableStateFlow(true))
        `when`(app.ultraImport).thenReturn(MutableStateFlow(null))
        `when`(app.ultraProgress).thenReturn(MutableStateFlow(null))
        `when`(app.ultraBytes).thenReturn(1_229_000_000L)
        val preferUltra = MutableStateFlow(false)
        `when`(app.preferUltraRecognition).thenReturn(preferUltra)
        `when`(app.preferUltraAlignment).thenReturn(MutableStateFlow(false))
        `when`(app.gigaReady).thenReturn(MutableStateFlow(true))
        `when`(app.gigaAccelerator).thenReturn(MutableStateFlow(NeuralAccelerator.Cpu))
        `when`(app.gigaDownload).thenReturn(MutableStateFlow(null))
        `when`(app.gigaProgress).thenReturn(MutableStateFlow(null))
        `when`(app.gigaBuildFiles()).thenReturn(mapOf(
            NeuralAccelerator.Cpu to NeuralBuildFiles(247_000_000, true),
            NeuralAccelerator.Tpu to NeuralBuildFiles(491_000_000, false),
        ))
        `when`(app.syllaAotReady).thenReturn(MutableStateFlow(false))
        `when`(app.syllaVariant).thenReturn(MutableStateFlow(NeuralVariant.SyllaSingle))
        `when`(app.syllaModelVersion).thenReturn(MutableStateFlow(null))
        `when`(app.syllaDownloading).thenReturn(MutableStateFlow(false))
        `when`(app.syllaDownloadProgress).thenReturn(MutableStateFlow(null))
        `when`(app.syllaDownloadStatus).thenReturn(MutableStateFlow(null))
        `when`(app.syllaProgress).thenReturn(MutableStateFlow(null))
        `when`(app.syllaAuto).thenReturn(MutableStateFlow(false))
        `when`(app.artistModel).thenReturn(MutableStateFlow(NeuralVariant.Modnet))
        `when`(app.ppReady).thenReturn(MutableStateFlow(false))
        `when`(app.echoraReady).thenReturn(MutableStateFlow(false))
        `when`(app.preferEchora).thenReturn(MutableStateFlow(false))
        `when`(app.tensorPackageDownload).thenReturn(MutableStateFlow(null))
        `when`(app.syllaBuildFiles()).thenReturn(emptyMap())
        `when`(app.artistAccelerator).thenReturn(MutableStateFlow(NeuralAccelerator.Cpu))
        `when`(app.artistCutoutDownload).thenReturn(MutableStateFlow(null))
        `when`(app.artistCutoutEnabled).thenReturn(MutableStateFlow(false))
        `when`(app.portraitBuildFiles()).thenReturn(emptyMap())

        return app to preferUltra
    }
}
