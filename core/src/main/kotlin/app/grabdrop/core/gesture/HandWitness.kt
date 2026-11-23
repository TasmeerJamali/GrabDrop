package app.grabdrop.core.gesture

/**
 * What the camera saw of the open hand around one gesture: its print, and its size in the frame as
 * [reach], half of [PoseReading.handSize] so that a hand filling up to twice the frame's short side
 * still fits 0 to 1 (only how two phones' reaches compare matters, see CatchRanking).
 */
data class HandSighting(val print: HandPrint?, val reach: Float?, val look: HandLook? = null)

/**
 * Remembers the open hand frame by frame, so a gesture can say which hand made it.
 *
 * Only frames where the hand is open (an open palm by that frame's own reading, large enough to
 * count) are kept: a fist's folded fingers say nothing about their length. A grab is described by
 * the open hand held before it closed ([grabWindowMs] back), a release by the hand that just opened
 * ([releaseWindowMs] back), each as the median of its frames (see [HandPrint.aggregate]).
 */
class HandWitness(
    private val grabWindowMs: Long = 2_500,
    private val releaseWindowMs: Long = 600,
    private val maxFrames: Int = 80,
    private val minHandSize: Float = 0f,
) {
    private class Seen(val t: Long, val print: HandPrint?, val size: Float, val look: HandLook?)

    private val frames = ArrayDeque<Seen>()

    /** Whether a frame at [t] with this reading would be kept: [frame] measures only those (reading a look costs a little). */
    fun wants(t: Long, reading: PoseReading?): Boolean =
        reading != null && reading.pose == Pose.OPEN_PALM && reading.handSize >= minHandSize && synchronized(this) { frames.isEmpty() || t > frames.last().t }

    /**
     * Feed every analysed frame, in time order; [focalPx] as for [HandPrint.of], null if unknown;
     * [look] its look if the picture was read (see [wants]).
     */
    @Synchronized
    fun frame(t: Long, hand: HandObservation?, reading: PoseReading?, focalPx: Double? = null, look: HandLook? = null) {
        if (hand == null || reading == null || reading.pose != Pose.OPEN_PALM || reading.handSize < minHandSize) return
        if (frames.isNotEmpty() && t <= frames.last().t) return
        val print = if (focalPx != null) HandPrint.of(hand, focalPx) else HandPrint.of(hand)
        frames.addLast(Seen(t, print, reading.handSize, look))
        while (frames.size > maxFrames) frames.removeFirst()
    }

    @Synchronized
    fun reset() = frames.clear()

    /** The hand that grabbed at [t]: the open palm held just before the fist. */
    fun grab(t: Long): HandSighting = sighting(t, grabWindowMs)

    /** The hand that opened at [t]. */
    fun release(t: Long): HandSighting = sighting(t, releaseWindowMs)

    @Synchronized
    private fun sighting(t: Long, windowMs: Long): HandSighting {
        val recent = frames.filter { it.t in (t - windowMs)..t }
        if (recent.isEmpty()) return HandSighting(null, null)
        val sizes = recent.map { it.size }.sorted()
        val reach = if (sizes.size % 2 == 1) sizes[sizes.size / 2] else (sizes[sizes.size / 2 - 1] + sizes[sizes.size / 2]) / 2
        return HandSighting(HandPrint.aggregate(recent.mapNotNull { it.print }), (reach / 2).coerceIn(0f, 1f), HandLook.aggregate(recent.mapNotNull { it.look }))
    }
}
