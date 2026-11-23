package app.grabdrop.core.beam

import java.security.SecureRandom
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters

/** A sealed beam: the key agreement and key derivation are the standard ones; only the phone that answered opens it. */
class SealTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** A deterministic "random" for repeatable tests (never used outside them). */
    private fun seeded(seed: Long) = SecureRandom.getInstance("SHA1PRNG").apply { setSeed(seed) }

    @Test
    fun x25519MatchesRfc7748() {
        // RFC 7748 section 6.1: Alice and Bob.
        val aliceSecret = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val bobSecret = hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        val alicePublic = X25519.publicKey(aliceSecret)
        val bobPublic = X25519.publicKey(bobSecret)
        assertContentEquals(hex("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a"), alicePublic)
        assertContentEquals(hex("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f"), bobPublic)
        val shared = hex("4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742")
        assertContentEquals(shared, X25519.agree(aliceSecret, bobPublic))
        assertContentEquals(shared, X25519.agree(bobSecret, alicePublic))
    }

    @Test
    fun x25519AgreesWithBouncyCastleOnRandomKeys() {
        val r = Random(11)
        repeat(60) {
            val k = ByteArray(32).also { b -> r.nextBytes(b) }
            val u = ByteArray(32).also { b -> r.nextBytes(b) }
            val theirs = ByteArray(32)
            org.bouncycastle.math.ec.rfc7748.X25519.scalarMult(k, 0, u, 0, theirs, 0)
            assertContentEquals(theirs, X25519.scalarMult(k, u), "trial $it")
        }
    }

    @Test
    fun aLowOrderKeyIsRefused() {
        val secret = X25519.newSecret()
        assertNull(X25519.agree(secret, ByteArray(32)), "the all-zero point")
        val one = ByteArray(32).also { it[0] = 1 }
        assertNull(X25519.agree(secret, one), "a point of order 4")
        val sealed = BeamSeal.seal(byteArrayOf(1, 2, 3), 5)
        assertNull(BeamSeal.keyRecord(sealed, 5, ByteArray(32)), "no key record for such a key")
    }

    @Test
    fun hkdfMatchesRfc5869AndBouncyCastle() {
        // RFC 5869 appendix A.1.
        val ikm = ByteArray(22) { 0x0b }
        val salt = hex("000102030405060708090a0b0c")
        val info = hex("f0f1f2f3f4f5f6f7f8f9")
        val okm = hex("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865")
        assertContentEquals(okm, Hkdf.sha256(ikm, salt, info, 42))
        val r = Random(3)
        repeat(20) {
            val i = ByteArray(1 + r.nextInt(80)).also { b -> r.nextBytes(b) }
            val s = ByteArray(r.nextInt(40)).also { b -> r.nextBytes(b) }
            val f = ByteArray(r.nextInt(40)).also { b -> r.nextBytes(b) }
            val n = 1 + r.nextInt(100)
            val theirs = ByteArray(n)
            HKDFBytesGenerator(SHA256Digest()).apply { init(HKDFParameters(i, s, f)) }.generateBytes(theirs, 0, n)
            assertContentEquals(theirs, Hkdf.sha256(i, s, f, n), "trial $it")
        }
    }

    @Test
    fun onlyThePhoneTheKeyWasWrappedForOpensTheBeam() {
        val blob = ByteArray(5_000) { (it * 31).toByte() }
        val stream = 0x5EA1ED
        val sealed = BeamSeal.seal(blob, stream)
        assertEquals(blob.size + BeamSeal.OVERHEAD, sealed.ciphertext.size)
        assertTrue(!sealed.ciphertext.copyOf(blob.size).contentEquals(blob), "not the bytes themselves")
        val catcher = BeamKeys()
        val record = assertNotNull(BeamSeal.keyRecord(sealed, stream, catcher.public))
        val key = assertNotNull(BeamSeal.contentKey(record, stream, catcher), "the phone that answered")
        assertContentEquals(blob, BeamSeal.open(sealed.ciphertext, key, stream))

        // Someone who saw and heard everything: the record, the ciphertext, both public keys.
        val bystander = BeamKeys()
        assertNull(BeamSeal.contentKey(record, stream, bystander), "a key record for another phone")
        val forged = record.copyOf().also { bystander.fingerprint.copyInto(it, 33) }
        assertNull(BeamSeal.contentKey(forged, stream, bystander), "naming the bystander does not make it theirs")
        assertNull(BeamSeal.contentKey(record, stream + 1, catcher), "bound to its stream")
        val damaged = record.copyOf().also { it[50] = (it[50].toInt() xor 1).toByte() }
        assertNull(BeamSeal.contentKey(damaged, stream, catcher), "a damaged wrapped key")
        val tampered = sealed.ciphertext.copyOf().also { it[100] = (it[100].toInt() xor 0x40).toByte() }
        assertNull(BeamSeal.open(tampered, key, stream), "a changed byte of ciphertext")
        assertNull(BeamSeal.open(sealed.ciphertext, ByteArray(32), stream), "the wrong content key")
    }

    @Test
    fun aKeyGoesByNineChimesAndAMisheardPartWaitsForItsRepeat() {
        val keys = BeamKeys(X25519.newSecret(seeded(1)), tag = 6)
        val chimes = keys.chimes()
        assertEquals(BeamKeyChime.PARTS + 1, chimes.size)
        assertTrue(chimes.all { it.kind == Chime.Kind.KEY && it.extra ushr 4 == 6 })
        chimes.forEach { assertEquals(it, Chime.Message.of(it.bytes())) }

        val ear = BeamKeyListener()
        for (m in chimes.dropLast(1)) assertTrue(ear.on(m).isEmpty())
        assertContentEquals(keys.public, ear.on(chimes.last()).single())
        assertTrue(ear.on(chimes[3]).isEmpty(), "heard again: nothing new")

        // A part misheard (a byte wrong after error correction): the check fails until the true part comes.
        val ear2 = BeamKeyListener()
        val wrong = chimes[2].copy(stream = chimes[2].stream xor 0x100)
        for ((i, m) in chimes.withIndex()) assertTrue(ear2.on(if (i == 2) wrong else m).isEmpty())
        assertTrue(ear2.heard.isEmpty())
        assertContentEquals(keys.public, ear2.on(chimes[2]).single())

        // Two phones answer (or an impostor does): both keys are heard, and the beaming side sees two.
        val other = BeamKeys(X25519.newSecret(seeded(2)), tag = 9)
        for (m in other.chimes()) ear.on(m)
        assertEquals(2, ear.heard.size)
    }

    /** Two phones that drew the same tag (1 in 16): their parts interleave, and both keys still come out. */
    @Test
    fun twoPhonesWithTheSameTagAreBothHeard() {
        val a = BeamKeys(X25519.newSecret(seeded(3)), tag = 4)
        val b = BeamKeys(X25519.newSecret(seeded(4)), tag = 4)
        val ear = BeamKeyListener()
        for ((x, y) in a.chimes().zip(b.chimes())) {
            ear.on(x)
            ear.on(y)
        }
        val heard = ear.heard
        assertEquals(2, heard.size, "both keys, so the beaming side stops instead of waiting forever")
        assertTrue(heard.any { it.contentEquals(a.public) } && heard.any { it.contentEquals(b.public) })
    }

    /**
     * The key by light: the catching phone's frame, photographed by a front camera a hand's length away
     * (out of focus, tilted, unevenly lit), gives its public key; anything else gives none.
     */
    @Test
    fun aKeyShownByLightIsReadThroughAnOutOfFocusCamera() {
        val keys = BeamKeys(X25519.newSecret(seeded(5)), tag = 2)
        val offer = BeamKeyLight.offer(keys)
        assertContentEquals(keys.public, BeamKeyLight.offered(assertNotNull(LightRecord.fromCodeword(offer.toCodeword()))))
        val damaged = offer.copy(payload = offer.payload.copyOf().also { it[5] = (it[5].toInt() xor 1).toByte() })
        assertNull(BeamKeyLight.offered(damaged), "its check catches a changed key")
        assertNull(BeamKeyLight.offered(LightRecord(1, 10, 0, 0, ByteArray(LightRecord.PAYLOAD), sealed = true)), "a data record offers nothing")
        assertFalse(BeamReceiver(BeamKeys()).add(offer), "a receiver takes no key offer for a beam")

        val (grid, cells) = BeamKeyLight.frame(keys, 1080, 2400)
        assertTrue(grid.codewords >= 1)
        val cellPx = minOf(1080 / (grid.columns + 4), 2400 / (grid.rows + 4))
        assertTrue(cellPx >= 30, "large cells: $cellPx px on a 1080 by 2400 screen")
        val screen = app.grabdrop.core.testutil.CameraSim.screen(grid, cells, 12)
        var read = 0
        for (t in 0 until 8) {
            val r = Random(40L + t)
            val shot = app.grabdrop.core.testutil.CameraSim.Shot(
                fill = 0.6 + r.nextDouble() * 0.3, rollDeg = r.nextDouble() * 30 - 15, tilt = r.nextDouble() * 0.15,
                blur = 3 + r.nextInt(3), noise = 4 + r.nextDouble() * 4,
                gains = doubleArrayOf(0.8 + r.nextDouble() * 0.4, 0.8 + r.nextDouble() * 0.4, 0.8 + r.nextDouble() * 0.4),
                seed = t.toLong(),
            )
            val photo = app.grabdrop.core.testutil.CameraSim.photograph(screen, shot)
            val keysRead = LightDecoder().decode(photo).records.mapNotNull { BeamKeyLight.offered(it) }
            if (keysRead.isNotEmpty() && keysRead.all { it.contentEquals(keys.public) }) read++
        }
        assertEquals(8, read, "the key read in every shot")
    }

    @Test
    fun theKeyChimesStartAtOnceRepeatAndStop() {
        val w = BeamWatch(keyEveryMs = 10_000)
        val keys = BeamKeys()
        assertTrue(w.keyChimes(needsKey = false, keys, 0).isEmpty(), "not sealed, or the key came")
        assertEquals(9, w.keyChimes(true, keys, 100).size, "at once")
        assertTrue(w.keyChimes(true, keys, 5_000).isEmpty(), "not again so soon")
        assertEquals(9, w.keyChimes(true, keys, 10_100).size, "again after 10 s")
        var rounds = 2
        var t = 10_100L
        while (t < 200_000) {
            t += 10_000
            if (w.keyChimes(true, keys, t).isNotEmpty()) rounds++
        }
        assertEquals(BeamWatch.MAX_KEY_ROUNDS, rounds, "at most ${BeamWatch.MAX_KEY_ROUNDS} rounds")
    }
}
