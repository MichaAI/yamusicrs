package xyz.neodustry.yamusicrs

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.yamusic_android.Core
import uniffi.yamusic_android.LanDeviceData
import uniffi.yamusic_android.NoHandle
import uniffi.yamusic_android.PlayerState
import uniffi.yamusic_android.SettingsData
import uniffi.yamusic_android.SharedOutput

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SharedOutputSheetTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun tappingThisPhoneMovesTheSessionWithoutOpeningAnotherRemote() {
        val app = Mockito.mock(YaApp::class.java)
        val settings = Mockito.mock(SettingsData::class.java)
        val player = Mockito.mock(PlayerState::class.java)
        val selected = mutableListOf<String?>()

        Mockito.`when`(settings.lanDevices).thenReturn(
            listOf(LanDeviceData("desktop", "Компьютер", "0123456789ABCDEF", true, true, true)),
        )
        Mockito.`when`(player.devices).thenReturn(emptyList())
        Mockito.`when`(player.lanOutput).thenReturn(SharedOutput("desktop", "Компьютер", true, true))
        Mockito.`when`(app.settings).thenReturn(MutableStateFlow<SettingsData?>(settings))
        Mockito.`when`(app.core).thenReturn(object : Core(NoHandle) {
            override fun selectLanOutput(id: String?) {
                selected.add(id)
            }
        })

        val nav = Nav(app).apply { devices = true }
        compose.setContent { MaterialTheme { DevicesSheet(app, nav, player) {} } }

        compose.onNodeWithText("Слушать на…").assertExists()
        compose.onNodeWithText("Компьютер").assertExists()
        assertEquals(1, compose.onAllNodesWithText("Выбрано").fetchSemanticsNodes().size)
        compose.onNodeWithText("Тише").assertDoesNotExist()
        compose.onNodeWithText("Этот телефон").performClick()
        compose.runOnIdle { assertEquals(listOf<String?>(null), selected) }
    }
}
