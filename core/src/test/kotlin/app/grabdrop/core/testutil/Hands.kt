package app.grabdrop.core.testutil

import app.grabdrop.core.gesture.HandJoint
import app.grabdrop.core.gesture.HandObservation
import app.grabdrop.core.gesture.Point3
import java.util.Random
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A kinematic hand: anatomically proportioned bones, with flexion at every finger joint.
 * Produces the same 21 landmarks MediaPipe reports, in metres (world) and as a camera image.
 */
object SyntheticHand {
    data class FingerPose(val mcp: Double, val pip: Double, val dip: Double, val spread: Double = 0.0)

    data class HandPose(val index: FingerPose, val middle: FingerPose, val ring: FingerPose, val pinky: FingerPose, val thumbFlex: Double = 0.0)

    private class FingerBones(val mcpX: Double, val mcpY: Double, val l1: Double, val l2: Double, val l3: Double)

    /**
     * One person's hand proportions: a multiplier on every finger bone (index, middle, ring, pinky;
     * three bones each, knuckle outwards), on the thumb's three bones and on the palm's width. The
     * average hand is all ones; [random] draws a plausible other person.
     */
    class HandShape(val fingers: DoubleArray, val thumb: DoubleArray, val palmWidth: Double) {
        init {
            require(fingers.size == 12 && thumb.size == 3) { "12 finger bones and 3 thumb bones" }
        }

        companion object {
            val AVERAGE = HandShape(DoubleArray(12) { 1.0 }, DoubleArray(3) { 1.0 }, 1.0)

            /**
             * Another person: every bone [boneSd] apart on its own (log scale) on top of a shared
             * finger-length factor [fingerSd] apart, and a palm width [palmSd] apart.
             */
            fun random(random: Random, boneSd: Double = 0.05, fingerSd: Double = 0.04, palmSd: Double = 0.04): HandShape {
                val shared = random.nextGaussian() * fingerSd
                return HandShape(
                    DoubleArray(12) { Math.exp(shared + random.nextGaussian() * boneSd) },
                    DoubleArray(3) { Math.exp(shared + random.nextGaussian() * boneSd) },
                    Math.exp(random.nextGaussian() * palmSd),
                )
            }
        }
    }

    // Millimetres, wrist at the origin, fingers pointing along +y, palm facing +z.
    private val index = FingerBones(-20.0, 85.0, 39.0, 22.0, 18.0)
    private val middle = FingerBones(0.0, 90.0, 44.0, 26.0, 18.0)
    private val ring = FingerBones(18.0, 85.0, 41.0, 26.0, 18.0)
    private val pinky = FingerBones(34.0, 75.0, 32.0, 18.0, 16.0)

    fun open(spreadDeg: Double = 10.0) = HandPose(
        FingerPose(4.0, 3.0, 2.0, -spreadDeg), FingerPose(3.0, 2.0, 2.0, 0.0),
        FingerPose(4.0, 3.0, 2.0, spreadDeg * 0.7), FingerPose(5.0, 4.0, 3.0, spreadDeg * 1.4),
    )

    fun relaxedOpen() = HandPose(
        FingerPose(15.0, 15.0, 10.0, -6.0), FingerPose(14.0, 14.0, 9.0), FingerPose(16.0, 16.0, 10.0, 5.0), FingerPose(18.0, 18.0, 12.0, 9.0),
    )

    fun fist() = HandPose(
        FingerPose(82.0, 100.0, 60.0), FingerPose(85.0, 102.0, 62.0), FingerPose(85.0, 100.0, 60.0), FingerPose(80.0, 98.0, 58.0), thumbFlex = 45.0,
    )

    fun looseFist() = HandPose(
        FingerPose(55.0, 80.0, 45.0), FingerPose(58.0, 82.0, 48.0), FingerPose(58.0, 80.0, 45.0), FingerPose(55.0, 78.0, 44.0), thumbFlex = 30.0,
    )

    /** Fingers half-bent like a claw: neither open nor closed. */
    fun claw() = HandPose(
        FingerPose(0.0, 52.0, 40.0), FingerPose(0.0, 52.0, 40.0), FingerPose(0.0, 52.0, 40.0), FingerPose(0.0, 52.0, 40.0),
    )

    fun pointing() = fist().copy(index = FingerPose(3.0, 2.0, 2.0))
    fun victory() = fist().copy(index = FingerPose(3.0, 2.0, 2.0, -8.0), middle = FingerPose(3.0, 2.0, 2.0, 6.0))
    fun thumbsUp() = fist().copy(thumbFlex = 0.0)

    /** World landmarks in metres, before rotation. */
    fun worldMm(pose: HandPose, shape: HandShape = HandShape.AVERAGE): List<DoubleArray> {
        val pts = Array(HandJoint.COUNT) { DoubleArray(3) }
        pts[HandJoint.WRIST] = doubleArrayOf(0.0, 0.0, 0.0)
        // Thumb: a chain angled out from the base of the palm.
        val tf = Math.toRadians(pose.thumbFlex)
        val base = doubleArrayOf(-22.0 * shape.palmWidth, 22.0, 6.0)
        val dir0 = norm(doubleArrayOf(-0.75, 0.62, 0.22))
        val bend = norm(doubleArrayOf(0.85, 0.35, -0.4))
        fun thumbDir(k: Double): DoubleArray = norm(doubleArrayOf(
            dir0[0] * cos(tf * k) + bend[0] * sin(tf * k),
            dir0[1] * cos(tf * k) + bend[1] * sin(tf * k),
            dir0[2] * cos(tf * k) + bend[2] * sin(tf * k),
        ))
        pts[HandJoint.THUMB_CMC] = base
        pts[HandJoint.THUMB_MCP] = add(base, scale(thumbDir(0.3), 35.0 * shape.thumb[0]))
        pts[HandJoint.THUMB_IP] = add(pts[HandJoint.THUMB_MCP], scale(thumbDir(1.0), 32.0 * shape.thumb[1]))
        pts[HandJoint.THUMB_TIP] = add(pts[HandJoint.THUMB_IP], scale(thumbDir(1.8), 25.0 * shape.thumb[2]))
        finger(pts, HandJoint.INDEX_MCP, index, pose.index, shape, 0)
        finger(pts, HandJoint.MIDDLE_MCP, middle, pose.middle, shape, 1)
        finger(pts, HandJoint.RING_MCP, ring, pose.ring, shape, 2)
        finger(pts, HandJoint.PINKY_MCP, pinky, pose.pinky, shape, 3)
        return pts.toList()
    }

    private fun finger(pts: Array<DoubleArray>, mcpIndex: Int, bones: FingerBones, pose: FingerPose, shape: HandShape, which: Int) {
        val s = Math.toRadians(pose.spread)
        fun dir(theta: Double) = doubleArrayOf(sin(s) * cos(theta), cos(s) * cos(theta), -sin(theta))
        val t1 = Math.toRadians(pose.mcp)
        val t2 = t1 + Math.toRadians(pose.pip)
        val t3 = t2 + Math.toRadians(pose.dip)
        val mcp = doubleArrayOf(bones.mcpX * shape.palmWidth, bones.mcpY, 0.0)
        val pip = add(mcp, scale(dir(t1), bones.l1 * shape.fingers[3 * which]))
        val dip = add(pip, scale(dir(t2), bones.l2 * shape.fingers[3 * which + 1]))
        val tip = add(dip, scale(dir(t3), bones.l3 * shape.fingers[3 * which + 2]))
        pts[mcpIndex] = mcp
        pts[mcpIndex + 1] = pip
        pts[mcpIndex + 2] = dip
        pts[mcpIndex + 3] = tip
    }

    /**
     * Builds an observation: rotates the hand by a random 3D rotation (or [rotation] if given),
     * scales it, adds sensor noise, then projects it into a [width]x[height] camera image with the
     * hand [distanceMm] from the lens.
     */
    fun observe(
        pose: HandPose,
        random: Random? = null,
        rotation: Array<DoubleArray>? = null,
        scale: Double = 1.0,
        noiseMm: Double = 0.0,
        distanceMm: Double = 300.0,
        width: Int = 640,
        height: Int = 480,
        includeWorld: Boolean = true,
        shape: HandShape = HandShape.AVERAGE,
        /**
         * How depth is scaled. False: each point's own perspective, like x and y. True: measured from
         * the wrist and scaled by the wrist's distance, the way MediaPipe's model reports depth (from
         * its crop of the hand), which HandPrint's perspective correction assumes.
         */
        depthFromWrist: Boolean = false,
    ): HandObservation {
        val r = rotation ?: (if (random != null) randomRotation(random) else identity())
        val world = worldMm(pose, shape).map { p ->
            val q = mul(r, scale(p, scale))
            if (noiseMm > 0 && random != null) doubleArrayOf(q[0] + random.nextGaussian() * noiseMm, q[1] + random.nextGaussian() * noiseMm, q[2] + random.nextGaussian() * noiseMm) else q
        }
        // Centre the hand in front of the camera; camera looks along -z, focal length ~ image width.
        val cx = world.map { it[0] }.average()
        val cy = world.map { it[1] }.average()
        val focal = width.toDouble()
        val wrist = world[HandJoint.WRIST]
        val image = world.map { p ->
            val x = p[0] - cx
            val y = p[1] - cy
            val depth = distanceMm - p[2]
            // MediaPipe's z uses the same scale as x (normalised by image width); nearer is smaller.
            val z = if (depthFromWrist) -(focal * (p[2] - wrist[2]) / (distanceMm - wrist[2])) else -(focal * p[2] / depth)
            Point3(
                ((width / 2.0 + focal * x / depth) / width).toFloat(),
                ((height / 2.0 - focal * y / depth) / height).toFloat(),
                (z / width).toFloat(),
            )
        }
        val worldPoints = if (includeWorld) world.map { Point3((it[0] / 1000).toFloat(), (it[1] / 1000).toFloat(), (it[2] / 1000).toFloat()) } else null
        return HandObservation(image, width, height, worldPoints)
    }

    /**
     * A hand hovering over a phone that lies flat on a table, as GrabDrop's camera sees it: palm or
     * back of the hand towards the lens, tilted by up to [maxTiltDeg], coming from any side of the
     * screen, any hand size from 0.75 to 1.25 of average, with its nearest point 10 to 25 cm from
     * the lens. (Arbitrary 3D rotations also include fingers aimed into the lens from a few
     * centimetres away, where no camera-based hand reading means anything.)
     */
    fun overPhone(
        pose: HandPose,
        random: Random,
        noiseMm: Double = 1.5,
        maxTiltDeg: Double = 60.0,
        includeWorld: Boolean = true,
        shape: HandShape = HandShape.AVERAGE,
        /** Hand size against the average; drawn from 0.75 to 1.25 when null (after the rotation, as always). */
        scale: Double? = null,
        depthFromWrist: Boolean = false,
    ): HandObservation {
        val rotation = overPhoneRotation(random, maxTiltDeg)
        val size = scale ?: (0.75 + random.nextDouble() * 0.5)
        val distance = overPhoneDistance(pose, rotation, size, random)
        return observe(pose, random, rotation, size, noiseMm, distance, includeWorld = includeWorld, shape = shape, depthFromWrist = depthFromWrist)
    }

    /** A distance that puts the hand's nearest point 10 to 25 cm from the lens. */
    fun overPhoneDistance(pose: HandPose, rotation: Array<DoubleArray>, scale: Double, random: Random): Double =
        worldMm(pose).maxOf { mul(rotation, scale(it, scale))[2] } + 100.0 + random.nextDouble() * 150.0

    /** Palm or back of the hand towards the lens, tilted by up to [maxTiltDeg], turned to any side. */
    fun overPhoneRotation(random: Random, maxTiltDeg: Double = 60.0): Array<DoubleArray> {
        val flip = if (random.nextBoolean()) arrayOf(doubleArrayOf(-1.0, 0.0, 0.0), doubleArrayOf(0.0, 1.0, 0.0), doubleArrayOf(0.0, 0.0, -1.0)) else identity()
        val axis = random.nextDouble() * 2 * Math.PI
        // Uniform over the cap of allowed palm directions, so steep tilts are sampled as often as they occur.
        val tilt = Math.acos(1 - random.nextDouble() * (1 - cos(Math.toRadians(maxTiltDeg))))
        return matMul(rotationZ(random.nextDouble() * 360.0), matMul(axisRotation(doubleArrayOf(cos(axis), sin(axis), 0.0), tilt), flip))
    }

    private fun axisRotation(u: DoubleArray, angle: Double): Array<DoubleArray> {
        val c = cos(angle)
        val s = sin(angle)
        val t = 1 - c
        return arrayOf(
            doubleArrayOf(t * u[0] * u[0] + c, t * u[0] * u[1] - s * u[2], t * u[0] * u[2] + s * u[1]),
            doubleArrayOf(t * u[0] * u[1] + s * u[2], t * u[1] * u[1] + c, t * u[1] * u[2] - s * u[0]),
            doubleArrayOf(t * u[0] * u[2] - s * u[1], t * u[1] * u[2] + s * u[0], t * u[2] * u[2] + c),
        )
    }

    private fun matMul(a: Array<DoubleArray>, b: Array<DoubleArray>) = Array(3) { i -> DoubleArray(3) { j -> a[i][0] * b[0][j] + a[i][1] * b[1][j] + a[i][2] * b[2][j] } }

    fun randomRotation(random: Random): Array<DoubleArray> {
        // Uniform random unit quaternion (Shoemake).
        val u1 = random.nextDouble()
        val u2 = random.nextDouble() * 2 * Math.PI
        val u3 = random.nextDouble() * 2 * Math.PI
        val a = sqrt(1 - u1)
        val b = sqrt(u1)
        val w = a * sin(u2)
        val x = a * cos(u2)
        val y = b * sin(u3)
        val z = b * cos(u3)
        return arrayOf(
            doubleArrayOf(1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)),
            doubleArrayOf(2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)),
            doubleArrayOf(2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)),
        )
    }

    fun rotationZ(deg: Double): Array<DoubleArray> {
        val t = Math.toRadians(deg)
        return arrayOf(doubleArrayOf(cos(t), -sin(t), 0.0), doubleArrayOf(sin(t), cos(t), 0.0), doubleArrayOf(0.0, 0.0, 1.0))
    }

    private fun identity() = arrayOf(doubleArrayOf(1.0, 0.0, 0.0), doubleArrayOf(0.0, 1.0, 0.0), doubleArrayOf(0.0, 0.0, 1.0))
    private fun mul(m: Array<DoubleArray>, v: DoubleArray) = DoubleArray(3) { i -> m[i][0] * v[0] + m[i][1] * v[1] + m[i][2] * v[2] }
    private fun add(a: DoubleArray, b: DoubleArray) = doubleArrayOf(a[0] + b[0], a[1] + b[1], a[2] + b[2])
    private fun scale(a: DoubleArray, s: Double) = doubleArrayOf(a[0] * s, a[1] * s, a[2] * s)
    private fun norm(a: DoubleArray): DoubleArray {
        val n = sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2])
        return doubleArrayOf(a[0] / n, a[1] / n, a[2] / n)
    }
}

/** Parses MediaPipe's landmark ground-truth files (protobuf text format). */
object LandmarkFixtures {
    data class Sizes(val width: Int, val height: Int)

    // Pixel sizes of the photos the landmarks were measured on.
    private val sizes = mapOf(
        "fist" to Sizes(358, 354), "thumb_up" to Sizes(382, 406),
        "victory" to Sizes(342, 362), "pointing_up" to Sizes(358, 376),
    )

    fun load(name: String): HandObservation {
        val text = LandmarkFixtures::class.java.getResourceAsStream("/landmarks/${name}_landmarks.pbtxt")!!
            .bufferedReader().readText()
        val image = block(text, "landmarks {")
        val world = block(text, "world_landmarks {")
        val size = sizes.getValue(name)
        return HandObservation(points(image), size.width, size.height, points(world))
    }

    private fun block(text: String, header: String): String {
        val start = text.indexOf(header)
        require(start >= 0) { "missing $header" }
        var depth = 0
        for (i in start until text.length) {
            if (text[i] == '{') depth++
            if (text[i] == '}') {
                depth--
                if (depth == 0) return text.substring(start, i + 1)
            }
        }
        error("unterminated block")
    }

    private fun points(block: String): List<Point3> {
        val re = Regex("""landmark\s*\{\s*x:\s*([-\d.eE+]+)\s*y:\s*([-\d.eE+]+)\s*z:\s*([-\d.eE+]+)""")
        val pts = re.findAll(block).map { Point3(it.groupValues[1].toFloat(), it.groupValues[2].toFloat(), it.groupValues[3].toFloat()) }.toList()
        require(pts.size == HandJoint.COUNT) { "expected 21 landmarks, found ${pts.size}" }
        return pts
    }
}
