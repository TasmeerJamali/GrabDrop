package app.grabdrop.core.gesture

import kotlin.math.acos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class Point3(val x: Float, val y: Float, val z: Float)

/** Landmark indices of the 21-point hand model used by MediaPipe. */
object HandJoint {
    const val WRIST = 0
    const val THUMB_CMC = 1
    const val THUMB_MCP = 2
    const val THUMB_IP = 3
    const val THUMB_TIP = 4
    const val INDEX_MCP = 5
    const val INDEX_PIP = 6
    const val INDEX_DIP = 7
    const val INDEX_TIP = 8
    const val MIDDLE_MCP = 9
    const val MIDDLE_PIP = 10
    const val MIDDLE_DIP = 11
    const val MIDDLE_TIP = 12
    const val RING_MCP = 13
    const val RING_PIP = 14
    const val RING_DIP = 15
    const val RING_TIP = 16
    const val PINKY_MCP = 17
    const val PINKY_PIP = 18
    const val PINKY_DIP = 19
    const val PINKY_TIP = 20
    const val COUNT = 21
}

/**
 * One detected hand.
 *
 * [landmarks] are normalised image coordinates: x and y in 0..1 across the (upright) frame,
 * z is depth relative to the wrist on roughly the same scale as x. [worldLandmarks], when
 * present, are MediaPipe's metric 3D estimate of the same points (see [PoseClassifier] for how
 * little they are trusted).
 */
class HandObservation(
    val landmarks: List<Point3>,
    val imageWidth: Int,
    val imageHeight: Int,
    val worldLandmarks: List<Point3>? = null,
    val score: Float = 1f,
) {
    init {
        require(landmarks.size == HandJoint.COUNT) { "expected ${HandJoint.COUNT} landmarks, got ${landmarks.size}" }
        require(worldLandmarks == null || worldLandmarks.size == HandJoint.COUNT) { "expected ${HandJoint.COUNT} world landmarks, got ${worldLandmarks?.size}" }
        require(imageWidth > 0 && imageHeight > 0) { "image size must be positive" }
    }
}

enum class Pose { OPEN_PALM, FIST, OTHER }

data class PoseReading(
    val pose: Pose,
    /** 0 = tight fist, 1 = fully open; continuous, for animating the grab. */
    val openness: Float,
    val extendedFingers: Int,
    val curledFingers: Int,
    /** Largest side of the hand's bounding box divided by the short side of the frame. */
    val handSize: Float,
    val centerX: Float,
    val centerY: Float,
)

/**
 * Thresholds. On real hands (HandModelTest) straight fingers bend at most 7 degrees at the middle
 * joint and 12 degrees in total, with a reach of 1.32 or more; curled fingers bend 108 degrees or
 * more with a reach of 0.77 or less. The wide gap leaves room for relaxed hands, sensor noise
 * and the perspective of a hand tilted over the phone.
 */
data class PoseConfig(
    /** A finger is extended when its middle joint bends less than this (degrees)... */
    val extendedMaxPipBend: Float = 45f,
    /** ...its middle and end joints together bend less than this... */
    val extendedMaxTotalBend: Float = 80f,
    /** ...and its tip is clearly farther from the wrist than its middle joint. */
    val extendedMinReach: Float = 1.10f,
    /** A finger is curled when its middle joint bends more than this... */
    val curledMinPipBend: Float = 60f,
    /** ...or its tip has folded back to be no farther from the wrist than its middle joint. */
    val curledMaxReach: Float = 1.0f,
    /**
     * Open palm: at least this many fingers extended and none curled. One finger may be
     * ambiguous (noise on short finger bones), but a curled finger means it is not an open hand.
     */
    val openMinExtended: Int = 3,
    /** Fist: at least this many fingers curled and none extended (so pointing is never a fist). */
    val fistMinCurled: Int = 3,
)

/**
 * Classifies a hand as an open palm, a fist, or something else, from joint geometry alone.
 * Angles and distance ratios do not change with the hand's size, distance or rotation, so the
 * same thresholds work for any hand at any angle over the phone.
 *
 * Each finger is judged on the image landmarks first: on real photos they separate straight and
 * curled fingers by a wide margin. MediaPipe's metric 3D estimate is only a tie-breaker, and only
 * in one direction: it may vouch that a finger the image left undecided is straight (perspective
 * can leave a relaxed hand tilted close to the lens undecided), but it never overrules the image.
 * On a real photo its depth guess bent a straight index finger by 70 degrees on one hand and not
 * on the mirror image, which would have made every open palm of that hand read as "not open".
 */
class PoseClassifier(private val config: PoseConfig = PoseConfig()) {
    private class Finger(val mcp: Int, val pip: Int, val dip: Int, val tip: Int)

    private enum class Verdict { EXTENDED, CURLED, UNSURE }

    private class Shape(val verdict: Verdict, val reach: Float)

    private val fingers = listOf(
        Finger(HandJoint.INDEX_MCP, HandJoint.INDEX_PIP, HandJoint.INDEX_DIP, HandJoint.INDEX_TIP),
        Finger(HandJoint.MIDDLE_MCP, HandJoint.MIDDLE_PIP, HandJoint.MIDDLE_DIP, HandJoint.MIDDLE_TIP),
        Finger(HandJoint.RING_MCP, HandJoint.RING_PIP, HandJoint.RING_DIP, HandJoint.RING_TIP),
        Finger(HandJoint.PINKY_MCP, HandJoint.PINKY_PIP, HandJoint.PINKY_DIP, HandJoint.PINKY_TIP),
    )

    fun classify(hand: HandObservation): PoseReading {
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (lm in hand.landmarks) {
            minX = min(minX, lm.x); maxX = max(maxX, lm.x)
            minY = min(minY, lm.y); maxY = max(maxY, lm.y)
        }
        val boxW = (maxX - minX) * hand.imageWidth
        val boxH = (maxY - minY) * hand.imageHeight
        val handSize = max(boxW, boxH) / min(hand.imageWidth, hand.imageHeight)
        val cx = ((minX + maxX) / 2f).coerceIn(0f, 1f)
        val cy = ((minY + maxY) / 2f).coerceIn(0f, 1f)

        val image = shapes(imageGeometry(hand)) ?: return PoseReading(Pose.OTHER, 0f, 0, 0, handSize, cx, cy)
        val world = hand.worldLandmarks?.let { shapes(it) }
        var extended = 0
        var curled = 0
        var openness = 0f
        for (i in fingers.indices) {
            val own = image[i].verdict
            val verdict = if (own == Verdict.UNSURE && world?.get(i)?.verdict == Verdict.EXTENDED) Verdict.EXTENDED else own
            if (verdict == Verdict.EXTENDED) extended++
            if (verdict == Verdict.CURLED) curled++
            openness += ((image[i].reach - OPENNESS_CLOSED_REACH) / (OPENNESS_OPEN_REACH - OPENNESS_CLOSED_REACH)).coerceIn(0f, 1f)
        }
        val pose = when {
            extended >= config.openMinExtended && curled == 0 -> Pose.OPEN_PALM
            curled >= config.fistMinCurled && extended == 0 -> Pose.FIST
            else -> Pose.OTHER
        }
        return PoseReading(pose, openness / fingers.size, extended, curled, handSize, cx, cy)
    }

    /** Each finger's verdict and reach, or null when the points are degenerate (all in one place). */
    private fun shapes(pts: List<Point3>): List<Shape>? {
        val wrist = pts[HandJoint.WRIST]
        return fingers.map { f ->
            val m = pts[f.mcp]
            val p = pts[f.pip]
            val d = pts[f.dip]
            val t = pts[f.tip]
            val pipToWrist = dist(p, wrist)
            if (pipToWrist < 1e-6f || dist(m, p) < 1e-6f || dist(p, d) < 1e-6f || dist(d, t) < 1e-6f) return null
            val pipBend = bend(m, p, d)
            val dipBend = bend(p, d, t)
            val reach = dist(t, wrist) / pipToWrist
            val verdict = when {
                pipBend <= config.extendedMaxPipBend && pipBend + dipBend <= config.extendedMaxTotalBend && reach >= config.extendedMinReach -> Verdict.EXTENDED
                pipBend >= config.curledMinPipBend || reach <= config.curledMaxReach -> Verdict.CURLED
                else -> Verdict.UNSURE
            }
            Shape(verdict, reach)
        }
    }

    /** Image landmarks in square pixels; z shares x's scale, so foreshortened fingers keep their length. */
    private fun imageGeometry(hand: HandObservation): List<Point3> {
        val w = hand.imageWidth.toFloat()
        val h = hand.imageHeight.toFloat()
        return hand.landmarks.map { Point3(it.x * w, it.y * h, it.z * w) }
    }

    companion object {
        /** Tip-to-wrist / PIP-to-wrist ratio of a tightly closed finger (openness 0). */
        const val OPENNESS_CLOSED_REACH = 0.75f

        /** The same ratio for a straight finger (openness 1). */
        const val OPENNESS_OPEN_REACH = 1.30f

        fun dist(a: Point3, b: Point3): Float {
            val dx = a.x - b.x
            val dy = a.y - b.y
            val dz = a.z - b.z
            return sqrt(dx * dx + dy * dy + dz * dz)
        }

        /** How far the path a→b→c turns at b, in degrees: 0 when straight, 180 when folded back. */
        fun bend(a: Point3, b: Point3, c: Point3): Float {
            val ux = b.x - a.x
            val uy = b.y - a.y
            val uz = b.z - a.z
            val vx = c.x - b.x
            val vy = c.y - b.y
            val vz = c.z - b.z
            val nu = sqrt(ux * ux + uy * uy + uz * uz)
            val nv = sqrt(vx * vx + vy * vy + vz * vz)
            if (nu < 1e-9f || nv < 1e-9f) return 0f
            val cos = ((ux * vx + uy * vy + uz * vz) / (nu * nv)).coerceIn(-1f, 1f)
            return Math.toDegrees(acos(cos.toDouble())).toFloat()
        }
    }
}
