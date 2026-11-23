package app.grabdrop.core.node

import app.grabdrop.core.protocol.Reasons
import app.grabdrop.core.transfer.BytesItem
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OutgoingOfferTest {
    private fun peer(id: String, name: String = "P$id") = PeerInfo(id.repeat(16).take(16), name, "0".repeat(64), "10.0.0.1", 1, true)

    private fun offer(ttl: Long = 1_000, retry: Long = 5_000) = OutgoingOffer(
        "offer-1", listOf(BytesItem("a", "text/plain", byteArrayOf(1)), BytesItem("b", "text/plain", byteArrayOf(2, 3))),
        "2 files", emptyList(), null, createdAtMs = 0, ttlMs = ttl, retryWindowMs = retry,
    )

    @Test
    fun firstClaimWinsAndEveryoneElseIsTold() {
        val o = offer()
        assertEquals(3L, o.totalBytes)
        assertIs<OutgoingOffer.Decision.Granted>(o.tryClaim(peer("a", "Ana"), 10))
        assertTrue(o.withdrawn.isCompleted)
        val denied = o.tryClaim(peer("b"), 11) as OutgoingOffer.Decision.Denied
        assertEquals(Reasons.CLAIMED, denied.reason)
        assertEquals("Ana", denied.by)
        val again = o.tryClaim(peer("a"), 12) as OutgoingOffer.Decision.Denied
        assertEquals(Reasons.BUSY, again.reason, "the winner cannot open a second transfer")
    }

    @Test
    fun claimsAfterTheDeadlineExpireTheOffer() {
        val o = offer(ttl = 100)
        val d = o.tryClaim(peer("a"), 100) as OutgoingOffer.Decision.Denied
        assertEquals(Reasons.EXPIRED, d.reason)
        assertEquals(OutgoingState.EXPIRED, o.state())
        assertFalse(o.expire(), "already expired")
    }

    @Test
    fun onlyTheWinnerMayRetryAndOnlyInsideTheWindow() {
        val o = offer(retry = 1_000)
        o.tryClaim(peer("a"), 1)
        o.markTransferring()
        o.markFailed(now = 100, why = Reasons.CONNECTION_LOST, retryable = true)
        assertEquals(OutgoingState.FAILED, o.state())
        assertTrue(o.isRetryable(1_100))
        assertEquals(Reasons.CLAIMED, (o.tryClaim(peer("b"), 200) as OutgoingOffer.Decision.Denied).reason)
        assertIs<OutgoingOffer.Decision.Granted>(o.tryClaim(peer("a"), 300))
        o.markFailed(now = 400, why = Reasons.TIMEOUT, retryable = true)
        assertEquals(Reasons.EXPIRED, (o.tryClaim(peer("a"), 1_401) as OutgoingOffer.Decision.Denied).reason)
        assertFalse(o.isRetryable(1_401))
    }

    @Test
    fun nonRetryableFailureIsFinal() {
        val o = offer()
        o.tryClaim(peer("a"), 1)
        o.markFailed(10, Reasons.USER, retryable = false)
        assertEquals(OutgoingState.CANCELLED, o.state())
        assertEquals(Reasons.USER, (o.tryClaim(peer("a"), 20) as OutgoingOffer.Decision.Denied).reason)
    }

    @Test
    fun completedOfferStaysClosed() {
        val o = offer()
        o.tryClaim(peer("a"), 1)
        o.markTransferring()
        o.markCompleted()
        assertEquals(OutgoingState.COMPLETED, o.state())
        assertEquals(Reasons.COMPLETED, (o.tryClaim(peer("a"), 2) as OutgoingOffer.Decision.Denied).reason)
        assertEquals(Reasons.CLAIMED, (o.tryClaim(peer("b"), 2) as OutgoingOffer.Decision.Denied).reason)
        assertNull(o.cancel(Reasons.CANCELLED), "cannot cancel a finished offer")
    }

    @Test
    fun cancelReportsWhatWasCancelled() {
        val o = offer()
        assertEquals(OutgoingState.BROADCASTING, o.cancel(Reasons.CANCELLED))
        assertEquals(Reasons.CANCELLED, o.withdrawn.getCompleted().reason)
        assertNull(o.cancel(Reasons.CANCELLED))
        assertFalse(o.expire())
    }

    @Test
    fun unknownSizeMakesTheTotalUnknown() {
        val unknown = object : app.grabdrop.core.transfer.OutgoingItem {
            override val name = "s"
            override val mime = "x/y"
            override val size = -1L
            override val isText = false
            override fun open() = java.io.ByteArrayInputStream(ByteArray(0))
        }
        val o = OutgoingOffer("o", listOf(unknown, BytesItem("a", "t/p", byteArrayOf(1))), "", emptyList(), null, 0, 1000, 1000)
        assertEquals(-1L, o.totalBytes)
    }

    @Test
    fun exactlyOneWinnerUnderConcurrentClaims() {
        repeat(50) {
            val o = offer(ttl = 60_000)
            val winners = AtomicInteger()
            val start = CountDownLatch(1)
            val threads = (0 until 16).map { i ->
                thread {
                    start.await()
                    if (o.tryClaim(peer(i.toString(16)), 5) is OutgoingOffer.Decision.Granted) winners.incrementAndGet()
                }
            }
            start.countDown()
            threads.forEach { it.join() }
            assertEquals(1, winners.get())
        }
    }

    @Test
    fun targetsAreDeduplicated() {
        val o = offer()
        val there = PeerTarget("x", "X", listOf(app.grabdrop.core.peers.PeerEndpoint("10.0.0.2", 1)))
        val moved = PeerTarget("x", "X", listOf(app.grabdrop.core.peers.PeerEndpoint("10.0.0.3", 1)))
        assertTrue(o.markTargeted("x", there))
        assertFalse(o.markTargeted("x", moved), "one delivery per device")
        assertEquals(moved, o.latestTarget("x"), "a repeat only refreshes where the device is now")
        assertNull(o.latestTarget("y"))
        o.reached(peer("a"))
        o.declined("Bob", Reasons.NOT_PAIRED)
        val v = o.view()
        assertEquals(1, v.reached.size)
        assertEquals(listOf(Declined("Bob", Reasons.NOT_PAIRED)), v.declined)
        o.dropped(peer("a"))
        assertTrue(o.view().reached.isEmpty())
    }

    // ------------------------------------------------------------------ the catch window

    private fun later(p: OutgoingOffer.Proposal) = p as OutgoingOffer.Proposal.Later

    @Test
    fun claimsInsideTheWindowWaitAndTheClearlyBestWins() {
        val o = offer(ttl = 10_000)
        o.reached(peer("a"))
        o.reached(peer("b"))
        val first = later(o.propose(peer("a"), 10, CatchEvidence(null, 0.2f), weigh = true))
        val second = later(o.propose(peer("b"), 20, CatchEvidence(null, 0.6f), weigh = true))
        assertTrue(first.opensWindow)
        assertFalse(second.opensWindow)
        assertEquals(OutgoingState.BROADCASTING, o.state(), "nobody has it while the window is open")
        assertFalse(o.withdrawn.isCompleted, "other phones can still catch")
        assertEquals(peer("b"), o.resolve(260))
        assertIs<OutgoingOffer.Decision.Granted>(second.contender.decision.getCompleted())
        assertEquals(OutgoingOffer.Decision.Denied(Reasons.CLAIMED, "Pb"), first.contender.decision.getCompleted())
        assertEquals(OutgoingState.CLAIMED, o.state())
        assertEquals(peer("b"), o.winner())
        assertTrue(o.withdrawn.isCompleted)
        val late = o.propose(peer("c"), 300, null, weigh = true) as OutgoingOffer.Proposal.Now
        assertEquals(OutgoingOffer.Decision.Denied(Reasons.CLAIMED, "Pb"), late.decision)
    }

    @Test
    fun aGrabThatReachedOnePhoneIsGivenAtOnce() {
        val o = offer(ttl = 10_000)
        o.reached(peer("a"))
        val p = o.propose(peer("a"), 10, CatchEvidence(null, 0.2f), weigh = true) as OutgoingOffer.Proposal.Now
        assertIs<OutgoingOffer.Decision.Granted>(p.decision)
        assertNull(o.resolve(20), "there was no window to close")
    }

    @Test
    fun aResumedTransferIsNeverWeighed() {
        val o = offer(ttl = 10_000)
        o.reached(peer("a"))
        o.reached(peer("b"))
        assertIs<OutgoingOffer.Proposal.Now>(o.propose(peer("a"), 10, null, weigh = false))
    }

    @Test
    fun onceTheWindowIsOpenEveryClaimJoinsIt() {
        val o = offer(ttl = 10_000)
        o.reached(peer("a"))
        o.reached(peer("b"))
        assertTrue(later(o.propose(peer("a"), 10, null, weigh = true)).opensWindow)
        o.dropped(peer("b"))
        // Even a device whose offer connection is being replaced, or a resumed claim, waits its turn.
        val joined = later(o.propose(peer("c"), 20, null, weigh = false))
        assertFalse(joined.opensWindow)
    }

    @Test
    fun theSameDeviceTwiceInOneWindowIsTurnedAway() {
        val o = offer(ttl = 10_000)
        o.reached(peer("a"))
        o.reached(peer("b"))
        later(o.propose(peer("a"), 10, null, weigh = true))
        val again = o.propose(peer("a"), 11, null, weigh = true) as OutgoingOffer.Proposal.Now
        assertEquals(OutgoingOffer.Decision.Denied(Reasons.BUSY, null), again.decision)
    }

    @Test
    fun anOfferCancelledDuringTheWindowTellsEveryContenderWhy() {
        val o = offer(ttl = 10_000)
        o.reached(peer("a"))
        o.reached(peer("b"))
        val a = later(o.propose(peer("a"), 10, null, weigh = true))
        val b = later(o.propose(peer("b"), 20, null, weigh = true))
        assertEquals(OutgoingState.BROADCASTING, o.cancel(Reasons.REPLACED))
        assertNull(o.resolve(260))
        assertEquals(OutgoingOffer.Decision.Denied(Reasons.REPLACED, null), a.contender.decision.getCompleted())
        assertEquals(OutgoingOffer.Decision.Denied(Reasons.REPLACED, null), b.contender.decision.getCompleted())
        assertNull(o.winner())
    }

    @Test
    fun anOfferThatRunsOutDuringTheWindowTellsEveryoneItExpired() {
        val o = offer(ttl = 100)
        o.reached(peer("a"))
        o.reached(peer("b"))
        val a = later(o.propose(peer("a"), 90, null, weigh = true))
        assertNull(o.resolve(340))
        assertEquals(OutgoingOffer.Decision.Denied(Reasons.EXPIRED, null), a.contender.decision.getCompleted())
        assertEquals(OutgoingState.EXPIRED, o.state())
    }

    @Test
    fun theWindowUsesTheGrabbingHandsPrint() {
        val grabbed = app.grabdrop.core.gesture.HandPrint.decode("A".repeat(32))!!
        val stranger = app.grabdrop.core.gesture.HandPrint.decode(java.util.Base64.getEncoder().withoutPadding().encodeToString(
            ByteArray(app.grabdrop.core.gesture.HandPrint.FEATURES.size * 2) { if (it % 2 == 0) 0 else 160.toByte() }))!!
        val o = OutgoingOffer("o", listOf(BytesItem("a", "text/plain", byteArrayOf(1))), "a", emptyList(), null, 0, 10_000, 5_000, hand = grabbed)
        o.reached(peer("a"))
        o.reached(peer("b"))
        val first = later(o.propose(peer("a"), 10, CatchEvidence(stranger, 0.4f), weigh = true))
        val second = later(o.propose(peer("b"), 20, CatchEvidence(grabbed, 0.4f), weigh = true))
        assertEquals(peer("b"), o.resolve(260))
        assertIs<OutgoingOffer.Decision.Denied>(first.contender.decision.getCompleted())
        assertIs<OutgoingOffer.Decision.Granted>(second.contender.decision.getCompleted())
    }

    @Test
    fun aClaimWhoseConnectionClosedInTheWindowIsPassedOver() {
        val o = offer(ttl = 10_000)
        o.reached(peer("a"))
        o.reached(peer("b"))
        var aUp = true
        val a = later(o.propose(peer("a"), 10, CatchEvidence(null, 0.9f), weigh = true, alive = { aUp }))
        val b = later(o.propose(peer("b"), 20, CatchEvidence(null, 0.2f), weigh = true))
        aUp = false  // the clearly better claim's phone went away
        assertEquals(peer("b"), o.resolve(260))
        assertIs<OutgoingOffer.Decision.Granted>(b.contender.decision.getCompleted())
        assertEquals(OutgoingOffer.Decision.Denied(Reasons.CLAIMED, "Pb"), a.contender.decision.getCompleted())
    }

    @Test
    fun whenEveryClaimantIsGoneNobodyWinsAndTheGrabStaysUp() {
        val o = offer(ttl = 10_000)
        o.reached(peer("a"))
        o.reached(peer("b"))
        val a = later(o.propose(peer("a"), 10, null, weigh = true, alive = { false }))
        assertNull(o.resolve(260))
        assertEquals(OutgoingOffer.Decision.Denied(Reasons.CONNECTION_LOST, null), a.contender.decision.getCompleted())
        assertEquals(OutgoingState.BROADCASTING, o.state())
        assertFalse(o.withdrawn.isCompleted)
        // The next catch opens a new window.
        assertTrue(later(o.propose(peer("b"), 400, null, weigh = true)).opensWindow)
    }

    @Test
    fun aGrabCancelledAfterItsClaimSendsNothing() {
        val o = offer(ttl = 10_000)
        assertIs<OutgoingOffer.Decision.Granted>(o.tryClaim(peer("a"), 10))
        assertEquals(OutgoingState.CLAIMED, o.cancel(Reasons.CANCELLED))
        assertFalse(o.markTransferring(), "put back between the claim and the transfer")
        assertEquals(Reasons.CANCELLED, o.endReason())
        val p = offer(ttl = 10_000)
        assertIs<OutgoingOffer.Decision.Granted>(p.tryClaim(peer("a"), 10))
        assertTrue(p.markTransferring())
        assertTrue(p.markTransferring(), "still transferring")
    }
}
