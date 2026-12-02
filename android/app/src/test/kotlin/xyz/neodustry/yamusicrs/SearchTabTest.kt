package xyz.neodustry.yamusicrs

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.yamusic_android.Core
import uniffi.yamusic_android.NoHandle
import uniffi.yamusic_android.Page

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SearchTabTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun editingHidesOldResultsUntilTheQueryMatchesAgain() {
        val app = Mockito.mock(YaApp::class.java)
        val pages = MutableStateFlow<Map<ULong, Page>>(emptyMap())
        val core = object : Core(NoHandle) {
            private var id = 0UL

            override fun search(query: String): ULong {
                val page = Page.Search(query, emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
                id++
                pages.value = mapOf(id to page)
                return id
            }
        }
        Mockito.`when`(app.core).thenReturn(core)
        Mockito.`when`(app.pages).thenReturn(pages)
        Mockito.`when`(app.settings).thenReturn(MutableStateFlow(null))
        val nav = Nav(app)
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalNow provides NowMark(null, false)) {
                    SearchTab(app, nav)
                }
            }
        }

        val field = rule.onNode(hasSetTextAction())
        field.performTextReplacement("джаз")
        field.performImeAction()
        val oldResult = rule.onNodeWithText("Ничего не нашлось по запросу «джаз»")
        oldResult.assertExists()

        field.performTextReplacement("блюз")
        oldResult.assertDoesNotExist()
        field.performTextReplacement("джаз")
        oldResult.assertExists()

        field.performTextReplacement("блюз")
        rule.onNodeWithText("Найти").performClick()
        oldResult.assertDoesNotExist()
        val newResult = rule.onNodeWithText("Ничего не нашлось по запросу «блюз»")
        newResult.assertExists()

        field.performTextReplacement(" ")
        newResult.assertDoesNotExist()
        rule.onNodeWithText("Найдите трек, альбом или исполнителя").assertExists()
    }
}
