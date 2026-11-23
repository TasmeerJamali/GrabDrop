package app.grabdrop.core.beam

import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * X25519 (RFC 7748): the one-time key agreement of a sealed beam, in plain Kotlin so it runs the same on
 * Android 8.0 (whose own crypto has no X25519) and on any desktop JVM. BigInteger arithmetic takes a few
 * milliseconds and is not constant-time; acceptable for key pairs made for one beam and thrown away,
 * which leave nothing to time over and over.
 */
object X25519 {
    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val P_MINUS_2: BigInteger = P.subtract(BigInteger.valueOf(2))
    private val A24: BigInteger = BigInteger.valueOf(121_665)
    private val BASE = ByteArray(32).also { it[0] = 9 }

    /** A fresh secret: 32 random bytes (clamped when used). */
    fun newSecret(random: SecureRandom = SecureRandom()): ByteArray = ByteArray(32).also { random.nextBytes(it) }

    fun publicKey(secret: ByteArray): ByteArray = scalarMult(secret, BASE)

    /** The secret shared with the owner of [public]; null when it comes out all zeros (a low-order key, refused). */
    fun agree(secret: ByteArray, public: ByteArray): ByteArray? = scalarMult(secret, public).takeIf { s -> s.any { it.toInt() != 0 } }

    /** X25519(k, u) as RFC 7748 section 5 defines it: little-endian, the scalar clamped, u's top bit ignored. */
    fun scalarMult(k: ByteArray, u: ByteArray): ByteArray {
        require(k.size == 32 && u.size == 32) { "keys are 32 bytes" }
        val clamped = k.copyOf()
        clamped[0] = (clamped[0].toInt() and 248).toByte()
        clamped[31] = ((clamped[31].toInt() and 127) or 64).toByte()
        val scalar = fromLittleEndian(clamped)
        val point = u.copyOf()
        point[31] = (point[31].toInt() and 127).toByte()
        val x1 = fromLittleEndian(point).mod(P)
        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = x1
        var z3 = BigInteger.ONE
        var swapped = false
        for (t in 254 downTo 0) {
            val bit = scalar.testBit(t)
            if (swapped != bit) {
                var tmp = x2; x2 = x3; x3 = tmp
                tmp = z2; z2 = z3; z3 = tmp
            }
            swapped = bit
            val a = x2.add(z2).mod(P)
            val aa = a.multiply(a).mod(P)
            val b = x2.subtract(z2).mod(P)
            val bb = b.multiply(b).mod(P)
            val e = aa.subtract(bb).mod(P)
            val c = x3.add(z3).mod(P)
            val d = x3.subtract(z3).mod(P)
            val da = d.multiply(a).mod(P)
            val cb = c.multiply(b).mod(P)
            val sum = da.add(cb).mod(P)
            val diff = da.subtract(cb).mod(P)
            x3 = sum.multiply(sum).mod(P)
            z3 = x1.multiply(diff.multiply(diff)).mod(P)
            x2 = aa.multiply(bb).mod(P)
            z2 = e.multiply(aa.add(A24.multiply(e))).mod(P)
        }
        if (swapped) {
            x2 = x3
            z2 = z3
        }
        return toLittleEndian(x2.multiply(z2.modPow(P_MINUS_2, P)).mod(P))
    }

    private fun fromLittleEndian(b: ByteArray): BigInteger = BigInteger(1, b.reversedArray())

    private fun toLittleEndian(v: BigInteger): ByteArray {
        val be = v.toByteArray()
        val out = ByteArray(32)
        for (i in 0 until minOf(32, be.size)) out[i] = be[be.size - 1 - i]
        return out
    }
}

/** HKDF with HMAC-SHA256 (RFC 5869). */
object Hkdf {
    fun sha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..255 * 32)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArray(length)
        var t = ByteArray(0)
        var at = 0
        var i = 1
        while (at < length) {
            mac.update(t)
            mac.update(info)
            mac.update(i.toByte())
            t = mac.doFinal()
            val n = minOf(t.size, length - at)
            t.copyInto(out, at, 0, n)
            at += n
            i++
        }
        return out
    }
}

/**
 * A sealed beam: private even from a camera filming the screen and a microphone in the room.
 *
 * The beaming phone encrypts what it beams (AES-256-GCM) under a fresh content key and beams only that.
 * The catching phone, seeing a sealed beam, chimes its own one-time public key ([BeamKeyChime]); the
 * beaming phone agrees a secret with it (X25519), wraps the content key under a key derived from that
 * secret (HKDF-SHA256, then AES-256-GCM) and beams the result in key records among the data. Whoever
 * watches and listens sees two public keys, a wrapped key and ciphertext: nothing opens without one of
 * the two secrets, which never leave their phones. A beaming phone that hears two different keys stops
 * rather than choose ([BeamKeyListener]): one could be an impostor's.
 */
object BeamSeal {
    /** Block number of a sealed beam's key records (data blocks are numbered from 0, far below it). */
    const val KEY_BLOCK = 255
    const val KEY_BYTES = 32
    private const val TAG_BYTES = 16

    /** Bytes sealing adds to a beam (the cipher's tag). */
    const val OVERHEAD = TAG_BYTES
    private const val FORMAT = 1
    private val CONTENT_AAD = "GDS1".toByteArray(Charsets.US_ASCII)
    private val WRAP_AAD = "GDK1".toByteArray(Charsets.US_ASCII)
    private val SALT = "GrabDrop sealed beam".toByteArray(Charsets.US_ASCII)

    /** A beam's bytes sealed under a fresh content key, with the beaming side's one-time key pair. */
    class Sealed internal constructor(val ciphertext: ByteArray, internal val contentKey: ByteArray, internal val secret: ByteArray, val public: ByteArray)

    fun seal(blob: ByteArray, stream: Int, random: SecureRandom = SecureRandom()): Sealed {
        val key = ByteArray(KEY_BYTES).also { random.nextBytes(it) }
        val secret = X25519.newSecret(random)
        return Sealed(encrypt(key, aad(CONTENT_AAD, stream), blob), key, secret, X25519.publicKey(secret))
    }

    /** The beam's bytes, or null if [ciphertext] does not open with [contentKey] (damaged, or another beam's). */
    fun open(ciphertext: ByteArray, contentKey: ByteArray, stream: Int): ByteArray? = decrypt(contentKey, aad(CONTENT_AAD, stream), ciphertext)

    /** The first 8 bytes of a public key's SHA-256: which phone a key record is for. */
    fun fingerprint(public: ByteArray): ByteArray = sha256(public).copyOf(8)

    /**
     * A key record's payload: format (1), the beaming side's public key (32), the catching phone's
     * fingerprint (8), the content key wrapped for it (48), zeros. Null if [receiverPublic] is unusable.
     */
    fun keyRecord(sealed: Sealed, stream: Int, receiverPublic: ByteArray): ByteArray? {
        if (receiverPublic.size != 32) return null
        val shared = X25519.agree(sealed.secret, receiverPublic) ?: return null
        val wrapped = encrypt(wrapKey(shared, sealed.public, receiverPublic, stream), aad(WRAP_AAD, stream), sealed.contentKey)
        val p = ByteArray(LightRecord.PAYLOAD)
        p[0] = FORMAT.toByte()
        sealed.public.copyInto(p, 1)
        fingerprint(receiverPublic).copyInto(p, 33)
        wrapped.copyInto(p, 41)
        return p
    }

    /** The content key in a key record's [payload] if it was wrapped for [keys]; null if it is another phone's or does not check out. */
    fun contentKey(payload: ByteArray, stream: Int, keys: BeamKeys): ByteArray? {
        if (payload.size != LightRecord.PAYLOAD || payload[0].toInt() != FORMAT) return null
        if (!payload.copyOfRange(33, 41).contentEquals(keys.fingerprint)) return null
        val senderPublic = payload.copyOfRange(1, 33)
        val shared = X25519.agree(keys.secret, senderPublic) ?: return null
        return decrypt(wrapKey(shared, senderPublic, keys.public, stream), aad(WRAP_AAD, stream), payload.copyOfRange(41, 41 + KEY_BYTES + TAG_BYTES))
    }

    private fun wrapKey(shared: ByteArray, senderPublic: ByteArray, receiverPublic: ByteArray, stream: Int): ByteArray =
        Hkdf.sha256(shared, SALT, senderPublic + receiverPublic + intBytes(stream), KEY_BYTES)

    private fun aad(label: ByteArray, stream: Int) = label + intBytes(stream)

    // Each key encrypts exactly one thing (a fresh content key per beam, a fresh wrap key per agreement),
    // so a fixed nonce is safe.
    private fun cipher(mode: Int, key: ByteArray, aad: ByteArray): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, ByteArray(12)))
        updateAAD(aad)
    }

    private fun encrypt(key: ByteArray, aad: ByteArray, data: ByteArray): ByteArray = cipher(Cipher.ENCRYPT_MODE, key, aad).doFinal(data)

    private fun decrypt(key: ByteArray, aad: ByteArray, data: ByteArray): ByteArray? = try {
        cipher(Cipher.DECRYPT_MODE, key, aad).doFinal(data)
    } catch (e: GeneralSecurityException) {
        null
    }

    internal fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

    internal fun intBytes(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
}

/** A catching phone's one-time key pair for sealed beams, and the 4-bit tag its key chimes carry. */
class BeamKeys(secret: ByteArray = X25519.newSecret(), val tag: Int = SecureRandom().nextInt(16)) {
    internal val secret: ByteArray = secret.copyOf()
    val public: ByteArray = X25519.publicKey(this.secret)
    val fingerprint: ByteArray = BeamSeal.fingerprint(public)

    init {
        require(secret.size == 32 && tag in 0..15)
    }

    /** The chimes that tell a beaming phone this key. */
    fun chimes(): List<Chime.Message> = BeamKeyChime.messages(public, tag)
}

/**
 * A public key by sound: 32 bytes in [PARTS] chimes of 4 bytes, then a check chime (the first 4 bytes of
 * the key's SHA-256), all of the same key carrying the same 4-bit tag. In a [Chime.Kind.KEY] message the
 * 4 bytes ride where a stream id rides in the others, and the extra byte is (tag << 4) | part.
 */
object BeamKeyChime {
    const val PARTS = 8
    const val CHECK_PART = PARTS

    fun messages(public: ByteArray, tag: Int): List<Chime.Message> {
        require(public.size == 32 && tag in 0..15)
        val check = BeamSeal.sha256(public)
        return List(PARTS + 1) { i ->
            val src = if (i < PARTS) public else check
            val at = if (i < PARTS) i * 4 else 0
            val word = ((src[at].toInt() and 0xff) shl 24) or ((src[at + 1].toInt() and 0xff) shl 16) or
                ((src[at + 2].toInt() and 0xff) shl 8) or (src[at + 3].toInt() and 0xff)
            Chime.Message(Chime.Kind.KEY, word, (tag shl 4) or i)
        }
    }
}

/**
 * The beaming side's ear for keys: whole keys out of the parts heard, each checked against a check
 * chime. Each part keeps up to [MAX_VALUES] different values heard for it (a misheard part and its
 * repeat, or two phones that drew the same tag), and every combination is tried against the checks
 * heard, so neither a mishearing nor a shared tag hides a key. [heard] holds every distinct checked key
 * in the order completed: more than one means two phones answered (or one of them is an impostor), and a
 * beaming phone must not pick.
 */
class BeamKeyListener {
    private val parts = HashMap<Int, Array<MutableList<ByteArray>>>()
    private val keys = ArrayList<ByteArray>()

    val heard: List<ByteArray> get() = keys.map { it.copyOf() }

    /** Takes a chime; the keys it completed that were not heard before (usually none, or one). */
    fun on(m: Chime.Message): List<ByteArray> {
        if (m.kind != Chime.Kind.KEY) return emptyList()
        val tag = (m.extra ushr 4) and 0x0F
        val part = m.extra and 0x0F
        if (part > BeamKeyChime.CHECK_PART) return emptyList()
        val slots = parts.getOrPut(tag) { Array(BeamKeyChime.PARTS + 1) { ArrayList<ByteArray>() } }
        val value = BeamSeal.intBytes(m.stream)
        val values = slots[part]
        if (values.any { it.contentEquals(value) }) return emptyList()
        if (values.size >= MAX_VALUES) values.removeAt(0)
        values += value
        if (slots.any { it.isEmpty() }) return emptyList()
        // Every combination of the values heard for the key parts (at most 2^8), against every check heard.
        val found = ArrayList<ByteArray>()
        val choice = IntArray(BeamKeyChime.PARTS)
        val key = ByteArray(32)
        val checks = slots[BeamKeyChime.CHECK_PART]
        while (true) {
            for (i in 0 until BeamKeyChime.PARTS) slots[i][choice[i]].copyInto(key, i * 4)
            val sum = BeamSeal.sha256(key).copyOf(4)
            if (checks.any { it.contentEquals(sum) } && keys.none { it.contentEquals(key) }) {
                keys += key.copyOf()
                found += key.copyOf()
            }
            var i = 0
            while (i < BeamKeyChime.PARTS) {
                choice[i]++
                if (choice[i] < slots[i].size) break
                choice[i] = 0
                i++
            }
            if (i == BeamKeyChime.PARTS) break
        }
        return found
    }

    companion object {
        const val MAX_VALUES = 2
    }
}

/**
 * A key shown by light. When the two phones are face to face (the beaming phone held face down above the
 * catching one, the pour), the catching phone's screen faces the beaming phone's front camera: it shows
 * its public key as one frame of large cells, and the beaming phone reads it. A stranger's speaker cannot
 * reach into that path, and nobody else's screen is between the two phones, so a poured beam waits a
 * moment for this key before it trusts one heard by sound.
 */
object BeamKeyLight {
    /** Block number of a key offer record (key records use 255; data blocks are numbered far below). */
    const val OFFER_BLOCK = 254
    private const val FORMAT = 2

    /**
     * The record a catching phone shows: format, its public key, the first 4 bytes of the key's SHA-256,
     * then filler bytes (i x 167 + 13) mod 256, as a frame's spare room has: the frame holds this record
     * alone, and zeros would draw a large flat black patch for a camera to meter on.
     */
    fun offer(keys: BeamKeys): LightRecord {
        val p = ByteArray(LightRecord.PAYLOAD) { ((it * 167 + 13) and 0xff).toByte() }
        p[0] = FORMAT.toByte()
        keys.public.copyInto(p, 1)
        BeamSeal.sha256(keys.public).copyInto(p, 33, 0, 4)
        return LightRecord(0, 0, OFFER_BLOCK, 0, p, sealed = true)
    }

    /** The public key a record offers, or null if it is not a key offer. */
    fun offered(r: LightRecord): ByteArray? {
        if (!r.sealed || r.block != OFFER_BLOCK || r.payload[0].toInt() != FORMAT) return null
        val key = r.payload.copyOfRange(1, 33)
        if (!BeamSeal.sha256(key).copyOf(4).contentEquals(r.payload.copyOfRange(33, 37))) return null
        return key
    }

    /**
     * The frame a catching phone shows on a screen of [width] by [height] pixels: cells as large as still
     * carry one whole codeword (a front camera a hand's length away is seldom in focus), every codeword the offer.
     */
    fun frame(keys: BeamKeys, width: Int, height: Int): Pair<LightGrid, IntArray> {
        var px = 4
        while (px < 400 && LightGrid.forScreen(width, height, px + 1).codewords >= 1) px++
        val grid = LightGrid.forScreen(width, height, px)
        val code = offer(keys).toCodeword()
        return grid to LightEncoder.cells(grid, List(maxOf(1, grid.codewords)) { code })
    }
}
