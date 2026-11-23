package app.grabdrop.core.beam

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The beam's closed loop: light one way, sound the other. The catching side tells the beaming side how
 * large its cells look through the camera ([Chime.Kind.SEEN]); the beaming side then packs more into
 * every frame by drawing smaller cells. If the catching side finds the frames but cannot read them, it
 * asks for larger cells ([Chime.Kind.GROW]). The frame describes its own grid, so the size can change at
 * any frame without the two sides agreeing on anything else; the fountain stream runs on unchanged.
 */
object BeamPace {
    /** Camera pixels per cell the beaming side aims for: tight enough to pack a frame, loose enough to read. */
    const val TARGET = 5.0

    /** Cells are made smaller only when the camera sees them at least this large. */
    const val SHRINK_FROM = 7.0

    /** Never smaller than this share of the current size at once. */
    const val MAX_SHRINK = 0.6

    /** The beaming side's next cell size, in its own screen pixels, after [message]; null to keep [cellPx]. */
    fun next(message: Chime.Message, cellPx: Int, minPx: Int, maxPx: Int): Int? {
        val px = when (message.kind) {
            Chime.Kind.SEEN -> {
                val seen = message.extra / 10.0
                if (seen < SHRINK_FROM) return null
                max(ceil(cellPx * MAX_SHRINK).toInt(), (cellPx * TARGET / seen).roundToInt())
            }
            Chime.Kind.GROW -> ceil(cellPx * max(110, message.extra) / 100.0).toInt()
            Chime.Kind.CAUGHT, Chime.Kind.KEY -> return null
        }.coerceIn(min(minPx, maxPx), maxPx)
        return px.takeIf { it != cellPx }
    }
}

/**
 * The beaming side's half of the loop: the cell size now, changed by each answer. Once the catching
 * side has asked for larger cells, they never get smaller again: a camera out of focus sees big cells it
 * cannot resolve, and shrinking into them twice would only lose the same seconds twice.
 */
class BeamPacer(start: Int, private val minPx: Int, private var maxPx: Int) {
    var cellPx = start.coerceIn(minPx, maxPx)
        private set
    private var floor = minPx

    /** Applies [message]; the new cell size when it changed, else null. Once grown, never smaller again. */
    fun on(message: Chime.Message): Int? {
        val next = BeamPace.next(message, cellPx, min(floor, maxPx), maxPx) ?: return null
        if (message.kind == Chime.Kind.GROW) floor = next
        cellPx = next
        return next
    }

    /**
     * The largest cells the screen can show and still carry whole codewords (a small or turned screen
     * holds fewer cells): never above it. The new size if the current one had to come down, else null.
     */
    fun limit(largest: Int): Int? {
        maxPx = max(minPx, largest)
        if (cellPx <= maxPx) return null
        cellPx = maxPx
        return cellPx
    }
}

/**
 * The catching side's half of the loop: after each frame, whether to answer.
 *  - [Chime.Kind.SEEN] at the first records, with the camera pixels a cell spans; again (at most
 *    [MAX_SEEN] in all, [seenEveryMs] apart) while the cells still look large enough to pack tighter, as
 *    with a camera held very close.
 *  - [Chime.Kind.GROW] when the pattern is in view but nothing has been read for [stuckMs] since the
 *    last record (or for [coldMs] since it came into view, if nothing was ever read): cells too small
 *    for this camera, most likely. At most every [growEveryMs]. After a GROW no more SEEN: the loop has
 *    found this camera's limit.
 */
class BeamWatch(
    private val stuckMs: Long = 1_500,
    private val growEveryMs: Long = 4_000,
    private val seenEveryMs: Long = 3_000,
    private val coldMs: Long = 3_000,
    private val keyEveryMs: Long = 10_000,
) {
    private var keyRounds = 0
    private var lastKeyAt = -1L

    /** Rounds of key chimes handed out so far (the first can go quietly, see [QuietFirst.keyBand]). */
    val keyRoundsSent: Int get() = keyRounds

    /**
     * This phone's key chimes ([BeamKeyChime], about 8 s of them) while the beam it reads is sealed and
     * its content key has not come: at once, then every [keyEveryMs] while it still has not (the beaming
     * phone may have missed a part), at most [MAX_KEY_ROUNDS] times.
     */
    fun keyChimes(needsKey: Boolean, keys: BeamKeys, nowMs: Long): List<Chime.Message> {
        if (!needsKey || keyRounds >= MAX_KEY_ROUNDS || (lastKeyAt >= 0 && nowMs - lastKeyAt < keyEveryMs)) return emptyList()
        keyRounds++
        lastKeyAt = nowMs
        return keys.chimes()
    }

    private var seenSent = 0
    private var lastSeenAt = -1L
    private var lastRecordAt = -1L
    private var lastGrowAt = -1L
    private var inViewSince = -1L

    fun onFrame(result: LightDecoder.Result, added: Int, stream: Int?, nowMs: Long): Chime.Message? {
        // The pattern in view: its corners found, or its colours filling the picture (blurred corners hide).
        val inView = result.finders >= 4 || result.presence >= PRESENCE
        if (added > 0) lastRecordAt = nowMs
        // In view continuously since then: looking away and back starts the count again.
        if (!inView) inViewSince = -1 else if (inViewSince < 0) inViewSince = nowMs
        if (stream != null && added > 0 && result.cellPx > 0) {
            val again = seenSent in 1 until MAX_SEEN && lastGrowAt < 0 && nowMs - lastSeenAt >= seenEveryMs && result.cellPx >= BeamPace.SHRINK_FROM
            if (seenSent == 0 || again) {
                seenSent++
                lastSeenAt = nowMs
                return Chime.Message(Chime.Kind.SEEN, stream, (result.cellPx * 10).roundToInt().coerceIn(1, 255))
            }
        }
        val since = if (inViewSince < 0) -1 else max(lastRecordAt, inViewSince)
        val wait = if (lastRecordAt >= 0) stuckMs else coldMs
        val target = stream ?: lastStream
        if (inView && target != null && since >= 0 && nowMs - since >= wait && (lastGrowAt < 0 || nowMs - lastGrowAt >= growEveryMs)) {
            lastGrowAt = nowMs
            return Chime.Message(Chime.Kind.GROW, target, 150)
        }
        if (stream != null) lastStream = stream
        return null
    }

    /**
     * The beam last read. Before any record arrives the stream id is unknown, and a GROW for stream 0 is
     * what a beaming side takes from a catching side that has read nothing yet: any beam in view.
     */
    private var lastStream: Int? = ANY_STREAM

    companion object {
        const val MAX_SEEN = 3

        /** Rounds of key chimes at most: 8 rounds 10 s apart cover a beam held well over a minute. */
        const val MAX_KEY_ROUNDS = 8

        /** [LightDecoder.Result.presence] from which a beam counts as in view. */
        const val PRESENCE = 0.04

        /** The stream id a GROW carries before the catching side knows which beam it is looking at. */
        const val ANY_STREAM = 0
    }
}

/**
 * Quiet first: the catching side's answers go above hearing ([Chime.Band.QUIET]) and come again audibly
 * only when the light shows they were not heard. A SEEN that should make the beaming side pack its cells
 * tighter, or a GROW that asks for larger ones, shows in the very frames the camera reads: if the cells
 * have not changed [confirmMs] after the quiet answer finished playing, it was not heard, so it goes
 * again audibly, and so does everything after it in this beam. A key's first round goes quietly, the
 * rest audibly; "caught it" is checked the same way by whoever plays it (the beaming side stops beaming
 * when it hears it). A beam that never needs to show anything stays silent.
 */
class QuietFirst(private val confirmMs: Long = 2_500) {
    var band: Chime.Band = Chime.Band.QUIET
        private set

    /** A quiet answer the beaming side was seen to act on (or a key that came after a quiet round). */
    var quietHeard = false
        private set

    private var pending: Chime.Message? = null
    private var pendingCellPx = 0.0
    private var playedAt = -1L

    /** [m] was just handed to the speaker while the camera saw cells of [cellPx]; tracked if it should change them. */
    fun sent(m: Chime.Message, cellPx: Double) {
        if (band != Chime.Band.QUIET) return
        val shows = (m.kind == Chime.Kind.SEEN && m.extra / 10.0 >= BeamPace.SHRINK_FROM) || m.kind == Chime.Kind.GROW
        if (!shows) return
        pending = m
        pendingCellPx = cellPx
        playedAt = -1L
    }

    /** The speaker finished playing the tracked answer, at [nowMs]. */
    fun played(nowMs: Long) {
        if (pending != null && playedAt < 0) playedAt = nowMs
    }

    /** After each frame (its cells as seen, 0 with no grid): the answer to play again audibly, if a quiet one went unheeded. */
    fun onFrame(cellPx: Double, nowMs: Long): Chime.Message? {
        val m = pending ?: return null
        val heeded = when (m.kind) {
            Chime.Kind.SEEN -> cellPx > 0 && cellPx < pendingCellPx * 0.9
            Chime.Kind.GROW -> cellPx > 0 && (pendingCellPx <= 0 || cellPx > pendingCellPx * 1.05)
            else -> true
        }
        if (heeded) {
            pending = null
            quietHeard = true
            return null
        }
        if (playedAt < 0 || nowMs - playedAt < confirmMs) return null
        pending = null
        band = Chime.Band.AUDIBLE
        return m
    }

    /** The band for a key's [round] (1 for the first): quietly once, then audibly (a second round means the first went unheard). */
    fun keyBand(round: Int): Chime.Band {
        if (round >= 2) band = Chime.Band.AUDIBLE
        return band
    }

    /** The key came back: a round sent quietly was heard. */
    fun keyCame() {
        if (band == Chime.Band.QUIET) quietHeard = true
    }
}
