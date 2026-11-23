package app.grabdrop.beam

import app.grabdrop.core.node.OutgoingState
import app.grabdrop.ui.canAutoPour
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FaceDownTest {
    @Test
    fun faceDownOnlyAfterAMoment() {
        val f = FaceDown(holdMs = 400)
        assertFalse(f.reading(9.8f, 0), "lying face up")
        assertFalse(f.reading(-9.7f, 100), "just turned over")
        assertFalse(f.reading(-9.6f, 400), "not yet a moment")
        assertTrue(f.reading(-9.8f, 520), "face down for 420 ms")
    }

    @Test
    fun aWobbleDoesNotFlipItBackButTurningUpDoes() {
        val f = FaceDown(holdMs = 400)
        f.reading(-9.8f, 0)
        assertTrue(f.reading(-9.8f, 500))
        assertTrue(f.reading(-6.0f, 600), "a hand's wobble, still mostly face down")
        assertFalse(f.reading(2.0f, 700), "turned face up")
        assertFalse(f.reading(-9.8f, 800), "over again: the moment starts again")
        assertTrue(f.reading(-9.8f, 1_250))
    }

    @Test
    fun aQuickTurnIsNotAPour() {
        val f = FaceDown(holdMs = 400)
        f.reading(-9.8f, 0)
        f.reading(-9.8f, 300)
        assertFalse(f.reading(5.0f, 350), "turned back within 350 ms")
        assertFalse(f.reading(-9.8f, 500))
    }

    @Test
    fun autoPourOnlyActivatesOfflineOnHome() {
        assertTrue(canAutoPour(onHome = true, somethingStaged = true, running = true, onLocalNetwork = false, outgoing = null))
        assertTrue(canAutoPour(onHome = true, somethingStaged = true, running = true, onLocalNetwork = false, outgoing = OutgoingState.BROADCASTING))
        // On Wi-Fi: never cancel a grab or flash a strobe beam when laid face down.
        assertFalse(canAutoPour(onHome = true, somethingStaged = true, running = true, onLocalNetwork = true, outgoing = null))
        assertFalse(canAutoPour(onHome = true, somethingStaged = true, running = true, onLocalNetwork = true, outgoing = OutgoingState.BROADCASTING))
        // Off Home, nothing staged, not running, or mid-transfer: never auto-pour.
        assertFalse(canAutoPour(onHome = false, somethingStaged = true, running = true, onLocalNetwork = false, outgoing = null))
        assertFalse(canAutoPour(onHome = true, somethingStaged = false, running = true, onLocalNetwork = false, outgoing = null))
        assertFalse(canAutoPour(onHome = true, somethingStaged = true, running = false, onLocalNetwork = false, outgoing = null))
        assertFalse(canAutoPour(onHome = true, somethingStaged = true, running = true, onLocalNetwork = false, outgoing = OutgoingState.CLAIMED))
        assertFalse(canAutoPour(onHome = true, somethingStaged = true, running = true, onLocalNetwork = false, outgoing = OutgoingState.TRANSFERRING))
    }
}
