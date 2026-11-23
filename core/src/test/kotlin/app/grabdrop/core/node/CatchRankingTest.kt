package app.grabdrop.core.node

import app.grabdrop.core.gesture.HandLook
import app.grabdrop.core.gesture.HandPrint
import java.util.Base64
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CatchRankingTest {
    /** A print whose every proportion is [offset] (log) away from [grabbed]: exactly [offset] apart. */
    private fun printAt(offset: Double): HandPrint {
        val q = (offset * 2000).roundToInt()
        val bytes = ByteArray(HandPrint.FEATURES.size * 2) { if (it % 2 == 0) (q shr 8).toByte() else q.toByte() }
        return HandPrint.decode(Base64.getEncoder().withoutPadding().encodeToString(bytes))!!
    }

    private val grabbed = printAt(0.0)
    private fun c(id: String, order: Int, hand: HandPrint? = null, reach: Float? = null) =
        CatchRanking.Contender(id, if (hand == null && reach == null) null else CatchEvidence(hand, reach), order)

    @Test
    fun theDistancesUsedHereAreExact() {
        assertEquals(0.03, grabbed.distanceTo(printAt(0.03)), 1e-9)
    }

    @Test
    fun aLoneCatchWins() {
        assertEquals("a", CatchRanking.pick(grabbed, listOf(c("a", 0))).deviceId)
        assertFailsWith<IllegalArgumentException> { CatchRanking.pick(grabbed, emptyList()) }
    }

    @Test
    fun theFirstCatchWinsWhenNothingSetsTheOthersApart() {
        assertEquals("a", CatchRanking.pick(grabbed, listOf(c("a", 0), c("b", 1))).deviceId)
        assertEquals("a", CatchRanking.pick(grabbed, listOf(c("b", 1, printAt(0.01), 0.4f), c("a", 0, printAt(0.01), 0.4f))).deviceId, "order, not list position")
    }

    @Test
    fun theHandRightOverAPhoneBeatsTheSameHandSeenFromTheNextPhone() {
        // Two phones side by side: both saw the same hand, the second one larger in its frame.
        val winner = CatchRanking.pick(grabbed, listOf(c("side", 0, printAt(0.02), 0.25f), c("under", 1, printAt(0.02), 0.45f)))
        assertEquals("under", winner.deviceId)
    }

    @Test
    fun aSlightlyLargerHandDoesNotOverturnTheFirstCatch() {
        assertEquals("a", CatchRanking.pick(grabbed, listOf(c("a", 0, reach = 0.30f), c("b", 1, reach = 0.33f))).deviceId)
    }

    @Test
    fun theHandThatGrabbedBeatsAStrangersHand() {
        // Someone else opened a hand over another phone first.
        val winner = CatchRanking.pick(grabbed, listOf(c("stranger", 0, printAt(0.08), 0.4f), c("grabber", 1, printAt(0.03), 0.4f)))
        assertEquals("grabber", winner.deviceId)
    }

    @Test
    fun aStrangersHandFarCloserToItsPhoneCanStillWin() {
        // The evidence adds up: two print steps against the stranger, five size steps for it.
        val winner = CatchRanking.pick(grabbed, listOf(c("grabber", 0, printAt(0.03), 0.2f), c("stranger", 1, printAt(0.07), 0.4f)))
        assertEquals("stranger", winner.deviceId)
    }

    @Test
    fun evidenceCountsOnlyWhenEveryPhoneHasIt() {
        // An older app sends no print: prints are set aside, sizes still count.
        assertEquals("old", CatchRanking.pick(grabbed, listOf(c("old", 0, reach = 0.4f), c("new", 1, printAt(0.0), 0.4f))).deviceId)
        assertEquals("new", CatchRanking.pick(grabbed, listOf(c("old", 0, reach = 0.2f), c("new", 1, printAt(0.0), 0.4f))).deviceId)
        // No print for the grab: the catching prints cannot be compared with anything.
        assertEquals("a", CatchRanking.pick(null, listOf(c("a", 0, printAt(0.09), 0.4f), c("b", 1, printAt(0.0), 0.4f))).deviceId)
        // A phone that measured no size (zero) sets sizes aside for everyone.
        assertEquals("a", CatchRanking.pick(grabbed, listOf(c("a", 0, reach = 0f), c("b", 1, reach = 0.9f))).deviceId)
    }

    @Test
    fun ofThreeTheClearlyBestWins() {
        val winner = CatchRanking.pick(
            grabbed,
            listOf(c("first", 0, printAt(0.05), 0.3f), c("best", 1, printAt(0.01), 0.5f), c("third", 2, printAt(0.02), 0.45f)),
        )
        assertEquals("best", winner.deviceId)
    }

    @Test
    fun reachTravelsInThousandths() {
        assertEquals(437, CatchEvidence(null, 0.4372f).reachPerMille)
        assertEquals(1000, CatchEvidence(null, 3f).reachPerMille)
        assertEquals(0, CatchEvidence(null, -1f).reachPerMille)
        assertEquals(null, CatchEvidence(null, Float.NaN).reachPerMille)
        assertEquals(null, CatchEvidence(null, null).reachPerMille)
    }

    // ------------------------------------------------------------------ the look past the wrist

    private fun lookAt(offset: Double): HandLook {
        val q = (offset * 1000).roundToInt()
        return HandLook.decode(Base64.getEncoder().withoutPadding().encodeToString(ByteArray(6) { if (it % 2 == 0) (q shr 8).toByte() else q.toByte() }))!!
    }

    private fun cl(id: String, order: Int, look: HandLook?, reach: Float = 0.4f) = CatchRanking.Contender(id, CatchEvidence(null, reach, look), order)

    @Test
    fun theSleeveThatGrabbedBeatsAnotherPersonsSleeve() {
        val grabbedLook = lookAt(0.0)
        val winner = CatchRanking.pick(null, listOf(cl("red sleeve", 0, lookAt(0.6)), cl("grabber", 1, lookAt(0.05))), grabbedLook)
        assertEquals("grabber", winner.deviceId)
    }

    @Test
    fun aLookCountsForAtMostThreeSteps() {
        // A sleeve that fell out of one camera's view looks wildly different: it may not outvote a hand
        // that is plainly over the other phone (five size steps).
        val grabbedLook = lookAt(0.0)
        val winner = CatchRanking.pick(null, listOf(cl("over it", 0, lookAt(2.0), reach = 0.4f), cl("same look, far", 1, lookAt(0.0), reach = 0.2f)), grabbedLook)
        assertEquals("over it", winner.deviceId)
    }

    @Test
    fun aLookCountsOnlyWhenEveryPhoneSawOne() {
        val grabbedLook = lookAt(0.0)
        assertEquals("first", CatchRanking.pick(null, listOf(cl("first", 0, null), cl("second", 1, lookAt(0.0))), grabbedLook).deviceId)
        assertEquals("first", CatchRanking.pick(null, listOf(cl("first", 0, lookAt(0.9)), cl("second", 1, lookAt(0.0))), null).deviceId, "no look for the grab")
    }
}
