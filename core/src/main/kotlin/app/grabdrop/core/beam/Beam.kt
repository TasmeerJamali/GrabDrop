package app.grabdrop.core.beam

import java.security.MessageDigest
import kotlin.math.min

/**
 * Beaming: moving one item from phone to phone with no radio at all, as a stream of records any
 * physical channel can carry (light from a screen into a camera today). Pure logic; the Android side
 * draws the records on screen and feeds what the camera reads back in.
 */
object Beam {
    /** Data symbols per fountain block: a block is at most this many records' payloads (about 3.3 MB). */
    const val BLOCK_SYMBOLS = 16_000
    const val BLOCK_BYTES = BLOCK_SYMBOLS.toLong() * LightRecord.PAYLOAD

    /** Most a beam carries (255 blocks would be the format's limit; this keeps a phone's memory sane). */
    const val MAX_BYTES = 64L * 1024 * 1024

    fun blocksFor(length: Long): Int = maxOf(1, ((length + BLOCK_BYTES - 1) / BLOCK_BYTES).toInt())
    fun blockLength(length: Long, block: Int): Long = min(BLOCK_BYTES, length - block * BLOCK_BYTES).coerceAtLeast(0)
    fun seed(stream: Int, block: Int): Long = (stream.toLong() and 0xFFFF_FFFFL) xor (block.toLong() * 0x9E3779B97F4A7C15uL.toLong())
}

/** One item as beamed: its name, its type and its bytes. */
class BeamItem(val name: String, val mime: String, val data: ByteArray) {
    /** The item's bytes behind a header: magic, name, type and the SHA-256 of the bytes. */
    fun pack(): ByteArray {
        val n = name.take(MAX_NAME).toByteArray(Charsets.UTF_8)
        val m = mime.take(MAX_MIME).toByteArray(Charsets.US_ASCII)
        val sha = MessageDigest.getInstance("SHA-256").digest(data)
        val out = ByteArray(4 + 2 + n.size + 2 + m.size + 32 + data.size)
        var at = 0
        MAGIC.copyInto(out, at); at += 4
        out[at++] = (n.size ushr 8).toByte(); out[at++] = n.size.toByte()
        n.copyInto(out, at); at += n.size
        out[at++] = (m.size ushr 8).toByte(); out[at++] = m.size.toByte()
        m.copyInto(out, at); at += m.size
        sha.copyInto(out, at); at += 32
        data.copyInto(out, at)
        return out
    }

    companion object {
        private val MAGIC = byteArrayOf('G'.code.toByte(), 'D'.code.toByte(), 'B'.code.toByte(), '1'.code.toByte())
        const val MAX_NAME = 255
        const val MAX_MIME = 127

        /**
         * The type a text snippet (a typed note or a shared link, not a text file) beams with, so the
         * catching side shows it as text, a link it can open, rather than as a file.
         */
        const val SNIPPET_MIME = "text/plain; grabdrop=snippet"

        fun isSnippet(mime: String): Boolean = mime.substringBefore(';').trim() == "text/plain" && mime.contains("grabdrop=snippet")

        /** Bytes [pack] adds around the data: what a beam carries beyond the item itself. */
        fun overhead(name: String, mime: String): Int =
            4 + 2 + name.take(MAX_NAME).toByteArray(Charsets.UTF_8).size + 2 + mime.take(MAX_MIME).toByteArray(Charsets.US_ASCII).size + 32

        /** The item in [blob], or null if it is not one or its bytes do not match their SHA-256. */
        fun unpack(blob: ByteArray): BeamItem? {
            if (blob.size < 4 + 2 + 2 + 32 || !blob.copyOfRange(0, 4).contentEquals(MAGIC)) return null
            var at = 4
            val nl = ((blob[at].toInt() and 0xff) shl 8) or (blob[at + 1].toInt() and 0xff); at += 2
            if (at + nl + 2 > blob.size) return null
            val name = String(blob, at, nl, Charsets.UTF_8); at += nl
            val ml = ((blob[at].toInt() and 0xff) shl 8) or (blob[at + 1].toInt() and 0xff); at += 2
            if (at + ml + 32 > blob.size) return null
            val mime = String(blob, at, ml, Charsets.US_ASCII); at += ml
            val sha = blob.copyOfRange(at, at + 32); at += 32
            val data = blob.copyOfRange(at, blob.size)
            if (!MessageDigest.getInstance("SHA-256").digest(data).contentEquals(sha)) return null
            return BeamItem(name, mime, data)
        }
    }
}

/**
 * What was staged together goes together: one item beams as itself (`GDB1`, see [BeamItem]), several as a
 * bundle of them: `GDBN`, the count (u16), then each item's length (u32) and the item as [BeamItem.pack]
 * writes it, with its own SHA-256. A receiver keeps the bundle only if every item in it checks out.
 */
object BeamBundle {
    private val MAGIC = byteArrayOf('G'.code.toByte(), 'D'.code.toByte(), 'B'.code.toByte(), 'N'.code.toByte())
    const val MAX_ITEMS = 2_000

    fun pack(items: List<BeamItem>): ByteArray {
        require(items.isNotEmpty() && items.size <= MAX_ITEMS) { "1 to $MAX_ITEMS items in a beam" }
        if (items.size == 1) return items[0].pack()
        val packed = items.map { it.pack() }
        val out = ByteArray(4 + 2 + packed.sumOf { 4 + it.size })
        MAGIC.copyInto(out, 0)
        var at = 4
        out[at++] = (items.size ushr 8).toByte()
        out[at++] = items.size.toByte()
        for (one in packed) {
            out[at++] = (one.size ushr 24).toByte()
            out[at++] = (one.size ushr 16).toByte()
            out[at++] = (one.size ushr 8).toByte()
            out[at++] = one.size.toByte()
            one.copyInto(out, at)
            at += one.size
        }
        return out
    }

    /** The items in [blob] (one item or a bundle of them), or null if any of it does not check out. */
    fun unpack(blob: ByteArray): List<BeamItem>? {
        if (blob.size < 4 || !blob.copyOfRange(0, 4).contentEquals(MAGIC)) return BeamItem.unpack(blob)?.let { listOf(it) }
        if (blob.size < 6) return null
        val n = ((blob[4].toInt() and 0xff) shl 8) or (blob[5].toInt() and 0xff)
        if (n < 2 || n > MAX_ITEMS) return null
        var at = 6
        val items = ArrayList<BeamItem>(n)
        repeat(n) {
            if (at + 4 > blob.size) return null
            val len = ((blob[at].toInt() and 0xff) shl 24) or ((blob[at + 1].toInt() and 0xff) shl 16) or
                ((blob[at + 2].toInt() and 0xff) shl 8) or (blob[at + 3].toInt() and 0xff)
            at += 4
            if (len < 0 || at + len > blob.size) return null
            items += BeamItem.unpack(blob.copyOfRange(at, at + len)) ?: return null
            at += len
        }
        return items.takeIf { at == blob.size }
    }

    /** Bytes [pack] adds around the items' data, for items with these names and types. */
    fun overhead(namesAndTypes: List<Pair<String, String>>): Long =
        if (namesAndTypes.size == 1) BeamItem.overhead(namesAndTypes[0].first, namesAndTypes[0].second).toLong()
        else 6L + namesAndTypes.sumOf { (name, mime) -> 4L + BeamItem.overhead(name, mime) }
}

/**
 * Makes the records of one beam: for each block, its data symbols first, then repair symbols without
 * end. Blocks get turns in proportion to their size (the one furthest behind for its size goes next),
 * so a beam of one full block and one small one does not spend half its frames on the small one after
 * it is done. A receiver can start watching at any moment.
 *
 * A [sealed] beam's [blob] is ciphertext ([BeamSeal.seal]); once the catching phone's key is heard, its
 * key record ([setKey]) goes out in the first record of every frame for [KEY_FIRST_FRAMES] frames, then
 * of every [KEY_EVERY]th, so a camera that missed some frames still meets it soon.
 */
class BeamSender(blob: ByteArray, val stream: Int, val sealed: Boolean = false) {
    val length: Long = blob.size.toLong()
    private val encoders: List<FountainEncoder>
    private val next: LongArray

    /** Set from any thread; taken up by the thread making frames. */
    @Volatile private var newKey: ByteArray? = null
    private var key: ByteArray? = null
    private var keyFramesLeft = 0
    private var keyEsi = 0L
    private var frames = 0L

    /** A sealed beam's key record payload ([BeamSeal.keyRecord]): beamed from the next frame on. */
    fun setKey(payload: ByteArray) {
        require(sealed && payload.size == LightRecord.PAYLOAD)
        newKey = payload.copyOf()
    }

    init {
        require(length <= Beam.MAX_BYTES) { "at most ${Beam.MAX_BYTES} bytes per beam" }
        val blocks = Beam.blocksFor(length)
        encoders = List(blocks) { b ->
            val from = (b * Beam.BLOCK_BYTES).toInt()
            val to = (from + Beam.blockLength(length, b)).toInt()
            FountainEncoder(blob.copyOfRange(from, to), LightRecord.PAYLOAD, Beam.seed(stream, b))
        }
        next = LongArray(blocks)
    }

    /** Data symbols across all blocks: the fewest records any receiver needs. */
    val symbols: Int get() = encoders.sumOf { it.k }

    /** One frame's [n] records. Synchronized: a producer being replaced may still be finishing its frame. */
    @Synchronized
    fun nextRecords(n: Int): List<LightRecord> {
        frames++
        newKey?.let {
            key = it
            newKey = null
            keyFramesLeft = KEY_FIRST_FRAMES
        }
        val k = key
        // A frame of one record carries the key only every so often, never in a row.
        val withKey = k != null && ((keyFramesLeft > 0 && (n >= 2 || frames % 2 == 0L)) || frames % KEY_EVERY == 0L)
        if (withKey && keyFramesLeft > 0) keyFramesLeft--
        return List(n) { i ->
            if (withKey && i == 0) {
                LightRecord(stream, length, BeamSeal.KEY_BLOCK, keyEsi++ and 0xFFFF_FFFFL, k!!, sealed = true)
            } else {
                var b = 0
                for (j in 1 until encoders.size) if (next[j].toDouble() / encoders[j].k < next[b].toDouble() / encoders[b].k) b = j
                val esi = next[b]++
                LightRecord(stream, length, b, esi, encoders[b].symbol(esi), sealed)
            }
        }
    }

    companion object {
        const val KEY_FIRST_FRAMES = 20
        const val KEY_EVERY = 4
    }
}

/**
 * Rebuilds a beam from the records the camera reads, in any order, with any lost. Up to three streams
 * are kept apart at once (two phones beaming within the camera's view, or a stray record from an
 * earlier beam), so no record of one ever disturbs another; the first to complete is the result.
 *
 * A sealed beam ([BeamSeal]) completes only once a key record wrapped for [keys] has come and its
 * ciphertext opens with the content key in it. Without [keys] sealed beams are never opened.
 */
class BeamReceiver(val keys: BeamKeys? = null) {
    private class Stream(val id: Int, val length: Long, val sealed: Boolean) {
        private val ks = IntArray(Beam.blocksFor(length)) { b -> Fountain.symbolsFor(Beam.blockLength(length, b), LightRecord.PAYLOAD) }
        private val totalK = ks.sum()

        /** Each block's decoder, made when its first record arrives: a record's length alone allocates nothing. */
        val decoders = arrayOfNulls<FountainDecoder>(ks.size)
        fun decoder(b: Int): FountainDecoder = decoders[b]
            ?: FountainDecoder(ks[b], LightRecord.PAYLOAD, Beam.blockLength(length, b), Beam.seed(id, b)).also { decoders[b] = it }
        val complete: Boolean get() = decoders.all { it != null && it.isComplete }
        var useful = 0
        var lastUseful = 0L
        var done: ByteArray? = null
        val progress: Double get() = if (done != null) 1.0 else decoders.sumOf { it?.solved ?: 0 }.toDouble() / totalK

        /** A sealed beam rebuilt whole, waiting for its content key. */
        var ciphertext: ByteArray? = null

        /**
         * Content keys that came for this phone, not yet tried against the whole ciphertext. Anyone who
         * heard this phone's public key can make a key record for it, so a forged one must not block the
         * real one: each is kept until it can be tried, and one that fails is never tried again.
         */
        val candidates = ArrayList<ByteArray>()
        val tried = ArrayList<ByteArray>()
        val failed: Boolean get() = done == null && tried.size >= MAX_KEY_TRIES
    }

    private val streams = LinkedHashMap<Int, Stream>()
    private var tick = 0L

    /** The stream furthest along, if any. */
    private val leader: Stream? get() = streams.values.firstOrNull { it.done != null } ?: streams.values.maxByOrNull { it.progress }

    val stream: Int? get() = leader?.id
    val length: Long get() = leader?.length ?: 0

    /** Records taken into the leading stream (new ones only). */
    val useful: Int get() = leader?.useful ?: 0

    /** Share of the leading stream rebuilt, 0 to 1. */
    val progress: Double get() = leader?.progress ?: 0.0

    val isComplete: Boolean get() = streams.values.any { it.done != null }

    /** Whether the leading stream is a sealed beam. */
    val sealed: Boolean get() = leader?.sealed == true

    /** The leading stream is sealed and no content key for it has come: time to chime this phone's key. */
    val needsKey: Boolean get() = leader?.let { it.sealed && it.done == null && it.candidates.isEmpty() && !it.failed } ?: false

    /** The leading stream is rebuilt whole but sealed, its content key not here yet. */
    val locked: Boolean get() = leader?.let { it.ciphertext != null && it.done == null } ?: false

    /** The leading stream could not be opened with any key that came for this phone. */
    val failed: Boolean get() = leader?.failed == true

    /** Takes a record; true if it added anything. */
    fun add(r: LightRecord): Boolean {
        if (r.length > Beam.MAX_BYTES) return false
        if (r.sealed && r.block == BeamKeyLight.OFFER_BLOCK) return false  // a key shown by a catching phone, not a beam
        tick++
        var s = streams[r.stream]
        if (s == null) {
            if (streams.size >= MAX_STREAMS) {
                // Forget the stream that has gone longest without adding anything.
                val stale = streams.values.filter { it.done == null }.minByOrNull { it.lastUseful } ?: return false
                streams.remove(stale.id)
            }
            s = Stream(r.stream, r.length, r.sealed)
            streams[r.stream] = s
        } else if (s.length != r.length || s.sealed != r.sealed) {
            return false  // contradicts its own stream: never mixed in
        }
        if (s.done != null || s.failed) return false
        if (r.sealed && r.block == BeamSeal.KEY_BLOCK) {
            if (keys == null) return false
            val key = BeamSeal.contentKey(r.payload, r.stream, keys) ?: return false  // another phone's
            if (s.candidates.any { it.contentEquals(key) } || s.tried.any { it.contentEquals(key) }) return false
            if (s.candidates.size >= MAX_CANDIDATES) s.candidates.removeAt(0)
            s.candidates += key
            s.lastUseful = tick
            open(s)
            return true
        }
        if (r.block >= s.decoders.size) return false
        if (!s.decoder(r.block).add(r.esi, r.payload)) return false
        s.useful++
        s.lastUseful = tick
        if (s.complete) {
            val out = ByteArray(s.length.toInt())
            for ((b, dec) in s.decoders.withIndex()) dec!!.result().copyInto(out, (b * Beam.BLOCK_BYTES).toInt())
            if (s.sealed) {
                s.ciphertext = out
                open(s)
            } else {
                s.done = out
            }
        }
        return true
    }

    /** Opens a sealed stream once it has its ciphertext, trying each content key that came; one that fails is dropped. */
    private fun open(s: Stream) {
        val c = s.ciphertext ?: return
        while (s.candidates.isNotEmpty() && s.done == null && !s.failed) {
            val k = s.candidates.removeAt(0)
            s.tried += k
            val plain = BeamSeal.open(c, k, s.id) ?: continue  // not this beam's key: a forged record, say
            s.done = plain
            s.ciphertext = null
        }
    }

    /** The first completed beam's bytes. */
    fun result(): ByteArray? = streams.values.firstNotNullOfOrNull { it.done }

    private companion object {
        const val MAX_STREAMS = 3

        /** Keys tried against a sealed beam before it is given up (each a whole decryption). */
        const val MAX_KEY_TRIES = 16

        /** Untried keys kept for a sealed beam at once; the oldest makes room. */
        const val MAX_CANDIDATES = 4
    }
}
