package app.grabdrop.core.gesture

import java.util.Base64
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** A picture to read colours from: ARGB pixels by position (an Android Bitmap in the app, an array in tests). */
interface Pixels {
    val width: Int
    val height: Int

    /** The ARGB colour at ([x], [y]), both inside the picture. */
    fun argb(x: Int, y: Int): Int
}

/**
 * What a hand looks like where a second camera can see it too: the colour just past the wrist (a
 * sleeve, a cuff, a watch strap or the bare forearm) against the colour of the palm itself, per red,
 * green and blue, as logs.
 *
 * Against the palm, because two phones' cameras never see a colour alike: one sees the room warmer,
 * another darker. Both scale the sleeve and the palm by the same factors (to a first approximation,
 * the way a camera's white balance and exposure work), so the ratio between them stays. Two people's
 * sleeves usually differ far more than that. (The fingernails, which the request pointed at, face
 * away from the camera when the palm faces it, as it does to grab and to drop; the sleeve is in view.)
 *
 * Measured on frames where the hand is open, each colour as the median over a patch (a few stray
 * pixels at an edge do not move it), the look of a gesture as each ratio's median over its frames.
 */
class HandLook private constructor(private val logs: DoubleArray) {
    /** Root mean square difference of the log ratios: 0 for the same look; 0.3 is about 35% apart. */
    fun distanceTo(other: HandLook): Double {
        var sum = 0.0
        for (i in logs.indices) {
            val d = logs[i] - other.logs[i]
            sum += d * d
        }
        return sqrt(sum / logs.size)
    }

    /** Compact text for the wire: each log in thousandths, signed 16-bit, Base64 without padding. */
    fun encode(): String {
        val bytes = ByteArray(logs.size * 2)
        for (i in logs.indices) {
            val q = (logs[i] * QUANTUM).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            bytes[2 * i] = (q shr 8).toByte()
            bytes[2 * i + 1] = q.toByte()
        }
        return Base64.getEncoder().withoutPadding().encodeToString(bytes)
    }

    override fun equals(other: Any?) = other is HandLook && other.logs.contentEquals(logs)
    override fun hashCode() = logs.contentHashCode()
    override fun toString() = "HandLook(" + logs.joinToString(" ") { "%.3f".format(it) } + ")"

    companion object {
        private const val QUANTUM = 1000.0
        private const val CHANNELS = 3

        /** How far past the wrist the sleeve is read, in palm lengths (wrist to middle knuckle). */
        const val PAST_WRIST = 0.45

        /** Each patch's radius, in palm lengths. */
        const val PATCH = 0.14

        /**
         * One frame's look, or null when it cannot be read: the place past the wrist outside the
         * picture, a palm too small, or a patch too dark to compare (each channel's median under 8 of 255).
         */
        fun of(pixels: Pixels, hand: HandObservation): HandLook? {
            val w = pixels.width.toDouble()
            val h = pixels.height.toDouble()
            if (w <= 0 || h <= 0 || hand.landmarks.size != HandJoint.COUNT) return null
            fun px(j: Int) = hand.landmarks[j].x * w
            fun py(j: Int) = hand.landmarks[j].y * h
            val wristX = px(HandJoint.WRIST)
            val wristY = py(HandJoint.WRIST)
            val dx = wristX - px(HandJoint.MIDDLE_MCP)
            val dy = wristY - py(HandJoint.MIDDLE_MCP)
            val palm = hypot(dx, dy)
            if (palm < 0.04 * maxOf(w, h)) return null
            val palmJoints = intArrayOf(HandJoint.WRIST, HandJoint.INDEX_MCP, HandJoint.MIDDLE_MCP, HandJoint.RING_MCP, HandJoint.PINKY_MCP)
            val palmX = palmJoints.map { px(it) }.average()
            val palmY = palmJoints.map { py(it) }.average()
            val sleeveX = wristX + dx * PAST_WRIST
            val sleeveY = wristY + dy * PAST_WRIST
            val r = palm * PATCH
            val palmColour = patch(pixels, palmX, palmY, r) ?: return null
            val sleeveColour = patch(pixels, sleeveX, sleeveY, r) ?: return null
            if (palmColour.any { it < 8 } || sleeveColour.any { it < 8 }) return null
            return HandLook(DoubleArray(CHANNELS) { ln(sleeveColour[it] / palmColour[it]) })
        }

        /** Per channel, the median over a grid of points in the disc; null if any of the disc is outside the picture. */
        private fun patch(pixels: Pixels, cx: Double, cy: Double, r: Double): DoubleArray? {
            if (cx - r < 0 || cy - r < 0 || cx + r > pixels.width - 1 || cy + r > pixels.height - 1) return null
            val steps = 6
            val reds = ArrayList<Int>()
            val greens = ArrayList<Int>()
            val blues = ArrayList<Int>()
            for (i in -steps..steps) for (j in -steps..steps) {
                if (i * i + j * j > steps * steps) continue
                val c = pixels.argb((cx + r * i / steps).roundToInt(), (cy + r * j / steps).roundToInt())
                reds += (c shr 16) and 0xff
                greens += (c shr 8) and 0xff
                blues += c and 0xff
            }
            return doubleArrayOf(median(reds), median(greens), median(blues))
        }

        private fun median(values: MutableList<Int>): Double {
            values.sort()
            val m = values.size / 2
            return if (values.size % 2 == 1) values[m].toDouble() else (values[m - 1] + values[m]) / 2.0
        }

        /** The look of a whole gesture: each ratio's median over [frames] (at least [minimumFrames], else null). */
        fun aggregate(frames: List<HandLook>, minimumFrames: Int = 3): HandLook? {
            if (frames.size < minimumFrames || frames.isEmpty()) return null
            val out = DoubleArray(CHANNELS)
            val column = DoubleArray(frames.size)
            for (i in 0 until CHANNELS) {
                for ((k, f) in frames.withIndex()) column[k] = f.logs[i]
                column.sort()
                val m = column.size / 2
                out[i] = if (column.size % 2 == 1) column[m] else (column[m - 1] + column[m]) / 2
            }
            return HandLook(out)
        }

        fun decode(text: String?): HandLook? {
            if (text == null || text.length > 16) return null
            val bytes = try {
                Base64.getDecoder().decode(text)
            } catch (e: IllegalArgumentException) {
                return null
            }
            if (bytes.size != CHANNELS * 2) return null
            val logs = DoubleArray(CHANNELS) { i -> ((bytes[2 * i].toInt() shl 8) or (bytes[2 * i + 1].toInt() and 0xff)).toShort() / QUANTUM }
            if (logs.any { abs(it) > 4.0 }) return null  // a colour 50 times the palm's is not a sleeve beside it
            return HandLook(logs)
        }
    }
}
