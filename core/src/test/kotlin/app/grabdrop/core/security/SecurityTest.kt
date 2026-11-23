package app.grabdrop.core.security

import app.grabdrop.core.testutil.TestIdentities
import app.grabdrop.core.util.Hex
import app.grabdrop.core.util.Sha256
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Random
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SasTest {
    private fun randomBytes(r: Random) = ByteArray(32).also { r.nextBytes(it) }

    /** The formula used before nonces were added: the two keys alone, in sorted order. */
    private fun keysOnlyCode(a: ByteArray, b: ByteArray): String {
        val (first, second) = if (Hex.encode(a) <= Hex.encode(b)) a to b else b to a
        val h = Sha256.of("GrabDrop/SAS/v1".toByteArray() + byteArrayOf(0) + first + second)
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (h[i].toLong() and 0xff)
        return java.lang.Long.remainderUnsigned(v, 1_000_000L).toString().padStart(6, '0')
    }

    @Test
    fun bothPhonesComputeTheSameCode() {
        val r = Random(1)
        repeat(200) {
            val initiator = randomBytes(r)
            val responder = randomBytes(r)
            val ni = randomBytes(r)
            val nr = randomBytes(r)
            // Each side passes the keys and nonces in initiator-then-responder order.
            assertEquals(Sas.code(initiator, responder, ni, nr), Sas.code(initiator.copyOf(), responder.copyOf(), ni.copyOf(), nr.copyOf()))
            assertTrue(Sas.verify(Sas.commitment(initiator, responder, ni), initiator, responder, ni))
        }
    }

    @Test
    fun alwaysSixDigitsAndEvenlySpread() {
        val r = Random(2)
        val firstDigit = IntArray(10)
        repeat(5_000) {
            val c = Sas.code(randomBytes(r), randomBytes(r), randomBytes(r), randomBytes(r))
            assertTrue(c.length == 6 && c.all { it.isDigit() }, c)
            firstDigit[c[0] - '0']++
        }
        assertTrue(firstDigit.all { it in 400..600 }, firstDigit.joinToString())
    }

    @Test
    fun everyInputChangesTheCodeAndTheCommitment() {
        val r = Random(3)
        val i = randomBytes(r); val p = randomBytes(r); val ni = randomBytes(r); val nr = randomBytes(r)
        val code = Sas.code(i, p, ni, nr)
        val changed = listOf(Sas.code(randomBytes(r), p, ni, nr), Sas.code(i, randomBytes(r), ni, nr), Sas.code(i, p, randomBytes(r), nr), Sas.code(i, p, ni, randomBytes(r)))
        assertTrue(changed.none { it == code }, "$code vs $changed")
        assertNotEquals(Sas.code(i, p, ni, nr), Sas.code(p, i, ni, nr), "roles are not interchangeable")
        val c = Sas.commitment(i, p, ni)
        assertTrue(!Sas.verify(c, i, p, randomBytes(r)), "a different nonce fails the check")
        assertTrue(!Sas.verify(c, randomBytes(r), p, ni), "a different initiator key fails the check")
        assertTrue(!Sas.verify(c, i, randomBytes(r), ni), "a different responder key fails the check")
        assertTrue(!Sas.verify(c.copyOf(31), i, p, ni), "a truncated commitment fails the check")
    }

    /**
     * The attack the nonces stop. Every device's key is public, so an attacker who knows both
     * keys can make up keys until the two codes it would cause collide (about 2,000 tries).
     * With the keys-only formula that works; with nonces exchanged commit-then-reveal the same
     * precomputed keys give two unrelated codes.
     */
    @Test
    fun precomputedCollidingKeysNoLongerProduceMatchingCodes() {
        val r = Random(4)
        val alice = randomBytes(r)
        val bob = randomBytes(r)
        // Attacker: a fake key for each side, searched until the keys-only codes collide.
        val towardsAlice = HashMap<String, ByteArray>()
        var forged: Pair<ByteArray, ByteArray>? = null
        var tries = 0
        while (forged == null && tries < 100_000) {
            tries++
            val m1 = randomBytes(r)
            towardsAlice[keysOnlyCode(alice, m1)] = m1
            val m2 = randomBytes(r)
            towardsAlice[keysOnlyCode(m2, bob)]?.let { forged = it to m2 }
        }
        val (m1, m2) = forged ?: error("no collision found")
        assertTrue(tries < 20_000, "the birthday search needed $tries tries")
        assertEquals(keysOnlyCode(alice, m1), keysOnlyCode(m2, bob), "keys alone: both people would see the same code")

        // With nonces: Alice (initiator) talks to the attacker as m1, the attacker talks to Bob as m2.
        // The attacker must choose its nonces before learning Alice's and Bob's.
        val attackerNonceToBob = randomBytes(r)   // committed to Bob before Bob's nonce exists
        val attackerNonceToAlice = randomBytes(r) // sent to Alice before Alice reveals hers
        var matches = 0
        repeat(2_000) {
            val aliceNonce = randomBytes(r)
            val bobNonce = randomBytes(r)
            val aliceSees = Sas.code(alice, m1, aliceNonce, attackerNonceToAlice)
            val bobSees = Sas.code(m2, bob, attackerNonceToBob, bobNonce)
            if (aliceSees == bobSees) matches++
        }
        assertTrue(matches <= 1, "codes matched $matches times in 2,000 attempts")
    }

    @Test
    fun knownAnswer() {
        val i = ByteArray(32) { it.toByte() }
        val p = ByteArray(32) { (255 - it).toByte() }
        val ni = ByteArray(32) { (it * 7).toByte() }
        val nr = ByteArray(32) { (it * 13).toByte() }
        val h = Sha256.of("GrabDrop/SAS/v1".toByteArray() + byteArrayOf(0) + i + p + ni + nr)
        var v = 0L
        for (k in 0 until 8) v = (v shl 8) or (h[k].toLong() and 0xff)
        assertEquals(java.lang.Long.remainderUnsigned(v, 1_000_000L).toString().padStart(6, '0'), Sas.code(i, p, ni, nr))
        assertContentEquals(Sha256.of("GrabDrop/SAS-commit/v1".toByteArray() + byteArrayOf(0) + i + p + ni), Sas.commitment(i, p, ni))
    }

    @Test
    fun nonceIsFreshAndFullLength() {
        val rnd = java.security.SecureRandom()
        val a = Sas.newNonce(rnd)
        val b = Sas.newNonce(rnd)
        assertEquals(Sas.NONCE_BYTES, a.size)
        assertTrue(!a.contentEquals(b))
    }

    @Test
    fun displayFormat() {
        assertEquals("482 913", Sas.display("482913"))
        assertEquals("12", Sas.display("12"))
    }

    @Test
    fun rejectsWrongLengthInput() {
        val ok = ByteArray(32)
        assertFailsWith<IllegalArgumentException> { Sas.code(ByteArray(31), ok, ok, ok) }
        assertFailsWith<IllegalArgumentException> { Sas.code(ok, ok, ok, ByteArray(16)) }
        assertFailsWith<IllegalArgumentException> { Sas.commitment(ok, ok, ByteArray(33)) }
    }
}

class IdentityTest {
    @Test
    fun deviceIdIsThePrefixOfTheKeyHash() {
        val id = TestIdentities.ec("a")
        val hash = Sha256.of(id.certificate.publicKey.encoded)
        assertContentEquals(hash, id.spkiSha256)
        assertEquals(Hex.encode(hash).substring(0, 16), id.deviceId)
        assertTrue(Hex.isLowerHex(id.deviceId, 16))
        assertEquals("ab12 cd34", Fingerprints.grouped(Hex.decode("ab12cd34")))
        assertFailsWith<IllegalArgumentException> { Fingerprints.deviceIdOf(ByteArray(8)) }
    }

    @Test
    fun keyAndCertificateMustMatch() {
        val ec = TestIdentities.ecKeyPair()
        val rsa = TestIdentities.rsaKeyPair(2048)
        val rsaCert = TestIdentities.selfSign(rsa, "SHA256withRSA", "rsa")
        assertFailsWith<IllegalArgumentException> { NodeIdentity(ec.private, rsaCert) }
    }

    @Test
    fun keyManagerOffersItsKeyOnlyForMatchingTypes() {
        val id = TestIdentities.ec("km")
        val km = id.keyManager
        assertEquals("grabdrop", km.chooseServerAlias("EC", null, null))
        assertEquals("grabdrop", km.chooseServerAlias("ec", null, null))
        assertNull(km.chooseServerAlias("RSA", null, null))
        assertNull(km.chooseServerAlias(null, null, null))
        assertEquals("grabdrop", km.chooseClientAlias(arrayOf("RSA", "EC"), null, null))
        assertNull(km.chooseClientAlias(arrayOf("RSA"), null, null))
        assertEquals(id.privateKey, km.getPrivateKey("grabdrop"))
        assertNull(km.getPrivateKey("other"))
        assertEquals(id.certificate, km.getCertificateChain("grabdrop")!!.single())
        assertNull(km.getCertificateChain("other"))
        assertEquals(listOf("grabdrop"), km.getServerAliases("EC", null)!!.toList())
        assertNull(km.getClientAliases("RSA", null))
    }
}

class TlsTest {
    private val trust = PeerTrustManager()

    @Test
    fun trustManagerAcceptsOneProperDeviceCertificate() {
        val id = TestIdentities.ec("ok")
        trust.checkServerTrusted(arrayOf(id.certificate), "ECDHE_ECDSA")
        trust.checkClientTrusted(arrayOf(id.certificate), "EC")
        val rsa = TestIdentities.rsaKeyPair(2048)
        trust.checkServerTrusted(arrayOf(TestIdentities.selfSign(rsa, "SHA256withRSA", "rsa")), "RSA")
        assertEquals(0, trust.acceptedIssuers.size)
    }

    @Test
    fun trustManagerRejectsBadChains() {
        val a = TestIdentities.ec("a").certificate
        val b = TestIdentities.ec("b").certificate
        assertFailsWith<CertificateException> { trust.checkServerTrusted(arrayOf(a, b), "EC") }
        assertFailsWith<CertificateException> { trust.checkServerTrusted(arrayOf(), "EC") }
        assertFailsWith<CertificateException> { trust.checkServerTrusted(null, "EC") }
        val weak = TestIdentities.rsaKeyPair(1024)
        assertFailsWith<CertificateException> { trust.checkClientTrusted(arrayOf(TestIdentities.selfSign(weak, "SHA256withRSA", "weak")), "RSA") }
    }

    @Test
    fun mutualHandshakeExposesBothCertificates() {
        val serverId = TestIdentities.ec("server")
        val clientId = TestIdentities.ec("client")
        val server = Tls.context(serverId).serverSocketFactory.createServerSocket(0, 5, InetAddress.getLoopbackAddress()) as SSLServerSocket
        Tls.configure(server)
        val seenByServer = CompletableFuture<X509Certificate>()
        val t = thread {
            try {
                (server.accept() as SSLSocket).use { s ->
                    s.startHandshake()
                    seenByServer.complete(Tls.peerCertificate(s))
                    s.outputStream.write(42)
                    s.outputStream.flush()
                    s.inputStream.read()
                }
            } catch (e: Exception) {
                seenByServer.completeExceptionally(e)
            }
        }
        val client = Tls.context(clientId).socketFactory.createSocket() as SSLSocket
        client.use {
            Tls.configure(it, serverMode = false)
            it.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort), 2_000)
            it.startHandshake()
            assertEquals(serverId.certificate, Tls.peerCertificate(it))
            assertTrue(it.session.protocol == "TLSv1.3" || it.session.protocol == "TLSv1.2")
            assertEquals(42, it.inputStream.read())
            it.outputStream.write(1)
            it.outputStream.flush()
        }
        assertEquals(clientId.certificate, seenByServer.get(5, TimeUnit.SECONDS))
        t.join()
        server.close()
    }

    @Test
    fun serverRequiresAClientCertificate() {
        val serverId = TestIdentities.ec("server")
        val server = Tls.context(serverId).serverSocketFactory.createServerSocket(0, 5, InetAddress.getLoopbackAddress()) as SSLServerSocket
        Tls.configure(server)
        val serverFailed = CompletableFuture<Throwable?>()
        val t = thread {
            try {
                (server.accept() as SSLSocket).use {
                    it.soTimeout = 3_000
                    it.startHandshake()
                    it.inputStream.read()
                    serverFailed.complete(null)
                }
            } catch (e: Exception) {
                serverFailed.complete(e)
            }
        }
        // A client with no key manager has no certificate to offer.
        val ctx = javax.net.ssl.SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(PeerTrustManager()), null)
        val client = ctx.socketFactory.createSocket() as SSLSocket
        try {
            client.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort), 2_000)
            client.soTimeout = 3_000
            client.startHandshake()
            client.outputStream.write(1)
            client.outputStream.flush()
            client.inputStream.read()
        } catch (e: Exception) {
            // Expected on the client side too.
        } finally {
            client.close()
        }
        val err = serverFailed.get(5, TimeUnit.SECONDS)
        assertTrue(err is SSLHandshakeException || err is SSLException, "server must refuse a client without a certificate, got $err")
        t.join()
        server.close()
    }
}
