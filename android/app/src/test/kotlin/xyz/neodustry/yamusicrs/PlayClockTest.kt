package xyz.neodustry.yamusicrs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlayClockTest {
    @Test
    fun seekTargetSurvivesOldPositionsUntilPlaybackCatchesUp() {
        val clock = PlayClock(1000, true, 60_000, 0)
        clock.holdSeek(30_000, 25_000_000)
        clock.sync(1200, true, 60_000, 200_000_000)
        assertEquals(30_000L, clock.pos())
        clock.sync(30_055, true, 60_000, 250_000_000)
        assertNull(clock.pending)
        assertEquals(30_055L, clock.pos())
    }

    @Test
    fun trackingDoesNotJumpBackBetweenOrdinaryUpdatesButFollowsAnActualRestart() {
        val clock = PlayClock(20_000, true, 60_000, 0)
        clock.frame.longValue = 250_000_000
        assertEquals(20_250L, clock.pos())
        clock.sync(20_190, true, 60_000, 250_000_000)
        assertEquals(20_250L, clock.pos())
        clock.sync(0, true, 60_000, 250_000_000)
        assertEquals(0L, clock.pos())
    }

    @Test
    fun anOldTimeoutCannotReleaseANewerSeek() {
        val clock = PlayClock(1000, false, 60_000, 0)
        clock.holdSeek(20_000, 100)
        val old = checkNotNull(clock.pending)
        clock.holdSeek(40_000, 200)
        clock.expireSeek(old)
        assertEquals(40_000L, clock.pos())
        clock.expireSeek(checkNotNull(clock.pending))
        assertEquals(1000L, clock.pos())
    }
}
