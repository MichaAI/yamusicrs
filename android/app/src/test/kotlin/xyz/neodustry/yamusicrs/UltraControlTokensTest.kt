package xyz.neodustry.yamusicrs

import org.junit.Assert.assertEquals
import org.junit.Test

class UltraControlTokensTest {
    @Test
    fun blankRemainsAvailableEvenWhenItIsListedAsASpecialToken() {
        val scores = FloatArray(8198) { 1f }
        maskUltraControlTokens(scores, intArrayOf(3, 8192))
        assertEquals(Float.NEGATIVE_INFINITY, scores[3], 0f)
        assertEquals(1f, scores[8192], 0f)
        assertEquals(1f, scores[8193], 0f)
    }
}
