package app.grabdrop.core.gesture

sealed class GestureEvent {
    /** An open palm closed into a fist over this phone. */
    object Grab : GestureEvent() {
        override fun toString() = "Grab"
    }

    /** A fist opened into a palm over this phone. */
    object Release : GestureEvent() {
        override fun toString() = "Release"
    }
}

data class GestureConfig(
    /** Hands smaller than this (see [PoseReading.handSize]) are too far away to count. */
    val minHandSize: Float = 0.22f,
    /** Majority vote over this many frames removes single-frame misclassifications. */
    val smoothingWindow: Int = 3,
    /** An open palm must be held this long before closing it counts as a grab. */
    val openHoldMs: Long = 200,
    /** A fist must be held this long (after an open palm) to fire [GestureEvent.Grab]. */
    val fistHoldMs: Long = 120,
    /** A fist must be held this long before opening it counts as a release. */
    val releaseFistHoldMs: Long = 100,
    /** An open palm must be held this long (after a fist) to fire [GestureEvent.Release]. */
    val releaseOpenHoldMs: Long = 150,
    /** The hand must change pose within this time for the two poses to form one gesture. */
    val transitionWindowMs: Long = 1200,
    /** A gap between frames longer than this is treated as the hand leaving view. */
    val handLossMs: Long = 400,
    /** Minimum time between two gesture events. */
    val cooldownMs: Long = 800,
) {
    init {
        require(smoothingWindow >= 1) { "smoothingWindow must be at least 1" }
        require(minHandSize >= 0f) { "minHandSize must not be negative" }
    }
}

/**
 * Turns a stream of per-frame pose readings into Grab and Release events.
 *
 * A grab is "open palm held, then a fist held"; a release is "fist held, then an open palm held".
 * Feed frames in timestamp order from a single thread. Frames with a timestamp that is not
 * strictly increasing are ignored.
 */
class GestureEngine(private val config: GestureConfig = GestureConfig()) {
    data class State(
        val handVisible: Boolean,
        /** Smoothed pose, or null when no usable hand is in view. */
        val pose: Pose?,
        /** Smoothed openness 0..1 for driving animations. */
        val openness: Float,
        /** An open palm has been held; closing the hand now will grab. */
        val readyToGrab: Boolean,
        /** A fist has been held; opening the hand now will release. */
        val readyToRelease: Boolean,
    )

    private val window = ArrayDeque<Pose?>()
    private var lastTimestamp = Long.MIN_VALUE
    private var runPose: Pose? = null
    private var runStart = 0L
    private var runLast = 0L
    private var runFired = false
    private var stableOpenEnd: Long? = null
    private var stableFistEnd: Long? = null
    private var lastEventAt: Long? = null
    private var openness = 0f

    var state: State = State(false, null, 0f, readyToGrab = false, readyToRelease = false)
        private set

    fun reset() {
        window.clear()
        lastTimestamp = Long.MIN_VALUE
        runPose = null
        runFired = false
        stableOpenEnd = null
        stableFistEnd = null
        lastEventAt = null
        openness = 0f
        state = State(false, null, 0f, readyToGrab = false, readyToRelease = false)
    }

    fun update(timestampMs: Long, reading: PoseReading?): GestureEvent? {
        if (lastTimestamp != Long.MIN_VALUE && timestampMs <= lastTimestamp) return null
        if (lastTimestamp != Long.MIN_VALUE && timestampMs - lastTimestamp > config.handLossMs) {
            // Frames stopped arriving (camera paused, app in background): the hand is gone.
            endRun()
            window.clear()
        }
        lastTimestamp = timestampMs

        val usable = reading != null && reading.handSize >= config.minHandSize
        val framePose = if (usable) reading!!.pose else null
        if (usable) openness = if (state.handVisible) openness * 0.5f + reading!!.openness * 0.5f else reading!!.openness

        window.addLast(framePose)
        while (window.size > config.smoothingWindow) window.removeFirst()
        val pose = smoothed(framePose)

        if (pose != runPose) {
            endRun()
            runPose = pose
            runStart = timestampMs
            runFired = false
        }
        runLast = timestampMs

        var event: GestureEvent? = null
        val held = runLast - runStart
        val cooledDown = lastEventAt.let { it == null || timestampMs - it >= config.cooldownMs }
        when (pose) {
            Pose.FIST -> {
                val openEnd = stableOpenEnd
                if (!runFired && held >= config.fistHoldMs && openEnd != null &&
                    runStart - openEnd <= config.transitionWindowMs && cooledDown
                ) {
                    event = GestureEvent.Grab
                    runFired = true
                    stableOpenEnd = null
                    lastEventAt = timestampMs
                }
            }
            Pose.OPEN_PALM -> {
                val fistEnd = stableFistEnd
                if (!runFired && held >= config.releaseOpenHoldMs && fistEnd != null &&
                    runStart - fistEnd <= config.transitionWindowMs && cooledDown
                ) {
                    event = GestureEvent.Release
                    runFired = true
                    stableFistEnd = null
                    lastEventAt = timestampMs
                }
            }
            else -> Unit
        }

        val openReady = (pose == Pose.OPEN_PALM && held >= config.openHoldMs) ||
            stableOpenEnd.let { it != null && timestampMs - it <= config.transitionWindowMs }
        val fistReady = (pose == Pose.FIST && held >= config.releaseFistHoldMs) ||
            stableFistEnd.let { it != null && timestampMs - it <= config.transitionWindowMs }
        state = State(
            handVisible = pose != null,
            pose = pose,
            openness = openness,
            readyToGrab = openReady && pose != Pose.FIST,
            readyToRelease = fistReady && pose != Pose.OPEN_PALM,
        )
        return event
    }

    /** Majority pose over the window; ties fall back to OTHER if a hand is in this frame. */
    private fun smoothed(current: Pose?): Pose? {
        val needed = window.size / 2 + 1
        val counts = HashMap<Pose?, Int>()
        for (p in window) counts[p] = (counts[p] ?: 0) + 1
        for ((pose, count) in counts) if (count >= needed) return pose
        return if (current != null) Pose.OTHER else null
    }

    private fun endRun() {
        val pose = runPose ?: return
        val held = runLast - runStart
        when (pose) {
            Pose.OPEN_PALM -> if (held >= config.openHoldMs) stableOpenEnd = runLast
            Pose.FIST -> if (held >= config.releaseFistHoldMs) stableFistEnd = runLast
            Pose.OTHER -> Unit
        }
        runPose = null
    }
}
