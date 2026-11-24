package app.grabdrop.camera

import app.grabdrop.core.gesture.HandObservation
import app.grabdrop.core.gesture.Point3
import app.grabdrop.core.gesture.Pose
import app.grabdrop.core.gesture.PoseReading
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class HandSelectionTest {
    private fun hand(pose: Pose, size: Float, cx: Float, cy: Float): Pair<HandObservation, PoseReading> {
        val obs = HandObservation(List(21) { Point3(cx, cy, 0f) }, 480, 640)
        val reading = PoseReading(pose, if (pose == Pose.OPEN_PALM) 1f else 0f, if (pose == Pose.OPEN_PALM) 4 else 0, if (pose == Pose.FIST) 4 else 0, size, cx, cy)
        return obs to reading
    }

    @Test
    fun staysLockedOnClosingHandWhenSecondHandIsLarger() {
        // Right hand armed as open palm near (0.72, 0.50), then closes into a smaller fist (0.28)
        // while the left hand holding the phone stays larger (0.36) near (0.18, 0.70).
        val closingFist = hand(Pose.FIST, size = 0.28f, cx = 0.70f, cy = 0.52f)
        val holdingHand = hand(Pose.OTHER, size = 0.36f, cx = 0.18f, cy = 0.70f)
        val picked = selectTrackedHand(listOf(holdingHand, closingFist), lastCenter = 0.72f to 0.50f, minHandSize = 0.22f)
        assertEquals(closingFist, picked, "must keep tracking the gesturing hand instead of jumping to a larger second hand")
    }

    @Test
    fun picksLargestHandWhenNoPriorTrackOrOutOfRange() {
        val small = hand(Pose.OPEN_PALM, size = 0.24f, cx = 0.20f, cy = 0.20f)
        val large = hand(Pose.OPEN_PALM, size = 0.45f, cx = 0.80f, cy = 0.80f)
        assertEquals(large, selectTrackedHand(listOf(small, large), lastCenter = null, minHandSize = 0.22f))
        // Prior hand disappeared far away (0.50, 0.10 -> both > 0.35 jump? Wait: check with (0.95, 0.10))
        assertEquals(large, selectTrackedHand(listOf(small, large), lastCenter = 0.95f to 0.05f, minHandSize = 0.22f))
        assertNull(selectTrackedHand(emptyList(), lastCenter = 0.5f to 0.5f, minHandSize = 0.22f))
    }
}
