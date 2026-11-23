package app.grabdrop.core.node

import app.grabdrop.core.gesture.HandLook
import app.grabdrop.core.gesture.HandPrint
import kotlin.math.ln

/**
 * What the catching phone saw of the hand that opened over it: the hand's print (see [HandPrint]),
 * its size in the frame, 0 to 1 ([reach]; a hand right over the lens fills more of the frame than the
 * same hand over the phone next to it), and its look past the wrist ([look], see [HandLook]). Any may
 * be missing.
 */
data class CatchEvidence(val hand: HandPrint?, val reach: Float?, val look: HandLook? = null) {
    /** [reach] in thousandths, as it travels. */
    val reachPerMille: Int? get() = reach?.takeIf { !it.isNaN() }?.let { (it.coerceIn(0f, 1f) * 1000).toInt() }
}

/**
 * Which of several phones catching one grab at the same moment gets it.
 *
 * Usually one phone catches and wins at once. When two do within a moment of each other (two phones
 * side by side that both saw the hand open, or a second person opening a hand over another phone),
 * the first catch still wins unless another phone clearly saw it better: the hand that grabbed (its
 * print nearer to the grabbing hand's, or its sleeve and palm looking more like the grabbing hand's),
 * or the hand right over it (larger in its frame). "Clearly" is one step of [PRINT_STEP], [LOOK_STEP]
 * or [REACH_STEP] or more, all the kinds of evidence adding up; a look counts for at most
 * [LOOK_CAP] steps, since a sleeve can fall out of one camera's view and into another's.
 */
object CatchRanking {
    /** One step of print distance: an RMS difference of 2% in the hand's proportions. */
    const val PRINT_STEP = 0.02

    /** One step of size in the frame: 15% larger. */
    const val REACH_STEP = 1.15

    /** One step of look: an RMS difference of 0.15 in the sleeve-against-palm colour logs. */
    const val LOOK_STEP = 0.15
    const val LOOK_CAP = 3.0

    class Contender(val deviceId: String, val evidence: CatchEvidence?, val order: Int)

    /**
     * The winner among [contenders] (in arrival order, [Contender.order] ascending) for a grab whose
     * grabbing hand had print [grabbed]. Evidence counts only when every contender has it, so a phone
     * that could not measure the hand is neither helped nor hurt.
     */
    fun pick(grabbed: HandPrint?, contenders: List<Contender>, grabbedLook: HandLook? = null): Contender {
        require(contenders.isNotEmpty()) { "nobody to pick" }
        if (contenders.size == 1) return contenders[0]
        val prints = grabbed != null && contenders.all { it.evidence?.hand?.size == grabbed.size }
        val reaches = contenders.all { (it.evidence?.reach ?: 0f) > 0f }
        val looks = grabbedLook != null && contenders.all { it.evidence?.look != null }
        fun score(c: Contender): Double {
            var s = 0.0
            if (prints) s -= grabbed!!.distanceTo(c.evidence!!.hand!!) / PRINT_STEP
            if (reaches) s += ln(c.evidence!!.reach!!.toDouble()) / ln(REACH_STEP)
            if (looks) s -= minOf(grabbedLook!!.distanceTo(c.evidence!!.look!!) / LOOK_STEP, LOOK_CAP)
            return s
        }
        val first = contenders.minByOrNull { it.order }!!
        val best = contenders.maxWithOrNull(compareBy<Contender> { score(it) }.thenByDescending { it.order })!!
        return if (score(best) - score(first) >= 1.0) best else first
    }
}
