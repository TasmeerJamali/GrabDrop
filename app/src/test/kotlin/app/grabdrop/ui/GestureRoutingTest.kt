package app.grabdrop.ui

import app.grabdrop.core.gesture.GestureEvent
import app.grabdrop.core.node.OutgoingState
import org.junit.Assert.assertEquals
import org.junit.Test

class GestureRoutingTest {
    private fun route(event: GestureEvent, offerWaiting: Boolean = false, outgoing: OutgoingState? = null, staged: Boolean = true, onHome: Boolean = true) =
        routeGesture(event, offerWaiting, outgoing, staged, onHome)

    @Test
    fun closingTheHandGrabsWhatIsStaged() {
        assertEquals(GestureAction.GRAB, route(GestureEvent.Grab))
        assertEquals(GestureAction.GRAB, route(GestureEvent.Grab, outgoing = OutgoingState.COMPLETED))
        assertEquals(GestureAction.GRAB, route(GestureEvent.Grab, outgoing = OutgoingState.EXPIRED))
    }

    @Test
    fun aGrabNeedsSomethingStagedNothingOnOfferAndTheHomeScreen() {
        assertEquals(GestureAction.NONE, route(GestureEvent.Grab, staged = false))
        assertEquals(GestureAction.NONE, route(GestureEvent.Grab, onHome = false))
        for (busy in listOf(OutgoingState.BROADCASTING, OutgoingState.CLAIMED, OutgoingState.TRANSFERRING)) {
            assertEquals(busy.name, GestureAction.NONE, route(GestureEvent.Grab, outgoing = busy))
        }
        // Something is being offered to this phone: a closing hand is the first half of catching it.
        assertEquals(GestureAction.NONE, route(GestureEvent.Grab, offerWaiting = true))
    }

    @Test
    fun openingTheHandCatchesAnOfferBeforeAnythingElse() {
        assertEquals(GestureAction.CATCH, route(GestureEvent.Release, offerWaiting = true))
        assertEquals(GestureAction.CATCH, route(GestureEvent.Release, offerWaiting = true, outgoing = OutgoingState.BROADCASTING))
        assertEquals(GestureAction.CATCH, route(GestureEvent.Release, offerWaiting = true, staged = false, onHome = false))
    }

    @Test
    fun openingTheHandOverTheHoldingPhonePutsItBackOnlyAfterTheGracePeriod() {
        assertEquals(GestureAction.PUT_BACK_AFTER_GRACE, route(GestureEvent.Release, outgoing = OutgoingState.BROADCASTING))
        assertEquals(true, PUT_BACK_GRACE_MS in 300L..1_000L)
        // Once caught (or finished), opening the hand does nothing.
        for (state in listOf(OutgoingState.CLAIMED, OutgoingState.TRANSFERRING, OutgoingState.COMPLETED, OutgoingState.FAILED, OutgoingState.EXPIRED, OutgoingState.CANCELLED, null)) {
            assertEquals("$state", GestureAction.NONE, route(GestureEvent.Release, outgoing = state))
        }
    }
}
