package xyz.neodustry.yamusicrs

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.yamusic_android.LyricLine
import uniffi.yamusic_android.UltraToken

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class UltraTokenizerTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun alignsYoAsYeAndPreservesTheOriginalLyrics() {
        val tokenizer = UltraTokenizer(folder.newFile().apply {
            writeText(
                """
                {
                  "added_tokens": [],
                  "model": {
                    "vocab": {"▁": 1, "е": 2, "щ": 3, "Е": 4, "ж": 5},
                    "merges": []
                  }
                }
                """.trimIndent(),
            )
        })
        assertEquals(listOf(1u, 4u, 5u), tokenizer.encodeWord("Ёж"))
        assertEquals(listOf(1u, 2u, 3u, 2u), tokenizer.encodeWord("еще\u0308"))

        val original = LyricLine(0uL, "ещё Ёж", emptyList(), emptyList())
        val result = alignUltraLines(
            listOf(original),
            listOf(EncoderWindow(0, 5, floatArrayOf()), EncoderWindow(10_000, 3, floatArrayOf())),
            tokenizer,
        ) { frames, tokens ->
            assertEquals(8, frames)
            assertEquals(listOf(1u, 2u, 3u, 2u, 1u, 4u, 5u), tokens)
            tokens.mapIndexed { index, id -> UltraToken(id, (index + 1).toUInt(), (index + 2).toUInt()) }
        }

        assertEquals("ещё Ёж", result.single().text)
        assertEquals(listOf(0u, 4u), result.single().wordStartUtf16)
        assertEquals(listOf(80uL, 10_000uL), result.single().wordTimesMs)
    }
}
