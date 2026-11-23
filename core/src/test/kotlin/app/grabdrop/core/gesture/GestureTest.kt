package app.grabdrop.core.gesture

import app.grabdrop.core.testutil.LandmarkFixtures
import app.grabdrop.core.testutil.SyntheticHand
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PoseClassifierTest {
    private val classifier = PoseClassifier()

    /** [n] noisy views of [pose] as a hand over the phone (see [SyntheticHand.overPhone]). */
    private fun classifyMany(pose: SyntheticHand.HandPose, seed: Long, n: Int = 400, noise: Double = 1.5): Map<Pose, Int> {
        val rnd = Random(seed)
        val counts = HashMap<Pose, Int>()
        repeat(n) {
            val p = classifier.classify(SyntheticHand.overPhone(pose, rnd, noiseMm = noise)).pose
            counts[p] = (counts[p] ?: 0) + 1
        }
        return counts
    }

    /** Fully random 3D orientations, including ones no hand over a phone takes. */
    private fun classifyAnyOrientation(pose: SyntheticHand.HandPose, seed: Long, n: Int = 400): Map<Pose, Int> {
        val rnd = Random(seed)
        val counts = HashMap<Pose, Int>()
        repeat(n) {
            val obs = SyntheticHand.observe(pose, random = rnd, scale = 0.75 + rnd.nextDouble() * 0.5, noiseMm = 1.5)
            val p = classifier.classify(obs).pose
            counts[p] = (counts[p] ?: 0) + 1
        }
        return counts
    }

    @Test
    fun openHandIsOpenPalmAtEveryAngle() {
        assertEquals(mapOf(Pose.OPEN_PALM to 400), classifyMany(SyntheticHand.open(), 1))
        assertEquals(mapOf(Pose.OPEN_PALM to 400), classifyMany(SyntheticHand.open(spreadDeg = 0.0), 2))
    }

    /** The two mistakes that would grab or drop by accident must not happen from any orientation. */
    @Test
    fun openAndFistAreNeverConfusedFromAnyOrientation() {
        assertEquals(null, classifyAnyOrientation(SyntheticHand.open(), 21)[Pose.FIST])
        assertEquals(null, classifyAnyOrientation(SyntheticHand.relaxedOpen(), 22)[Pose.FIST])
        assertEquals(null, classifyAnyOrientation(SyntheticHand.fist(), 23)[Pose.OPEN_PALM])
        assertEquals(null, classifyAnyOrientation(SyntheticHand.looseFist(), 24)[Pose.OPEN_PALM])
        assertEquals(null, classifyAnyOrientation(SyntheticHand.pointing(), 25)[Pose.OPEN_PALM])
    }

    @Test
    fun relaxedOpenHandIsStillOpen() {
        // A rare single frame is undecided at the steepest, closest views; three-frame smoothing absorbs it.
        val counts = classifyMany(SyntheticHand.relaxedOpen(), 3)
        assertTrue((counts[Pose.OPEN_PALM] ?: 0) >= 396, "$counts")
        assertEquals(null, counts[Pose.FIST])
    }

    @Test
    fun fistIsFistAtEveryAngle() {
        assertEquals(mapOf(Pose.FIST to 400), classifyMany(SyntheticHand.fist(), 4))
        assertEquals(mapOf(Pose.FIST to 400), classifyMany(SyntheticHand.looseFist(), 5))
    }

    @Test
    fun anExtendedFingerMeansNeitherOpenNorFist() {
        for ((pose, seed) in listOf(SyntheticHand.pointing() to 7L, SyntheticHand.victory() to 8L)) {
            val counts = classifyMany(pose, seed)
            assertEquals(null, counts[Pose.OPEN_PALM], "$counts")
            // Measured over 2,000 views: at most 0.1% of single frames read as a fist.
            assertTrue((counts[Pose.FIST] ?: 0) <= 4, "$counts")
        }
    }

    @Test
    fun aHalfClosedClawIsMostlyNeither() {
        // A claw is the shape a hand passes through while closing. From straight above it is
        // neither open nor closed; close to the lens, perspective makes its bent fingertips look
        // straighter, so some frames read open (measured: 1% at 15 degrees of tilt, 9% at 60).
        // That cannot fire anything: a gesture needs a change of pose (see the gesture sweeps).
        assertEquals(Pose.OTHER, classifier.classify(SyntheticHand.observe(SyntheticHand.claw())).pose)
        val noisy = classifyMany(SyntheticHand.claw(), 6)
        assertTrue((noisy[Pose.OPEN_PALM] ?: 0) <= 40, "$noisy")
        assertTrue((noisy[Pose.OTHER] ?: 0) >= 280, "$noisy")
    }

    @Test
    fun thumbsUpCountsAsAClosedHand() {
        // The four fingers decide; a thumb sticking out of a fist is still a grab.
        assertEquals(mapOf(Pose.FIST to 400), classifyMany(SyntheticHand.thumbsUp(), 9))
    }

    @Test
    fun opennessFallsSteadilyAsTheHandCloses() {
        val open = SyntheticHand.open(0.0)
        val fist = SyntheticHand.fist()
        fun lerp(a: SyntheticHand.FingerPose, b: SyntheticHand.FingerPose, t: Double) =
            SyntheticHand.FingerPose(a.mcp + (b.mcp - a.mcp) * t, a.pip + (b.pip - a.pip) * t, a.dip + (b.dip - a.dip) * t)
        var previous = Float.MAX_VALUE
        for (step in 0..10) {
            val t = step / 10.0
            val pose = SyntheticHand.HandPose(lerp(open.index, fist.index, t), lerp(open.middle, fist.middle, t), lerp(open.ring, fist.ring, t), lerp(open.pinky, fist.pinky, t))
            val openness = classifier.classify(SyntheticHand.observe(pose)).openness
            assertTrue(openness <= previous + 1e-4f, "openness rose at step $step: $openness > $previous")
            previous = openness
        }
        assertTrue(classifier.classify(SyntheticHand.observe(open)).openness > 0.85f)
        assertTrue(classifier.classify(SyntheticHand.observe(fist)).openness < 0.15f)
    }

    @Test
    fun handSizeGrowsAsTheHandApproachesTheCamera() {
        val near = classifier.classify(SyntheticHand.observe(SyntheticHand.open(), distanceMm = 200.0)).handSize
        val far = classifier.classify(SyntheticHand.observe(SyntheticHand.open(), distanceMm = 800.0)).handSize
        assertTrue(near > far * 3, "near=$near far=$far")
        assertTrue(near > 0.5f && far < 0.3f)
    }

    @Test
    fun aHandComingFromAnySideOfTheScreenReadsTheSame() {
        for (deg in listOf(0.0, 45.0, 90.0, 135.0, 180.0, 270.0)) {
            val rotation = SyntheticHand.rotationZ(deg)
            assertEquals(Pose.OPEN_PALM, classifier.classify(SyntheticHand.observe(SyntheticHand.open(), rotation = rotation)).pose, "open, rotated $deg")
            assertEquals(Pose.FIST, classifier.classify(SyntheticHand.observe(SyntheticHand.fist(), rotation = rotation)).pose, "fist, rotated $deg")
        }
    }

    /**
     * Landmarks the hand model produced on the emulator from real photos (HandModelTest), including
     * the mirrored open hand whose metric "world" landmarks once made it read as not open.
     */
    @Test
    fun realHandsCapturedOnAPhone() {
        val text = LandmarkFixtures::class.java.getResourceAsStream("/landmarks/device_captures.json")!!.bufferedReader().readText()
        @Suppress("UNCHECKED_CAST")
        val hands = app.grabdrop.core.json.Json.parse(text) as List<Map<String, Any?>>
        assertEquals(16, hands.size)
        @Suppress("UNCHECKED_CAST")
        fun points(h: Map<String, Any?>, key: String) = (h[key] as List<List<Double>>).map { Point3(it[0].toFloat(), it[1].toFloat(), it[2].toFloat()) }
        val wrong = hands.flatMap { h ->
            val expected = Pose.valueOf(h["expected"] as String)
            val w = (h["width"] as Long).toInt()
            val ht = (h["height"] as Long).toInt()
            // With MediaPipe's 3D estimate as the app gets it, and without it.
            listOf("with 3D" to points(h, "world"), "image only" to null).mapNotNull { (variant, world) ->
                val reading = classifier.classify(HandObservation(points(h, "image"), w, ht, world))
                if (reading.pose == expected) null else "${h["label"]} ($variant): ${reading.pose} (ext=${reading.extendedFingers} curl=${reading.curledFingers}), expected $expected"
            }
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    /** The real case behind the image-first rule: MediaPipe's 3D estimate alone calls this open hand "not open". */
    @Test
    fun theThreeDimensionalEstimateCannotOverruleTheImage() {
        val text = LandmarkFixtures::class.java.getResourceAsStream("/landmarks/device_captures.json")!!.bufferedReader().readText()
        @Suppress("UNCHECKED_CAST")
        val mirrored = (app.grabdrop.core.json.Json.parse(text) as List<Map<String, Any?>>).first { it["label"] == "left_hands.jpg@0 #0" }
        @Suppress("UNCHECKED_CAST")
        fun points(key: String) = (mirrored[key] as List<List<Double>>).map { Point3(it[0].toFloat(), it[1].toFloat(), it[2].toFloat()) }
        val w = (mirrored["width"] as Long).toInt()
        val h = (mirrored["height"] as Long).toInt()
        // Feeding the 3D points in as if they were the image shows what trusting them would do.
        val worldAsImage = points("world").map { Point3(it.x * 1000f / w, it.y * 1000f / h, it.z * 1000f / w) }
        assertEquals(Pose.OTHER, classifier.classify(HandObservation(worldAsImage, w, h)).pose, "the 3D estimate alone misreads this hand")
        assertEquals(Pose.OPEN_PALM, classifier.classify(HandObservation(points("image"), w, h, points("world"))).pose)
    }

    @Test
    fun realMediaPipeLandmarks() {
        assertEquals(Pose.FIST, classifier.classify(LandmarkFixtures.load("fist")).pose)
        assertEquals(Pose.FIST, classifier.classify(LandmarkFixtures.load("thumb_up")).pose)
        assertEquals(Pose.OTHER, classifier.classify(LandmarkFixtures.load("victory")).pose)
        assertEquals(Pose.OTHER, classifier.classify(LandmarkFixtures.load("pointing_up")).pose)
        val victory = classifier.classify(LandmarkFixtures.load("victory"))
        assertEquals(2, victory.extendedFingers)
        val pointing = classifier.classify(LandmarkFixtures.load("pointing_up"))
        assertEquals(1, pointing.extendedFingers)
    }

    @Test
    fun degenerateInputIsHandledSafely() {
        val same = List(HandJoint.COUNT) { Point3(0.5f, 0.5f, 0f) }
        val r = classifier.classify(HandObservation(same, 640, 480))
        assertEquals(Pose.OTHER, r.pose)
        assertEquals(0f, r.handSize)
    }

    @Test
    fun observationValidatesItsInput() {
        val pts = List(HandJoint.COUNT) { Point3(0f, 0f, 0f) }
        assertFailsWith<IllegalArgumentException> { HandObservation(pts.dropLast(1), 10, 10) }
        assertFailsWith<IllegalArgumentException> { HandObservation(pts, 0, 10) }
        assertFailsWith<IllegalArgumentException> { HandObservation(pts, 10, -1) }
    }

    @Test
    fun bendAndDistanceHelpers() {
        val a = Point3(0f, 0f, 0f)
        val b = Point3(1f, 0f, 0f)
        assertEquals(0f, PoseClassifier.bend(a, b, Point3(2f, 0f, 0f)), 1e-3f)
        assertEquals(90f, PoseClassifier.bend(a, b, Point3(1f, 1f, 0f)), 1e-3f)
        assertEquals(180f, PoseClassifier.bend(a, b, a), 1e-3f)
        assertEquals(0f, PoseClassifier.bend(a, a, b), "zero-length segment")
        assertEquals(5f, PoseClassifier.dist(Point3(0f, 0f, 0f), Point3(3f, 4f, 0f)), 1e-6f)
    }
}

class GestureEngineTest {
    private val frameMs = 33L

    private fun reading(pose: Pose?, size: Float = 0.4f, openness: Float = if (pose == Pose.OPEN_PALM) 1f else 0f): PoseReading? =
        pose?.let { PoseReading(it, openness, if (it == Pose.OPEN_PALM) 4 else 0, if (it == Pose.FIST) 4 else 0, size, 0.5f, 0.5f) }

    /** Feeds [durationMs] of frames showing [pose]; returns the events and the next timestamp. */
    private class Feed(val engine: GestureEngine) {
        var t = 1_000L
        val events = ArrayList<Pair<Long, GestureEvent>>()

        fun hold(pose: Pose?, durationMs: Long, size: Float = 0.4f, step: Long = 33L): Feed {
            val end = t + durationMs
            while (t < end) {
                val r = pose?.let { PoseReading(it, if (it == Pose.OPEN_PALM) 1f else 0f, 0, 0, size, 0.5f, 0.5f) }
                engine.update(t, r)?.let { events.add(t to it) }
                t += step
            }
            return this
        }

        fun gap(ms: Long): Feed {
            t += ms
            return this
        }

        fun kinds() = events.map { it.second }
    }

    private fun feed(config: GestureConfig = GestureConfig()) = Feed(GestureEngine(config))

    @Test
    fun openThenFistGrabsOnce() {
        val f = feed().hold(Pose.OPEN_PALM, 400).hold(Pose.FIST, 1_500)
        assertEquals(listOf<GestureEvent>(GestureEvent.Grab), f.kinds())
    }

    @Test
    fun fistAloneNeverGrabs() {
        assertTrue(feed().hold(Pose.FIST, 3_000).kinds().isEmpty())
    }

    @Test
    fun aGlimpseOfAnOpenHandIsNotEnough() {
        assertTrue(feed().hold(Pose.OPEN_PALM, 100).hold(Pose.FIST, 1_000).kinds().isEmpty())
    }

    @Test
    fun theHandMayPassThroughOtherShapesWhileClosing() {
        val f = feed().hold(Pose.OPEN_PALM, 400).hold(Pose.OTHER, 400).hold(Pose.FIST, 500)
        assertEquals(listOf<GestureEvent>(GestureEvent.Grab), f.kinds())
    }

    @Test
    fun tooSlowATransitionIsNotAGesture() {
        val f = feed().hold(Pose.OPEN_PALM, 400).hold(Pose.OTHER, 1_600).hold(Pose.FIST, 500)
        assertTrue(f.kinds().isEmpty())
    }

    @Test
    fun fistThenOpenReleases() {
        val f = feed().hold(Pose.FIST, 300).hold(Pose.OPEN_PALM, 600)
        assertEquals(listOf<GestureEvent>(GestureEvent.Release), f.kinds())
    }

    @Test
    fun releaseAfterGrabWaitsForTheCooldown() {
        val f = feed().hold(Pose.OPEN_PALM, 400).hold(Pose.FIST, 300).hold(Pose.OPEN_PALM, 1_200)
        assertEquals(listOf(GestureEvent.Grab, GestureEvent.Release), f.kinds())
        val (grabAt, _) = f.events[0]
        val (releaseAt, _) = f.events[1]
        assertTrue(releaseAt - grabAt >= GestureConfig().cooldownMs)
    }

    @Test
    fun eachGrabNeedsAFreshOpenPalm() {
        val f = feed().hold(Pose.OPEN_PALM, 400).hold(Pose.FIST, 600).hold(Pose.OTHER, 300).hold(Pose.FIST, 600)
        assertEquals(listOf<GestureEvent>(GestureEvent.Grab), f.kinds())
        f.hold(Pose.OPEN_PALM, 400).hold(Pose.FIST, 600)
        assertEquals(2, f.kinds().count { it == GestureEvent.Grab })
    }

    @Test
    fun distantHandsAreIgnored() {
        val f = feed().hold(Pose.OPEN_PALM, 400, size = 0.1f).hold(Pose.FIST, 600, size = 0.1f)
        assertTrue(f.kinds().isEmpty())
        val custom = feed(GestureConfig(minHandSize = 0.05f)).hold(Pose.OPEN_PALM, 400, size = 0.1f).hold(Pose.FIST, 600, size = 0.1f)
        assertEquals(listOf<GestureEvent>(GestureEvent.Grab), custom.kinds())
    }

    @Test
    fun singleFrameMisreadsAreSmoothedAway() {
        val engine = GestureEngine()
        var t = 0L
        val events = ArrayList<GestureEvent>()
        fun frame(p: Pose) {
            engine.update(t, reading(p))?.let { events.add(it) }
            t += frameMs
        }
        repeat(4) { frame(Pose.OPEN_PALM) }
        frame(Pose.FIST) // misread
        repeat(4) { frame(Pose.OPEN_PALM) }
        assertTrue(events.isEmpty(), "one stray fist frame must not grab")
        repeat(10) { frame(Pose.FIST) }
        assertEquals(listOf<GestureEvent>(GestureEvent.Grab), events)
    }

    @Test
    fun outOfOrderFramesAreIgnored() {
        val engine = GestureEngine()
        assertNull(engine.update(100, reading(Pose.OPEN_PALM)))
        assertNull(engine.update(100, reading(Pose.FIST)))
        assertNull(engine.update(50, reading(Pose.FIST)))
        assertEquals(Pose.OPEN_PALM, engine.state.pose)
    }

    @Test
    fun aLongCameraStallForgetsTheOpenPalm() {
        val f = feed().hold(Pose.OPEN_PALM, 400).gap(2_000).hold(Pose.FIST, 600)
        assertTrue(f.kinds().isEmpty())
    }

    @Test
    fun handLeavingBetweenPosesWithinTheWindowStillCounts() {
        val f = feed().hold(Pose.OPEN_PALM, 400).hold(null, 300).hold(Pose.FIST, 600)
        assertEquals(listOf<GestureEvent>(GestureEvent.Grab), f.kinds())
    }

    @Test
    fun stateReportsReadinessForHints() {
        val engine = GestureEngine()
        var t = 0L
        repeat(10) { engine.update(t, reading(Pose.OPEN_PALM)); t += frameMs }
        assertTrue(engine.state.readyToGrab)
        assertFalse(engine.state.readyToRelease)
        assertTrue(engine.state.handVisible)
        assertTrue(engine.state.openness > 0.9f)
        repeat(10) { engine.update(t, reading(Pose.FIST)); t += frameMs }
        assertFalse(engine.state.readyToGrab)
        assertTrue(engine.state.readyToRelease)
        repeat(5) { engine.update(t, null); t += frameMs }
        assertFalse(engine.state.handVisible)
        assertNull(engine.state.pose)
    }

    @Test
    fun resetForgetsEverything() {
        val engine = GestureEngine()
        var t = 0L
        repeat(10) { engine.update(t, reading(Pose.OPEN_PALM)); t += frameMs }
        engine.reset()
        var grabbed = false
        repeat(20) { if (engine.update(t, reading(Pose.FIST)) != null) grabbed = true; t += frameMs }
        assertFalse(grabbed)
        assertNull(engine.update(t, null))
    }

    @Test
    fun configValidation() {
        assertFailsWith<IllegalArgumentException> { GestureConfig(smoothingWindow = 0) }
        assertFailsWith<IllegalArgumentException> { GestureConfig(minHandSize = -1f) }
    }

    private class Sweep(val trials: Int, var grabs: Int = 0, var releases: Int = 0, var falseEvents: Int = 0)

    /**
     * Whole gestures, frame by frame through the classifier and the engine, from [trials] fixed
     * viewpoints over the phone: open (or relaxed) -> closing -> fist must grab once; then
     * opening must release once; a claw or a relaxed hand held still must fire nothing.
     */
    private fun sweep(withWorld: Boolean, trials: Int = 500, seed: Long = 99): Sweep {
        val classifier = PoseClassifier()
        val rnd = Random(seed)
        val result = Sweep(trials)
        fun lerp(a: SyntheticHand.FingerPose, b: SyntheticHand.FingerPose, t: Double) =
            SyntheticHand.FingerPose(a.mcp + (b.mcp - a.mcp) * t, a.pip + (b.pip - a.pip) * t, a.dip + (b.dip - a.dip) * t, a.spread * (1 - t))
        fun mix(a: SyntheticHand.HandPose, b: SyntheticHand.HandPose, t: Double) =
            SyntheticHand.HandPose(lerp(a.index, b.index, t), lerp(a.middle, b.middle, t), lerp(a.ring, b.ring, t), lerp(a.pinky, b.pinky, t), a.thumbFlex + (b.thumbFlex - a.thumbFlex) * t)
        repeat(trials) { n ->
            val rotation = SyntheticHand.overPhoneRotation(rnd)
            val scale = 0.75 + rnd.nextDouble() * 0.5
            val open = if (n % 2 == 0) SyntheticHand.open() else SyntheticHand.relaxedOpen()
            val fist = if (n % 3 == 0) SyntheticHand.looseFist() else SyntheticHand.fist()
            val distance = SyntheticHand.overPhoneDistance(open, rotation, scale, rnd)
            fun read(p: SyntheticHand.HandPose) = classifier.classify(SyntheticHand.observe(p, rnd, rotation, scale, 1.5, distance, includeWorld = withWorld))
            val engine = GestureEngine()
            val events = ArrayList<GestureEvent>()
            var t = 0L
            fun hold(p: SyntheticHand.HandPose, ms: Long) {
                val end = t + ms
                while (t < end) { engine.update(t, read(p))?.let { events.add(it) }; t += 50 }
            }
            fun move(a: SyntheticHand.HandPose, b: SyntheticHand.HandPose, ms: Long) {
                val steps = (ms / 50).toInt()
                for (i in 1..steps) { engine.update(t, read(mix(a, b, i.toDouble() / steps)))?.let { events.add(it) }; t += 50 }
            }
            hold(open, 500); move(open, fist, 300); hold(fist, 500)
            if (events == listOf(GestureEvent.Grab)) result.grabs++
            hold(fist, 200); move(fist, open, 300); hold(open, 700)
            if (events == listOf(GestureEvent.Grab, GestureEvent.Release)) result.releases++
            for (still in listOf(SyntheticHand.claw(), SyntheticHand.relaxedOpen(), SyntheticHand.open(), SyntheticHand.fist())) {
                val quiet = GestureEngine()
                var q = 0L
                repeat(40) { if (quiet.update(q, read(still)) != null) result.falseEvents++; q += 50 }
            }
        }
        return result
    }

    @Test
    fun gesturesWorkFromEveryPlausibleViewOverThePhone() {
        // Synthetic 3D landmarks are exact, so this is the best case for the 3D tie-break.
        val s = sweep(withWorld = true)
        assertEquals(s.trials, s.grabs, "grabs")
        assertEquals(s.trials, s.releases, "releases")
        assertEquals(0, s.falseEvents, "a hand held still fired a gesture")
    }

    @Test
    fun withoutAnyThreeDimensionalHelpGesturesStillWorkFromNearlyEveryView() {
        // The floor if MediaPipe's 3D estimate were useless: the image alone. Misses are relaxed,
        // slightly curved hands tilted steeply within 10-18 cm of the lens; nothing ever fires by accident.
        val s = sweep(withWorld = false)
        assertTrue(s.grabs >= s.trials * 97 / 100, "grabs ${s.grabs}/${s.trials}")
        assertTrue(s.releases >= s.trials * 97 / 100, "releases ${s.releases}/${s.trials}")
        assertEquals(0, s.falseEvents, "a hand held still fired a gesture")
    }

    @Test
    fun realisticSequenceFromSyntheticHands() {
        // Full pipeline: synthetic landmarks -> classifier -> engine, with a closing animation.
        val classifier = PoseClassifier()
        val engine = GestureEngine()
        val rnd = Random(11)
        val rotation = SyntheticHand.overPhoneRotation(rnd)
        val open = SyntheticHand.open()
        val fist = SyntheticHand.fist()
        fun lerp(a: SyntheticHand.FingerPose, b: SyntheticHand.FingerPose, t: Double) =
            SyntheticHand.FingerPose(a.mcp + (b.mcp - a.mcp) * t, a.pip + (b.pip - a.pip) * t, a.dip + (b.dip - a.dip) * t, a.spread * (1 - t))
        val events = ArrayList<GestureEvent>()
        var t = 0L
        fun frame(pose: SyntheticHand.HandPose) {
            val obs = SyntheticHand.observe(pose, random = rnd, rotation = rotation, noiseMm = 1.0, distanceMm = 250.0)
            engine.update(t, classifier.classify(obs))?.let { events.add(it) }
            t += frameMs
        }
        repeat(15) { frame(open) }
        for (i in 1..9) {
            val k = i / 10.0
            frame(SyntheticHand.HandPose(lerp(open.index, fist.index, k), lerp(open.middle, fist.middle, k), lerp(open.ring, fist.ring, k), lerp(open.pinky, fist.pinky, k)))
        }
        repeat(15) { frame(fist) }
        assertEquals(listOf<GestureEvent>(GestureEvent.Grab), events)
    }
}
