package app.grabdrop.core.gesture

import app.grabdrop.core.testutil.SyntheticHand
import java.util.Base64
import java.util.Random
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HandLookTest {
    private class ArrayPixels(override val width: Int, override val height: Int, val px: IntArray) : Pixels {
        override fun argb(x: Int, y: Int) = px[y * width + x]
    }

    private fun rgb(r: Int, g: Int, b: Int) = (0xff shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

    private val skin = rgb(205, 150, 125)
    private val redSleeve = rgb(170, 30, 40)
    private val navySleeve = rgb(30, 40, 90)
    private val greySleeve = rgb(120, 120, 125)

    /**
     * A camera frame of [hand]: the arm past the wrist in [sleeve], the palm and fingers in [skin], a
     * grey room around them; the whole picture under a light that scales red, green and blue by
     * [light] (a camera seeing the room warmer, cooler, darker), with sensor [noise] if given.
     */
    private fun frame(hand: HandObservation, sleeve: Int, light: DoubleArray = doubleArrayOf(1.0, 1.0, 1.0), noise: Random? = null, width: Int = hand.imageWidth, height: Int = hand.imageHeight): ArrayPixels {
        fun x(j: Int) = hand.landmarks[j].x * width
        fun y(j: Int) = hand.landmarks[j].y * height
        val ax = x(HandJoint.WRIST) - x(HandJoint.MIDDLE_MCP)
        val ay = y(HandJoint.WRIST) - y(HandJoint.MIDDLE_MCP)
        val palm = hypot(ax, ay)
        val ux = ax / palm
        val uy = ay / palm
        val cx = (x(HandJoint.WRIST) + x(HandJoint.MIDDLE_MCP)) / 2
        val cy = (y(HandJoint.WRIST) + y(HandJoint.MIDDLE_MCP)) / 2
        val px = IntArray(width * height)
        for (j in 0 until height) for (i in 0 until width) {
            val along = (i - x(HandJoint.WRIST)) * ux + (j - y(HandJoint.WRIST)) * uy
            val across = -(i - x(HandJoint.WRIST)) * uy + (j - y(HandJoint.WRIST)) * ux
            val base = when {
                along > 0.1 * palm && kotlin.math.abs(across) < 0.6 * palm -> sleeve
                hypot(i - cx, j - cy) < 1.1 * palm -> skin
                else -> rgb(128, 128, 128)
            }
            val n = { if (noise != null) noise.nextGaussian() * 6 else 0.0 }
            px[j * width + i] = rgb(
                (((base shr 16) and 0xff) * light[0] + n()).toInt(),
                (((base shr 8) and 0xff) * light[1] + n()).toInt(),
                ((base and 0xff) * light[2] + n()).toInt(),
            )
        }
        return ArrayPixels(width, height, px)
    }

    private val hand = SyntheticHand.observe(SyntheticHand.open(), distanceMm = 520.0)

    private fun look(sleeve: Int, light: DoubleArray = doubleArrayOf(1.0, 1.0, 1.0), noise: Random? = null, h: HandObservation = hand) =
        assertNotNull(HandLook.of(frame(h, sleeve, light, noise), h))

    @Test
    fun theSameSleeveLooksTheSameUnderAnotherCamerasLight() {
        val here = look(redSleeve)
        for (light in listOf(doubleArrayOf(1.15, 1.0, 0.8), doubleArrayOf(0.7, 0.72, 0.75), doubleArrayOf(0.9, 1.0, 1.2))) {
            val there = look(redSleeve, light)
            assertTrue(here.distanceTo(there) < 0.03, "light ${light.toList()}: ${here.distanceTo(there)}")
        }
    }

    @Test
    fun anotherPersonsSleeveLooksDifferent() {
        val red = look(redSleeve)
        val navy = look(navySleeve, doubleArrayOf(1.1, 1.0, 0.85))
        val grey = look(greySleeve, doubleArrayOf(0.8, 0.8, 0.8))
        assertTrue(red.distanceTo(navy) > 0.5, "red vs navy ${red.distanceTo(navy)}")
        assertTrue(red.distanceTo(grey) > 0.3, "red vs grey ${red.distanceTo(grey)}")
        assertTrue(navy.distanceTo(grey) > 0.3, "navy vs grey ${navy.distanceTo(grey)}")
    }

    @Test
    fun aBareForearmLooksLikeThePalmButNotLikeASleeve() {
        val bare = look(skin)
        assertTrue(bare.distanceTo(look(skin, doubleArrayOf(0.8, 0.9, 1.1))) < 0.03)
        assertTrue(bare.distanceTo(look(greySleeve)) > 0.3)
    }

    @Test
    fun sensorNoiseHardlyMovesIt() {
        val random = Random(4)
        val clean = look(navySleeve)
        repeat(5) {
            val noisy = look(navySleeve, noise = random)
            assertTrue(clean.distanceTo(noisy) < 0.06, "${clean.distanceTo(noisy)}")
        }
    }

    @Test
    fun turningTheHandInThePictureChangesNothing() {
        val upright = look(redSleeve)
        for (deg in listOf(30.0, 90.0, 200.0)) {
            val turned = SyntheticHand.observe(SyntheticHand.open(), rotation = SyntheticHand.rotationZ(deg), distanceMm = 520.0)
            val l = HandLook.of(frame(turned, redSleeve), turned) ?: continue  // the arm may leave the frame at some angles
            assertTrue(upright.distanceTo(l) < 0.03, "turned $deg: ${upright.distanceTo(l)}")
        }
    }

    @Test
    fun aHandWhoseWristIsOutOfThePictureHasNoLook() {
        // Moved so the place past the wrist falls below the frame.
        val low = HandObservation(hand.landmarks.map { Point3(it.x, it.y + 0.45f, it.z) }, hand.imageWidth, hand.imageHeight)
        assertNull(HandLook.of(frame(low, redSleeve), low))
        val tiny = HandObservation(hand.landmarks.map { Point3(0.5f + (it.x - 0.5f) * 0.05f, 0.5f + (it.y - 0.5f) * 0.05f, it.z) }, hand.imageWidth, hand.imageHeight)
        assertNull(HandLook.of(frame(tiny, redSleeve), tiny), "a hand a few pixels across")
        val dark = frame(hand, redSleeve, doubleArrayOf(0.02, 0.02, 0.02))
        assertNull(HandLook.of(dark, hand), "too dark to compare")
    }

    @Test
    fun aGestureIsTheMedianOfItsFrames() {
        val red = look(redSleeve)
        val stray = look(navySleeve)
        assertEquals(red, HandLook.aggregate(listOf(red, red, stray, red, stray)))
        assertNull(HandLook.aggregate(listOf(red, red)))
    }

    @Test
    fun aLookCrossesTheWireAndJunkIsRefused() {
        val l = look(redSleeve)
        val back = assertNotNull(HandLook.decode(l.encode()))
        assertTrue(l.distanceTo(back) < 0.001)
        assertEquals(back, HandLook.decode(back.encode()))
        assertTrue(l.encode().length <= 8, l.encode())
        assertNull(HandLook.decode(null))
        assertNull(HandLook.decode(""))
        assertNull(HandLook.decode("!!!!"))
        assertNull(HandLook.decode("AAAAAAAAAAAA"), "too long")
        assertNull(HandLook.decode(Base64.getEncoder().withoutPadding().encodeToString(byteArrayOf(0x7f, -1, 0, 0, 0, 0))), "a ratio of e^32")
    }
}
