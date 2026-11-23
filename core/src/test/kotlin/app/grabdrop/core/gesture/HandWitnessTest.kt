package app.grabdrop.core.gesture

import app.grabdrop.core.testutil.SyntheticHand
import app.grabdrop.core.testutil.SyntheticHand.HandShape
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HandWitnessTest {
    private val classifier = PoseClassifier()
    private val random = Random(9)

    private fun feed(w: HandWitness, t: Long, pose: SyntheticHand.HandPose, shape: HandShape = HandShape.AVERAGE, size: Double = 1.0) {
        val obs = SyntheticHand.overPhone(pose, random, noiseMm = 1.5, maxTiltDeg = 20.0, shape = shape, scale = size, depthFromWrist = true)
        w.frame(t, obs, classifier.classify(obs), focalPx = 640.0)
    }

    private val truth = HandPrint.of(SyntheticHand.observe(SyntheticHand.open(), distanceMm = 4000.0, depthFromWrist = true), 640.0)!!

    @Test
    fun aGrabIsDescribedByTheOpenHandHeldBeforeTheFist() {
        val w = HandWitness()
        for (t in 0L..1000L step 50) feed(w, t, SyntheticHand.open())
        for (t in 1050L..1300L step 50) feed(w, t, SyntheticHand.fist())
        val s = w.grab(1300)
        val print = assertNotNull(s.print)
        assertTrue(print.distanceTo(truth) < 0.04, "${print.distanceTo(truth)}")
        assertTrue(s.reach!! in 0.05f..1f, "${s.reach}")
    }

    @Test
    fun aReleaseIsDescribedOnlyByTheHandThatJustOpened() {
        val w = HandWitness()
        // An open hand long ago (another person, say), then this hand opening now.
        for (t in 0L..500L step 50) feed(w, t, SyntheticHand.open(), HandShape(DoubleArray(12) { 1.3 }, DoubleArray(3) { 1.3 }, 1.2))
        for (t in 3000L..3300L step 50) feed(w, t, SyntheticHand.fist())
        for (t in 3350L..3550L step 50) feed(w, t, SyntheticHand.open())
        val s = w.release(3550)
        val print = assertNotNull(s.print)
        assertTrue(print.distanceTo(truth) < 0.05, "only the recent frames count: ${print.distanceTo(truth)}")
    }

    @Test
    fun aLargerHandReachesFurther() {
        // One hand, 20 cm from this phone's lens and 35 cm from the next phone's.
        val near = HandWitness()
        val far = HandWitness()
        for (t in 0L..300L step 50) {
            val a = SyntheticHand.observe(SyntheticHand.open(), random, noiseMm = 1.5, distanceMm = 200.0, depthFromWrist = true)
            val b = SyntheticHand.observe(SyntheticHand.open(), random, noiseMm = 1.5, distanceMm = 350.0, depthFromWrist = true)
            near.frame(t, a, classifier.classify(a), 640.0)
            far.frame(t, b, classifier.classify(b), 640.0)
        }
        val n = near.release(300).reach!!
        val f = far.release(300).reach!!
        assertTrue(n > f * 1.3, "near $n, far $f")
    }

    @Test
    fun tooFewOpenFramesGiveASizeButNoPrint() {
        val w = HandWitness()
        feed(w, 0, SyntheticHand.open())
        feed(w, 50, SyntheticHand.open())
        val s = w.release(60)
        assertNull(s.print)
        assertNotNull(s.reach)
    }

    @Test
    fun nothingSeenMeansNothingSaid() {
        val w = HandWitness()
        assertEquals(HandSighting(null, null), w.grab(1000))
        for (t in 0L..500L step 50) feed(w, t, SyntheticHand.fist())
        assertEquals(HandSighting(null, null), w.release(500), "fists are not kept")
        w.frame(600, null, null)
        assertEquals(HandSighting(null, null), w.release(600))
    }

    @Test
    fun framesOutOfOrderAndBeyondTheLimitAreDropped() {
        val w = HandWitness(maxFrames = 5)
        for (t in 0L..1000L step 50) feed(w, t, SyntheticHand.open())
        feed(w, 900, SyntheticHand.open())
        assertNotNull(w.grab(1000).print, "the newest five frames remain")
        assertEquals(HandSighting(null, null), w.release(2000), "and nothing newer than them")
        w.reset()
        assertEquals(HandSighting(null, null), w.grab(1000))
    }

    @Test
    fun handsTooSmallToCountAreNotKept() {
        val w = HandWitness(minHandSize = 5f)
        for (t in 0L..500L step 50) feed(w, t, SyntheticHand.open())
        assertEquals(HandSighting(null, null), w.grab(500))
    }

    @Test
    fun looksAreTakenFromTheSameFramesAsThePrint() {
        val w = HandWitness()
        fun look(v: Int) = HandLook.decode(java.util.Base64.getEncoder().withoutPadding().encodeToString(ByteArray(6) { if (it % 2 == 0) 0 else v.toByte() }))!!
        var t = 0L
        for (v in listOf(10, 11, 90, 12, 10)) {
            val obs = SyntheticHand.observe(SyntheticHand.open(), distanceMm = 300.0, depthFromWrist = true)
            val reading = classifier.classify(obs)
            assertTrue(w.wants(t, reading))
            w.frame(t, obs, reading, 640.0, look(v))
            t += 50
        }
        assertEquals(look(11), w.grab(t).look, "the median of 10, 11, 90, 12, 10")
        val fist = SyntheticHand.observe(SyntheticHand.fist(), distanceMm = 300.0, depthFromWrist = true)
        assertTrue(!w.wants(t + 50, classifier.classify(fist)), "a fist's picture is not read")
    }
}
