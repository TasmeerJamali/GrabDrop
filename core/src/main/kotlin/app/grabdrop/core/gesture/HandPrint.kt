package app.grabdrop.core.gesture

import java.util.Base64
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The shape of a hand, as numbers: how long each finger bone and palm span is relative to the palm's
 * own length (wrist to the middle finger's knuckle). Bones do not change length, so these ratios stay
 * the same from frame to frame and from one phone's camera to another's, while they differ from one
 * person's hand to the next (hand geometry is a long-known biometric trait).
 *
 * GrabDrop uses it to tie a drop to the hand that grabbed: the sending phone measures the open hand
 * that grabs, the print travels with the offer, and the phone the hand opens over catches only if the
 * hand it sees matches. Another person's open palm in front of another paired phone does not catch.
 *
 * Measured on frames where the hand is open (every finger straight, so no bone is hidden), from the
 * image landmarks with their depth: MediaPipe's metric "world" estimate is fitted to a typical hand,
 * which would flatten exactly the differences that matter here. One frame is noisy; [aggregate] takes
 * each ratio's median over many frames.
 */
class HandPrint private constructor(private val logRatios: DoubleArray) {
    val size: Int get() = logRatios.size

    /** Root mean square difference of the log ratios: 0 for identical shapes; 0.05 is about 5% apart. */
    fun distanceTo(other: HandPrint): Double {
        require(other.size == size) { "prints of different sizes" }
        var sum = 0.0
        for (i in logRatios.indices) {
            val d = logRatios[i] - other.logRatios[i]
            sum += d * d
        }
        return sqrt(sum / size)
    }

    fun ratios(): DoubleArray = DoubleArray(size) { exp(logRatios[it]) }

    /** Compact text for the wire: each ratio as a log in units of 1/2000 (0.05%), signed 16-bit, Base64. */
    fun encode(): String {
        val bytes = ByteArray(size * 2)
        for (i in logRatios.indices) {
            val q = (logRatios[i] * QUANTUM).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            bytes[2 * i] = (q shr 8).toByte()
            bytes[2 * i + 1] = q.toByte()
        }
        return Base64.getEncoder().withoutPadding().encodeToString(bytes)
    }

    override fun equals(other: Any?) = other is HandPrint && other.logRatios.contentEquals(logRatios)
    override fun hashCode() = logRatios.contentHashCode()
    override fun toString() = "HandPrint(" + ratios().joinToString(" ") { "%.3f".format(it) } + ")"

    companion object {
        private const val QUANTUM = 2000.0

        /**
         * Two gestures this close (see [distanceTo]) can be one hand. Measured: one real hand in
         * MediaPipe's photos stays within 0.03 of itself as a camera sees it, and within 0.08 of its
         * own mirror image; on synthetic people seen as a phone sees a hand, 95% of one hand's gestures
         * are within 0.065 of each other while half of other people's are beyond 0.075. So a print
         * can rule a hand out but never in on its own: between two catching hands, the nearer print
         * and the nearer hand decide (see CatchEvidence).
         */
        const val SAME_HAND = 0.08

        /** The palm length every other span is measured against. */
        private val REFERENCE = intArrayOf(HandJoint.WRIST, HandJoint.MIDDLE_MCP)

        /**
         * What is measured, each as a path of joints whose length is summed: the five fingers end to
         * end, the four long finger bones (knuckle to the first joint), and the palm's width and two
         * edges. Long spans only: MediaPipe places a joint within a few millimetres, which is a tenth of
         * a fingertip bone but only a twentieth of a whole finger.
         */
        val FEATURES: List<IntArray> = listOf(
            intArrayOf(HandJoint.THUMB_MCP, HandJoint.THUMB_IP, HandJoint.THUMB_TIP),
            intArrayOf(HandJoint.INDEX_MCP, HandJoint.INDEX_PIP, HandJoint.INDEX_DIP, HandJoint.INDEX_TIP),
            intArrayOf(HandJoint.MIDDLE_MCP, HandJoint.MIDDLE_PIP, HandJoint.MIDDLE_DIP, HandJoint.MIDDLE_TIP),
            intArrayOf(HandJoint.RING_MCP, HandJoint.RING_PIP, HandJoint.RING_DIP, HandJoint.RING_TIP),
            intArrayOf(HandJoint.PINKY_MCP, HandJoint.PINKY_PIP, HandJoint.PINKY_DIP, HandJoint.PINKY_TIP),
            intArrayOf(HandJoint.INDEX_MCP, HandJoint.INDEX_PIP),
            intArrayOf(HandJoint.MIDDLE_MCP, HandJoint.MIDDLE_PIP),
            intArrayOf(HandJoint.RING_MCP, HandJoint.RING_PIP),
            intArrayOf(HandJoint.PINKY_MCP, HandJoint.PINKY_PIP),
            intArrayOf(HandJoint.INDEX_MCP, HandJoint.PINKY_MCP),
            intArrayOf(HandJoint.WRIST, HandJoint.INDEX_MCP),
            intArrayOf(HandJoint.WRIST, HandJoint.PINKY_MCP),
        )

        /** The finer set (every bone on its own), kept to compare against in tests. */
        internal val BONES: List<IntArray> = listOf(
            intArrayOf(HandJoint.THUMB_CMC, HandJoint.THUMB_MCP), intArrayOf(HandJoint.THUMB_MCP, HandJoint.THUMB_IP), intArrayOf(HandJoint.THUMB_IP, HandJoint.THUMB_TIP),
            intArrayOf(HandJoint.INDEX_MCP, HandJoint.INDEX_PIP), intArrayOf(HandJoint.INDEX_PIP, HandJoint.INDEX_DIP), intArrayOf(HandJoint.INDEX_DIP, HandJoint.INDEX_TIP),
            intArrayOf(HandJoint.MIDDLE_MCP, HandJoint.MIDDLE_PIP), intArrayOf(HandJoint.MIDDLE_PIP, HandJoint.MIDDLE_DIP), intArrayOf(HandJoint.MIDDLE_DIP, HandJoint.MIDDLE_TIP),
            intArrayOf(HandJoint.RING_MCP, HandJoint.RING_PIP), intArrayOf(HandJoint.RING_PIP, HandJoint.RING_DIP), intArrayOf(HandJoint.RING_DIP, HandJoint.RING_TIP),
            intArrayOf(HandJoint.PINKY_MCP, HandJoint.PINKY_PIP), intArrayOf(HandJoint.PINKY_PIP, HandJoint.PINKY_DIP), intArrayOf(HandJoint.PINKY_DIP, HandJoint.PINKY_TIP),
            intArrayOf(HandJoint.WRIST, HandJoint.INDEX_MCP), intArrayOf(HandJoint.WRIST, HandJoint.RING_MCP), intArrayOf(HandJoint.WRIST, HandJoint.PINKY_MCP),
            intArrayOf(HandJoint.INDEX_MCP, HandJoint.MIDDLE_MCP), intArrayOf(HandJoint.MIDDLE_MCP, HandJoint.RING_MCP), intArrayOf(HandJoint.RING_MCP, HandJoint.PINKY_MCP),
            intArrayOf(HandJoint.THUMB_CMC, HandJoint.INDEX_MCP),
        )

        /** A phone front camera's focal length against the frame's longer side (about 70 degrees across it). */
        const val TYPICAL_FOCAL = 0.7

        /**
         * One frame's print, from its image landmarks in pixels (depth on the width's scale, as
         * MediaPipe reports it), undoing the camera's perspective: a hand a hand's length from the
         * lens is tilted enough that its near fingers look up to a third longer than its far ones.
         * Each point is pulled in or pushed out from the frame's centre by its depth over the focal
         * length [focalPx] (pixels; [TYPICAL_FOCAL] of the longer side when unknown), which is first
         * order exact for MediaPipe's depth, measured from the wrist on the image's own scale.
         * Null when the palm is too small to measure (under 1% of the frame).
         */
        fun of(hand: HandObservation, focalPx: Double = TYPICAL_FOCAL * maxOf(hand.imageWidth, hand.imageHeight)): HandPrint? = of(hand, focalPx, FEATURES)

        internal fun of(hand: HandObservation, focalPx: Double, features: List<IntArray>): HandPrint? {
            val w = hand.imageWidth.toDouble()
            val h = hand.imageHeight.toDouble()
            if (!(w > 0 && h > 0 && focalPx > 0)) return null
            val pts = hand.landmarks.map {
                val z = it.z * w
                val k = (1.0 + z / focalPx).coerceIn(0.5, 1.5)
                doubleArrayOf((it.x * w - w / 2) * k, (it.y * h - h / 2) * k, z)
            }
            return of(pts, 0.01 * maxOf(w, h), features)
        }

        /** From any 21 points in one consistent unit (pixels, millimetres, metres). */
        fun of(points: List<DoubleArray>, minimumPalm: Double = 0.0): HandPrint? = of(points, minimumPalm, FEATURES)

        internal fun of(points: List<DoubleArray>, minimumPalm: Double, features: List<IntArray>): HandPrint? {
            if (points.size != HandJoint.COUNT) return null
            val palm = length(points, REFERENCE)
            if (!(palm > minimumPalm) || palm <= 0.0) return null
            val logs = DoubleArray(features.size)
            for ((i, path) in features.withIndex()) {
                val l = length(points, path)
                if (!(l > 0.0)) return null
                logs[i] = ln(l / palm)
            }
            return HandPrint(logs)
        }

        /**
         * The print of a whole gesture: each ratio's median over [frames] (at least [minimumFrames], else
         * null), so a few badly tracked frames do not move it.
         */
        fun aggregate(frames: List<HandPrint>, minimumFrames: Int = 3): HandPrint? {
            if (frames.size < minimumFrames || frames.isEmpty()) return null
            val n = frames[0].size
            if (frames.any { it.size != n }) return null
            val out = DoubleArray(n)
            val column = DoubleArray(frames.size)
            for (i in 0 until n) {
                for ((k, f) in frames.withIndex()) column[k] = f.logRatios[i]
                column.sort()
                val m = column.size / 2
                out[i] = if (column.size % 2 == 1) column[m] else (column[m - 1] + column[m]) / 2
            }
            return HandPrint(out)
        }

        fun decode(text: String?): HandPrint? {
            if (text == null || text.length > 4 * FEATURES.size) return null
            val bytes = try {
                Base64.getDecoder().decode(text)
            } catch (e: IllegalArgumentException) {
                return null
            }
            if (bytes.size != FEATURES.size * 2) return null
            val logs = DoubleArray(FEATURES.size) { i -> ((bytes[2 * i].toInt() shl 8) or (bytes[2 * i + 1].toInt() and 0xff)).toShort() / QUANTUM }
            if (logs.any { abs(it) > 3.0 }) return null  // spans 20 times the palm or 1/20 of it are not a hand
            return HandPrint(logs)
        }

        private fun length(points: List<DoubleArray>, path: IntArray): Double {
            var sum = 0.0
            for (k in 1 until path.size) {
                val a = points[path[k - 1]]
                val b = points[path[k]]
                val dx = a[0] - b[0]
                val dy = a[1] - b[1]
                val dz = a[2] - b[2]
                sum += sqrt(dx * dx + dy * dy + dz * dz)
            }
            return sum
        }
    }
}
