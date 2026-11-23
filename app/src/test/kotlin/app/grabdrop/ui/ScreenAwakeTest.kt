package app.grabdrop.ui

import app.grabdrop.core.node.OutgoingState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenAwakeTest {
    private fun awake(outgoing: OutgoingState? = null, offerShown: Boolean = false, receiving: Boolean = false, stagedRecently: Boolean = false) =
        keepScreenOn(outgoing, offerShown, receiving, stagedRecently)

    @Test
    fun withNothingGoingOnThePhonesOwnTimeoutApplies() {
        assertFalse(awake())
    }

    @Test
    fun theScreenStaysOnWhileSomethingIsHeldOrBeingSent() {
        for (busy in listOf(OutgoingState.BROADCASTING, OutgoingState.CLAIMED, OutgoingState.TRANSFERRING)) {
            assertTrue(busy.name, awake(outgoing = busy))
        }
    }

    @Test
    fun aFinishedGrabNoLongerKeepsTheScreenOn() {
        for (done in listOf(OutgoingState.COMPLETED, OutgoingState.FAILED, OutgoingState.EXPIRED, OutgoingState.CANCELLED)) {
            assertFalse(done.name, awake(outgoing = done))
        }
    }

    @Test
    fun theScreenStaysOnWhileACatchIsOfferedOrADropArrives() {
        assertTrue(awake(offerShown = true))
        assertTrue(awake(receiving = true))
        assertTrue(awake(outgoing = OutgoingState.COMPLETED, offerShown = true))
    }

    @Test
    fun aStagedItemKeepsTheScreenOnOnlyForAWhile() {
        assertTrue(awake(stagedRecently = true))
        // Once the staged item has waited STAGED_AWAKE_MS, the stage alone no longer keeps it on.
        assertFalse(awake(stagedRecently = false))
        assertEquals(120_000L, STAGED_AWAKE_MS)
    }
}
