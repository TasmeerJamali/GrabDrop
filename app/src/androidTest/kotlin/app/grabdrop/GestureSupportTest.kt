package app.grabdrop

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grabdrop.camera.GESTURES_NEED_ANDROID_9
import app.grabdrop.camera.HAND_GESTURES_SUPPORTED
import app.grabdrop.camera.HandTracker
import app.grabdrop.camera.TrackerStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Hand gestures run exactly where MediaPipe's native library can load. That library calls
 * `aligned_alloc`, which Android's C library only has from Android 9, so on Android 8.0 and 8.1 it
 * cannot load at all; GrabDrop must say so and offer its buttons instead of trying and failing.
 * If a future MediaPipe loads on Android 8, the first test fails and the limit can be lifted.
 */
@RunWith(AndroidJUnit4::class)
class GestureSupportTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun theHandModelLoadsExactlyWhereGesturesAreOffered() {
        val loaded = try {
            System.loadLibrary("mediapipe_tasks_jni")
            true
        } catch (e: UnsatisfiedLinkError) {
            assertTrue("unexpected reason: ${e.message}", e.message.orEmpty().contains("aligned_alloc"))
            false
        }
        assertEquals("the library loads: $loaded; gestures offered: $HAND_GESTURES_SUPPORTED", HAND_GESTURES_SUPPORTED, loaded)
    }

    @Test
    fun whereGesturesCannotRunTheTrackerSaysSoAndNeverStarts() {
        val tracker = HandTracker(context)
        try {
            val ui = tracker.ui.value
            if (HAND_GESTURES_SUPPORTED) {
                assertNotEquals(TrackerStatus.UNSUPPORTED, ui.status)
            } else {
                assertEquals(TrackerStatus.UNSUPPORTED, ui.status)
                assertEquals(GESTURES_NEED_ANDROID_9, ui.message)
            }
        } finally {
            tracker.close()
        }
    }
}
