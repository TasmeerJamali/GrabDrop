package app.grabdrop.beam

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FramePacerTest {
    private fun swapsOverOneSecond(refreshHz: Int): Int {
        val pacer = FramePacer(targetFps = 20f)
        val step = 1_000_000_000L / refreshHz
        var swaps = 0
        for (i in 0 until refreshHz) {
            if (pacer.shouldSwap(i * step)) swaps++
        }
        return swaps
    }

    @Test
    fun pacesAtTwentyFpsOnSixtyAndOneTwentyHz() {
        assertEquals(20, swapsOverOneSecond(60))
        assertEquals(20, swapsOverOneSecond(120))
    }

    @Test
    fun staysBelowThirtyFpsOnNinetyHz() {
        val swaps = swapsOverOneSecond(90)
        assertTrue(swaps in 18..20, "expected 18..20 fps on 90 Hz, got $swaps")
    }

    @Test
    fun holdsSteadyRateAcrossLtpoRefreshTransitions() {
        val pacer = FramePacer(targetFps = 20f)
        var t = 0L
        var swaps = 0
        // 1 s at 120 Hz, then 1 s at 60 Hz, then 1 s at 120 Hz (3 s total => ~60 swaps).
        repeat(120) {
            if (pacer.shouldSwap(t)) swaps++
            t += 1_000_000_000L / 120
        }
        repeat(60) {
            if (pacer.shouldSwap(t)) swaps++
            t += 1_000_000_000L / 60
        }
        repeat(120) {
            if (pacer.shouldSwap(t)) swaps++
            t += 1_000_000_000L / 120
        }
        assertTrue(swaps in 59..61, "expected ~60 swaps over 3 s across 120->60->120 Hz, got $swaps")
    }
}
