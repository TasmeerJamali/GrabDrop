package app.grabdrop

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grabdrop.camera.HAND_GESTURES_SUPPORTED
import app.grabdrop.camera.StillHandDetector
import app.grabdrop.core.gesture.GestureConfig
import app.grabdrop.core.gesture.GestureEngine
import app.grabdrop.core.gesture.GestureEvent
import app.grabdrop.core.gesture.Pose
import app.grabdrop.core.gesture.PoseReading
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs the real hand model (the same asset and settings the camera uses) on real photos of hands
 * and checks what GrabDrop decides: open palm, fist or neither. Photos come from MediaPipe's
 * public test data (Apache-2.0).
 */
@RunWith(AndroidJUnit4::class)
class HandModelTest {
    private val testAssets = InstrumentationRegistry.getInstrumentation().context.assets
    private val appContext = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var detector: StillHandDetector

    @Before
    fun setUp() {
        assumeTrue("MediaPipe's native library needs Android 9 (aligned_alloc); see GestureSupportTest", HAND_GESTURES_SUPPORTED)
        detector = StillHandDetector(appContext)
    }

    @After
    fun tearDown() {
        // A failed or skipped setUp leaves no detector; closing nothing must not hide why.
        if (::detector.isInitialized) detector.close()
    }

    private fun photo(name: String): Bitmap =
        testAssets.open("hands/$name").use { BitmapFactory.decodeStream(it) }!!.copy(Bitmap.Config.ARGB_8888, false)

    private fun rotated(b: Bitmap, degrees: Int): Bitmap =
        if (degrees == 0) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(degrees.toFloat()) }, true)

    private fun mirrored(b: Bitmap): Bitmap =
        Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postScale(-1f, 1f) }, true)

    /** The photo shrunk to 1/[factor] of its size in the middle of a plain canvas: the same hand, farther away. */
    private fun farther(b: Bitmap, factor: Int): Bitmap {
        val out = Bitmap.createBitmap(b.width * factor, b.height * factor, Bitmap.Config.ARGB_8888)
        Canvas(out).apply {
            drawColor(Color.rgb(222, 222, 220))
            drawBitmap(b, ((out.width - b.width) / 2).toFloat(), ((out.height - b.height) / 2).toFloat(), null)
        }
        return out
    }

    private fun read(b: Bitmap, label: String): List<PoseReading> {
        val found = detector.detect(b)
        val readings = found.map { it.second }
        Log.i("HandModelTest", "$label -> " + readings.joinToString { "${it.pose} ext=${it.extendedFingers} curl=${it.curledFingers} open=${"%.2f".format(it.openness)} size=${"%.2f".format(it.handSize)}" })
        // Raw landmarks, so a surprising reading can be replayed against the classifier on a desktop.
        for ((i, f) in found.withIndex()) {
            val obs = f.first
            fun pts(list: List<app.grabdrop.core.gesture.Point3>?) = list?.joinToString(",", "[", "]") { "[${it.x},${it.y},${it.z}]" } ?: "null"
            Log.d("HandLandmarks", """{"label":"$label","hand":$i,"w":${obs.imageWidth},"h":${obs.imageHeight},"image":${pts(obs.landmarks)},"world":${pts(obs.worldLandmarks)}}""")
        }
        return readings
    }

    private fun assertPoses(name: String, expected: Pose, count: Int = 1, rotations: List<Int> = listOf(0)) {
        val base = photo(name)
        for (deg in rotations) {
            val readings = read(rotated(base, deg), "$name@$deg")
            assertEquals("$name rotated $deg degrees: hands found", count, readings.size)
            for (r in readings) assertEquals("$name rotated $deg degrees: pose (ext=${r.extendedFingers} curl=${r.curledFingers})", expected, r.pose)
        }
    }

    @Test
    fun openHandsAreOpenPalms() {
        assertPoses("right_hands.jpg", Pose.OPEN_PALM, count = 2)
        assertPoses("left_hands.jpg", Pose.OPEN_PALM, count = 2)
    }

    @Test
    fun aFistIsAFist() = assertPoses("fist.jpg", Pose.FIST)

    @Test
    fun aThumbsUpStillCountsAsAClosedHand() = assertPoses("thumb_up.jpg", Pose.FIST)

    @Test
    fun pointingAndVictoryAreNeither() {
        assertPoses("victory.jpg", Pose.OTHER)
        assertPoses("pointing_up.jpg", Pose.OTHER)
        assertPoses("pointing_up_rotated.jpg", Pose.OTHER)
    }

    @Test
    fun noHandsInAPhotoWithoutHands() {
        assertEquals(0, read(photo("cats_and_dogs.jpg"), "cats_and_dogs").size)
    }

    /** A phone lies flat on the table, so a hand can come from any side of the screen. */
    @Test
    fun theDecisionDoesNotDependOnWhichSideTheHandComesFrom() {
        val sides = listOf(0, 90, 180, 270)
        assertPoses("fist.jpg", Pose.FIST, rotations = sides)
        assertPoses("thumb_up.jpg", Pose.FIST, rotations = sides)
        assertPoses("pointing_up.jpg", Pose.OTHER, rotations = sides)
        assertPoses("right_hands.jpg", Pose.OPEN_PALM, count = 2, rotations = sides)
    }

    @Test
    fun leftAndRightHandsAreTreatedAlike() {
        for (name in listOf("fist.jpg", "victory.jpg")) {
            val direct = read(photo(name), name).single().pose
            val flipped = read(mirrored(photo(name)), "$name mirrored").single().pose
            assertEquals("$name mirrored", direct, flipped)
        }
    }

    /** Hand size is what keeps a hand across the room from triggering a grab. */
    @Test
    fun aFartherHandMeasuresSmaller() {
        val near = read(photo("fist.jpg"), "fist near").single()
        val far = read(farther(photo("fist.jpg"), 3), "fist 3x farther").single()
        assertEquals(Pose.FIST, far.pose)
        val ratio = far.handSize / near.handSize
        assertTrue("near ${near.handSize} far ${far.handSize}", ratio in 0.25f..0.42f)
        assertTrue("a hand filling the view is close enough (${near.handSize})", near.handSize >= GestureConfig().minHandSize)
        assertTrue("a hand a third the size is too far (${far.handSize})", far.handSize < GestureConfig().minHandSize)
    }

    /**
     * The whole recognition path with real model output: an open hand held, then closed, grabs;
     * held closed, then opened, releases. Frames arrive every 50 ms like the live camera.
     */
    @Test
    fun realHandsDriveGrabAndRelease() {
        val open = read(photo("right_hands.jpg"), "open").maxBy { it.handSize }
        val fist = read(photo("fist.jpg"), "fist").maxBy { it.handSize }
        val engine = GestureEngine()
        val events = ArrayList<Pair<Long, GestureEvent>>()
        var t = 1_000L
        fun feed(reading: PoseReading?, ms: Long) {
            val end = t + ms
            while (t < end) {
                engine.update(t, reading)?.let { events.add(t to it) }
                t += 50
            }
        }
        feed(open, 500)
        assertTrue("an open hand alone does nothing", events.isEmpty())
        assertTrue(engine.state.readyToGrab)
        feed(fist, 600)
        assertEquals(listOf(GestureEvent.Grab), events.map { it.second })
        feed(fist, 400)
        feed(open, 600)
        assertEquals(listOf(GestureEvent.Grab, GestureEvent.Release), events.map { it.second })
        // Gone for longer than one gesture may take (1.2 s): coming back as a fist starts nothing.
        feed(null, 1_500)
        feed(fist, 600)
        assertEquals("a fist long after the hand left is not a grab", 2, events.size)
    }
}
