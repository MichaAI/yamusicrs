package xyz.neodustry.yamusicrs

import org.junit.Assert.assertEquals
import org.junit.Test

class GigaLyricLinesTest {
    @Test
    fun splitsAtPausesAndPunctuationAndKeepsWordOffsets() {
        val lines = splitGigaLyrics(listOf(
            TimedWord("Мы", 120, 200),
            TimedWord("вдвоём", 320, 620),
            TimedWord(",", 640, 680),
            TimedWord("А", 1300, 1440),
            TimedWord("ночью.", 1520, 1800),
            TimedWord("Утром", 1840, 2160),
        ))

        assertEquals(listOf("Мы вдвоём,", "А ночью.", "Утром"), lines.map { it.text })
        assertEquals(listOf(120uL, 320uL), lines[0].wordTimesMs)
        assertEquals(listOf(0u, 3u), lines[0].wordStartUtf16)
        assertEquals(1300uL, lines[1].timeMs)
    }

    @Test
    fun wrapsLongRunsAndUsesUtf16Offsets() {
        val words = List(12) { index ->
            TimedWord("A😀", 200L + index * 100, 240L + index * 100)
        }
        val lines = splitGigaLyrics(words)

        assertEquals(listOf(9, 3), lines.map { it.wordTimesMs.size })
        assertEquals(listOf(0u, 4u, 8u), lines[1].wordStartUtf16)
        assertEquals(1100uL, lines[1].timeMs)
    }
}
