package app.grabdrop.core.gesture

import app.grabdrop.core.testutil.LandmarkFixtures
import app.grabdrop.core.testutil.SyntheticHand
import app.grabdrop.core.testutil.SyntheticHand.HandShape
import java.util.Base64
import java.util.Random
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HandPrintTest {
    /** The synthetic camera's focal length: [SyntheticHand.observe] uses the frame's width (640). */
    private val focal = 640.0

    private fun print(obs: HandObservation, f: Double = focal) = assertNotNull(HandPrint.of(obs, f))

    /** One gesture's print as the app takes it: the median over [frames] frames of an open hand. */
    private fun gesture(shape: HandShape, random: Random, frames: Int = 9, noiseMm: Double = 2.0, tiltDeg: Double = 30.0, size: Double = 1.0): HandPrint {
        val prints = (0 until frames).map {
            print(SyntheticHand.overPhone(SyntheticHand.open(), random, noiseMm = noiseMm, maxTiltDeg = tiltDeg, shape = shape, scale = size, depthFromWrist = true))
        }
        return assertNotNull(HandPrint.aggregate(prints))
    }

    @Test
    fun whereTheHandIsHowLargeAndHowItIsTurnedDoNotChangeItsPrint() {
        // Far from the lens (no perspective to speak of), no noise: only position, size and roll vary.
        val reference = print(SyntheticHand.observe(SyntheticHand.open(), distanceMm = 4000.0, depthFromWrist = true))
        for (deg in listOf(0.0, 37.0, 90.0, 180.0, 255.0)) for (scale in listOf(0.8, 1.0, 1.25)) {
            val p = print(SyntheticHand.observe(SyntheticHand.open(), rotation = SyntheticHand.rotationZ(deg), scale = scale, distanceMm = 4000.0, depthFromWrist = true))
            assertTrue(reference.distanceTo(p) < 0.005, "rolled $deg, scaled $scale: ${reference.distanceTo(p)}")
        }
    }

    @Test
    fun undoingTheCamerasPerspectiveKeepsATiltedHandCloseToItself() {
        // A hand 25 cm from the lens, tilted 35 degrees one way and then the other: its near fingers look
        // longer than its far ones. With the focal length the print undoes most of that; without, it cannot.
        val a = SyntheticHand.observe(SyntheticHand.open(), rotation = tiltAbout(35.0), distanceMm = 250.0, depthFromWrist = true)
        val b = SyntheticHand.observe(SyntheticHand.open(), rotation = tiltAbout(-35.0), distanceMm = 250.0, depthFromWrist = true)
        val corrected = print(a).distanceTo(print(b))
        val uncorrected = print(a, 1e12).distanceTo(print(b, 1e12))
        assertTrue(corrected < 0.03, "corrected $corrected")
        assertTrue(uncorrected > 2 * corrected, "uncorrected $uncorrected, corrected $corrected")
        // A focal length 30% off (a phone whose camera is wider than assumed) still helps.
        val misjudged = print(a, focal * 0.7).distanceTo(print(b, focal * 0.7))
        assertTrue(misjudged < uncorrected, "misjudged $misjudged, uncorrected $uncorrected")
    }

    /** A tilt about the hand's own across axis (fingertips towards or away from the lens). */
    private fun tiltAbout(deg: Double): Array<DoubleArray> {
        val t = Math.toRadians(deg)
        return arrayOf(doubleArrayOf(1.0, 0.0, 0.0), doubleArrayOf(0.0, Math.cos(t), -Math.sin(t)), doubleArrayOf(0.0, Math.sin(t), Math.cos(t)))
    }

    @Test
    fun theMedianOfAGestureIsSteadierThanAnyOneFrame() {
        val random = Random(11)
        val truth = print(SyntheticHand.observe(SyntheticHand.open(), distanceMm = 4000.0, depthFromWrist = true))
        var singles = 0.0
        var medians = 0.0
        repeat(40) {
            val frames = (0 until 9).map { print(SyntheticHand.overPhone(SyntheticHand.open(), random, noiseMm = 2.0, maxTiltDeg = 20.0, scale = 1.0, depthFromWrist = true)) }
            singles += frames.map { truth.distanceTo(it) }.average()
            medians += truth.distanceTo(assertNotNull(HandPrint.aggregate(frames)))
        }
        assertTrue(medians < singles * 0.7, "median ${medians / 40} vs single frame ${singles / 40}")
    }

    @Test
    fun aFewWildFramesDoNotMoveTheMedian() {
        val steady = print(SyntheticHand.observe(SyntheticHand.open(), distanceMm = 4000.0, depthFromWrist = true))
        val wild = print(SyntheticHand.observe(SyntheticHand.open(), distanceMm = 4000.0, shape = HandShape(DoubleArray(12) { 1.6 }, DoubleArray(3) { 0.6 }, 1.4), depthFromWrist = true))
        val median = assertNotNull(HandPrint.aggregate(List(5) { steady } + List(2) { wild }))
        assertEquals(0.0, steady.distanceTo(median), 1e-12)
        assertNull(HandPrint.aggregate(listOf(steady, steady)), "two frames are too few")
        assertNull(HandPrint.aggregate(emptyList()))
        assertNotNull(HandPrint.aggregate(listOf(steady, steady), minimumFrames = 2))
    }

    /**
     * The honest limit, measured on synthetic people (each bone 5% apart on its own, plus a shared 4%
     * finger length and a 4% palm width), MediaPipe-like 2 mm jitter, nine frames, tilts up to 30
     * degrees, as the camera sees a hand over a phone: one hand is about half as far from itself as
     * from another person's. Good enough to say which of two catching hands grabbed, not to tell
     * every two people apart; GrabDrop uses it only to break a tie between two phones catching.
     */
    @Test
    fun anotherPersonsHandIsUsuallyFurtherAwayThanTheSameHand() {
        val random = Random(5)
        val same = ArrayList<Double>()
        val other = ArrayList<Double>()
        var closerToItself = 0
        val trials = 300
        repeat(trials) {
            val a = HandShape.random(random)
            val b = HandShape.random(random)
            val size = 0.8 + random.nextDouble() * 0.4
            val grab = gesture(a, random, size = size)
            val drop = gesture(a, random, size = size)
            val stranger = gesture(b, random, size = size)
            same += grab.distanceTo(drop)
            other += grab.distanceTo(stranger)
            if (grab.distanceTo(drop) < grab.distanceTo(stranger)) closerToItself++
        }
        same.sort()
        other.sort()
        val sameMedian = same[trials / 2]
        val otherMedian = other[trials / 2]
        println("same hand: median %.3f, 95th %.3f; other hand: 5th %.3f, median %.3f; closer to itself %d of %d".format(
            sameMedian, same[trials * 95 / 100], other[trials * 5 / 100], otherMedian, closerToItself, trials))
        assertTrue(otherMedian > 1.5 * sameMedian, "other $otherMedian vs same $sameMedian")
        assertTrue(closerToItself >= trials * 0.75, "closer to itself in only $closerToItself of $trials")
        assertTrue(same.count { it <= HandPrint.SAME_HAND } >= trials * 0.85, "same hand within the threshold: ${same.count { it <= HandPrint.SAME_HAND }} of $trials")
    }

    /**
     * Landmarks MediaPipe found on the emulator in its own test photos: one person's left hand, twice
     * (fingers up, and fingers down with the thumb bent), in the photo, in its mirror image (MediaPipe's
     * "right_hands.jpg") and in that turned by 90 and 180 degrees. All of it is one hand.
     */
    @Test
    fun oneRealHandInDifferentPhotosMatchesItself() {
        val text = LandmarkFixtures::class.java.getResourceAsStream("/landmarks/device_captures.json")!!.bufferedReader().readText()
        @Suppress("UNCHECKED_CAST")
        val hands = (app.grabdrop.core.json.Json.parse(text) as List<Map<String, Any?>>).filter { it["expected"] == "OPEN_PALM" }
        assertEquals(5, hands.size)
        @Suppress("UNCHECKED_CAST")
        val prints = hands.associate { h ->
            val pts = (h["image"] as List<List<Double>>).map { Point3(it[0].toFloat(), it[1].toFloat(), it[2].toFloat()) }
            h["label"] as String to assertNotNull(HandPrint.of(HandObservation(pts, (h["width"] as Long).toInt(), (h["height"] as Long).toInt())))
        }
        val labels = prints.keys.toList()
        var worstAsSeen = 0.0
        var worstMirrored = 0.0
        for (i in labels.indices) for (j in i + 1 until labels.size) {
            val d = prints.getValue(labels[i]).distanceTo(prints.getValue(labels[j]))
            val mirrored = labels[i].substringBefore('_') != labels[j].substringBefore('_')
            println("%.3f  %s vs %s%s".format(d, labels[i], labels[j], if (mirrored) " (one is the mirror image)" else ""))
            if (mirrored) worstMirrored = maxOf(worstMirrored, d) else worstAsSeen = maxOf(worstAsSeen, d)
        }
        // As a camera sees it (turned, or the other pose): close. Against its mirror image MediaPipe reads
        // the hand as the other hand and places the joints differently: further apart, still within.
        assertTrue(worstAsSeen <= 0.03, "worst pair as seen $worstAsSeen")
        assertTrue(worstMirrored <= HandPrint.SAME_HAND, "worst pair with a mirror image $worstMirrored")
    }

    @Test
    fun aPrintCrossesTheWireIntact() {
        val random = Random(3)
        repeat(50) {
            val p = gesture(HandShape.random(random), random)
            val text = p.encode()
            assertTrue(text.length <= 32, text)
            val back = assertNotNull(HandPrint.decode(text))
            assertTrue(p.distanceTo(back) < 0.001, "quantisation ${p.distanceTo(back)}")
            assertEquals(back, HandPrint.decode(back.encode()), "a decoded print encodes to itself")
        }
    }

    @Test
    fun anythingThatIsNotAPrintIsRefused() {
        val good = print(SyntheticHand.observe(SyntheticHand.open(), distanceMm = 4000.0, depthFromWrist = true)).encode()
        assertNull(HandPrint.decode(null))
        assertNull(HandPrint.decode(""))
        assertNull(HandPrint.decode("not base64!"))
        assertNull(HandPrint.decode(good.dropLast(4)), "too short")
        assertNull(HandPrint.decode(good + "AAAA"), "too long")
        assertNull(HandPrint.decode("A".repeat(10_000)), "huge")
        // Every value at the 16-bit limit: spans 16 times the palm are not a hand.
        val extreme = Base64.getEncoder().withoutPadding().encodeToString(ByteArray(HandPrint.FEATURES.size * 2) { if (it % 2 == 0) 0x7f else -1 })
        assertNull(HandPrint.decode(extreme))
        val zeros = Base64.getEncoder().withoutPadding().encodeToString(ByteArray(HandPrint.FEATURES.size * 2))
        assertNotNull(HandPrint.decode(zeros), "all spans as long as the palm is odd but possible")
    }

    @Test
    fun aHandThatCannotBeMeasuredHasNoPrint() {
        val open = SyntheticHand.observe(SyntheticHand.open(), distanceMm = 4000.0)
        assertNull(HandPrint.of(open.landmarks.take(20).map { doubleArrayOf(it.x.toDouble(), it.y.toDouble(), it.z.toDouble()) }), "20 points")
        val collapsed = List(HandJoint.COUNT) { Point3(0.5f, 0.5f, 0f) }
        assertNull(HandPrint.of(HandObservation(collapsed, 640, 480)), "every point in one place")
        val tiny = open.landmarks.map { Point3(0.5f + (it.x - 0.5f) * 0.05f, 0.5f + (it.y - 0.5f) * 0.05f, it.z * 0.05f) }
        assertNull(HandPrint.of(HandObservation(tiny, 640, 480)), "a palm a few pixels long")
        val tipOnJoint = open.landmarks.toMutableList().also { it[HandJoint.PINKY_TIP] = it[HandJoint.PINKY_DIP] }
        assertNotNull(HandPrint.of(HandObservation(tipOnJoint, 640, 480)), "a fingertip bone of zero length: the finger still has a length")
        val knuckleOnJoint = open.landmarks.toMutableList().also { it[HandJoint.PINKY_PIP] = it[HandJoint.PINKY_MCP] }
        assertNull(HandPrint.of(HandObservation(knuckleOnJoint, 640, 480)), "a long bone of zero length is measured on its own")
        val pinkyFolded = open.landmarks.toMutableList().also { lm -> for (j in HandJoint.PINKY_PIP..HandJoint.PINKY_TIP) lm[j] = lm[HandJoint.PINKY_MCP] }
        assertNull(HandPrint.of(HandObservation(pinkyFolded, 640, 480)), "a pinky of length zero")
    }

    @Test
    fun theRealGroundTruthFistIsMeasurableButFarFromAnOpenHand() {
        // A print is only taken from open hands in the app; a fist's "finger lengths" are the folded
        // fingers' outlines, nothing like the same hand open.
        val fist = assertNotNull(HandPrint.of(LandmarkFixtures.load("fist")))
        val open = print(SyntheticHand.observe(SyntheticHand.open(), distanceMm = 4000.0, depthFromWrist = true))
        assertTrue(fist.distanceTo(open) > HandPrint.SAME_HAND, "${fist.distanceTo(open)}")
        assertTrue(abs(fist.size - open.size) == 0)
    }
}
