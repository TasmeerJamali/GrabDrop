package app.grabdrop.core.protocol

import app.grabdrop.core.gesture.HandLook
import app.grabdrop.core.gesture.HandPrint
import app.grabdrop.core.testutil.SyntheticHand
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class MessagesTest {
    private val id = "0123456789abcdef"
    private val offerId = "6b3a1f2e-0d4c-4b8e-9f00-1234567890ab"
    private val sha = "a".repeat(64)

    @Test
    fun everyMessageRoundTrips() {
        val thumb = ByteArray(1000) { it.toByte() }
        val messages = listOf(
            Msg.Hello(1, id, "Pixel 8 – Ana", "1.0.0", Purpose.OFFER, 53318),
            Msg.Hello(1, id, "", "", Purpose.PROBE, 0),
            Msg.Error("version", "unsupported"),
            Msg.PairDecision(true),
            Msg.PairDecision(false),
            Msg.PairCommit(ByteArray(32) { (it * 3).toByte() }),
            Msg.PairNonce(ByteArray(32) { (255 - it).toByte() }),
            Msg.PairReveal(ByteArray(32)),
            Msg.Offer(offerId, 3, 12_345, listOf("image", "pdf"), "3 files", thumb, 20_000),
            Msg.Offer(offerId, 1, -1, emptyList(), "", null, 1_000),
            Msg.OfferAck(true, null),
            Msg.OfferAck(false, Reasons.NOT_PAIRED),
            Msg.Claim(offerId, emptyList()),
            Msg.Claim(offerId, listOf(0, 4, 1999)),
            Msg.Granted(offerId, 3, 99),
            Msg.Denied(offerId, Reasons.CLAIMED, "Ana's phone"),
            Msg.Denied(offerId, Reasons.EXPIRED, null),
            Msg.Withdrawn(offerId, Reasons.EXPIRED, null),
            Msg.FileStart(ItemMeta(0, "résumé 📄.pdf", "application/pdf", 1234, false)),
            Msg.FileStart(ItemMeta(1999, "", "", -1, true)),
            Msg.FileEnd(5, 0, sha),
            Msg.FileAbort(2, Reasons.SOURCE_ERROR),
            Msg.FileResult(2, true, null),
            Msg.FileResult(3, false, Reasons.CHECKSUM),
            Msg.Done(offerId),
            Msg.DoneAck(listOf(0, 1, 2)),
            Msg.Cancel(Reasons.USER),
        )
        for (m in messages) {
            val decoded = Msg.decode(m.encode())
            assertEquals(m, decoded, "round trip of ${m.type}")
            assertEquals(m.type, decoded.type)
        }
        val offers = messages.filterIsInstance<Msg.Offer>().map { Msg.decode(it.encode()) as Msg.Offer }
        assertContentEquals(thumb, offers[0].thumbnail)
        assertNull(offers[1].thumbnail)
    }

    @Test
    fun offerEqualityComparesThumbnailContents() {
        val a = Msg.Offer(offerId, 1, 1, emptyList(), "x", byteArrayOf(1, 2), 5_000)
        val b = Msg.Offer(offerId, 1, 1, emptyList(), "x", byteArrayOf(1, 2), 5_000)
        val c = Msg.Offer(offerId, 1, 1, emptyList(), "x", byteArrayOf(1, 3), 5_000)
        val d = Msg.Offer(offerId, 1, 1, emptyList(), "x", null, 5_000)
        assertEquals(a, b)
        assertNotEquals(a, c)
        assertNotEquals(a, d)
        assertNotEquals<Msg>(d, Msg.Done(offerId))
    }

    @Test
    fun pairingValuesMustBeExactly32BytesOfLowercaseHex() {
        val good = "ab".repeat(32)
        Msg.decode("{\"t\":\"pair_commit\",\"c\":\"$good\"}")
        for (bad in listOf("ab".repeat(31), "ab".repeat(33), "AB".repeat(32), "zz".repeat(32), "", "ab".repeat(31) + "a ")) {
            rejects("{\"t\":\"pair_commit\",\"c\":\"$bad\"}")
            rejects("{\"t\":\"pair_nonce\",\"n\":\"$bad\"}")
            rejects("{\"t\":\"pair_reveal\",\"n\":\"$bad\"}")
        }
        rejects("{\"t\":\"pair_nonce\",\"n\":32}")
        rejects("{\"t\":\"pair_reveal\"}")
        assertFailsWith<IllegalArgumentException> { Msg.PairNonce(ByteArray(31)) }
    }

    private fun rejects(json: String) {
        assertFailsWith<ProtocolException>(json) { Msg.decode(json) }
    }

    @Test
    fun rejectsMalformedAndUnknownMessages() {
        rejects("not json")
        rejects("[]")
        rejects("{}")
        rejects("""{"t":"nope"}""")
        rejects("""{"t":5}""")
        rejects("""{"t":"hello","t":"offer"}""")
    }

    @Test
    fun validatesHello() {
        val good = """{"t":"hello","v":1,"id":"$id","name":"n","app":"1","purpose":"offer","port":1}"""
        assertIs<Msg.Hello>(Msg.decode(good))
        rejects(good.replace(id, "0123456789ABCDEF"))
        rejects(good.replace(id, "0123"))
        rejects(good.replace("\"offer\"", "\"steal\""))
        rejects(good.replace("\"port\":1", "\"port\":70000"))
        rejects(good.replace("\"port\":1", "\"port\":-1"))
        rejects(good.replace("\"name\":\"n\"", "\"name\":\"${"x".repeat(65)}\""))
        rejects(good.replace("\"v\":1", "\"v\":\"1\""))
        rejects(good.replace(",\"port\":1", ""))
    }

    @Test
    fun validatesOffer() {
        fun offer(count: Int = 1, bytes: Long = 1, ttl: Long = 5000, kinds: String = "[\"image\"]", thumb: String? = null, id: String = offerId, label: String = "x"): String {
            val t = if (thumb != null) ",\"thumb\":\"$thumb\"" else ""
            return """{"t":"offer","offer":"$id","count":$count,"bytes":$bytes,"kinds":$kinds,"label":"$label","ttl":$ttl$t}"""
        }
        assertIs<Msg.Offer>(Msg.decode(offer()))
        rejects(offer(count = 0))
        rejects(offer(count = Protocol.MAX_ITEMS + 1))
        rejects(offer(bytes = -2))
        rejects(offer(ttl = 999))
        rejects(offer(ttl = Protocol.MAX_TTL_MS + 1))
        rejects(offer(kinds = "[\"\"]"))
        rejects(offer(kinds = "[1]"))
        rejects(offer(kinds = (1..17).joinToString(",", "[", "]") { "\"k$it\"" }))
        rejects(offer(thumb = "!!notbase64!!"))
        rejects(offer(thumb = ""))
        rejects(offer(thumb = "A".repeat(50_000)))
        rejects(offer(id = "has space"))
        rejects(offer(id = "../../x"))
        rejects(offer(id = ""))
        rejects(offer(id = "a".repeat(65)))
        rejects(offer(label = "x".repeat(Protocol.MAX_LABEL_CHARS + 1)))
    }

    @Test
    fun validatesTransferMessages() {
        rejects("""{"t":"file","i":-1,"name":"a","mime":"b","size":1,"text":false}""")
        rejects("""{"t":"file","i":${Protocol.MAX_ITEMS},"name":"a","mime":"b","size":1,"text":false}""")
        rejects("""{"t":"file","i":0,"name":"${"n".repeat(Protocol.MAX_NAME_CHARS + 1)}","mime":"b","size":1,"text":false}""")
        rejects("""{"t":"file","i":0,"name":"a","mime":"b","size":-5,"text":false}""")
        rejects("""{"t":"file","i":0,"name":"a","mime":"b","size":1}""")
        rejects("""{"t":"file_end","i":0,"size":-1,"sha256":"$sha"}""")
        rejects("""{"t":"file_end","i":0,"size":1,"sha256":"${"A".repeat(64)}"}""")
        rejects("""{"t":"file_end","i":0,"size":1,"sha256":"abc"}""")
        rejects("""{"t":"claim","offer":"$offerId","have":[-1]}""")
        rejects("""{"t":"claim","offer":"$offerId","have":"0,1"}""")
        rejects("""{"t":"denied","offer":"$offerId","reason":""}""")
        rejects("""{"t":"cancel","reason":"${"r".repeat(65)}"}""")
        rejects("""{"t":"granted","offer":"$offerId","count":0,"bytes":0}""")
        rejects("""{"t":"done_ack","ok":[0,99999]}""")
    }

    @Test
    fun purposeParsing() {
        for (p in Purpose.values()) assertEquals(p, Purpose.fromWire(p.wire))
        assertFailsWith<ProtocolException> { Purpose.fromWire("OFFER") }
    }

    @Test
    fun handPrintsAndCatchEvidenceTravelAndOlderMessagesStillDecode() {
        val hand = HandPrint.decode(HandPrint.of(SyntheticHand.observe(SyntheticHand.open(), distanceMm = 4000.0))!!.encode())!!
        val offer = Msg.Offer(offerId, 1, 1, emptyList(), "x", null, 5_000, hand)
        assertEquals(offer, Msg.decode(offer.encode()))
        assertEquals(hand, (Msg.decode(offer.encode()) as Msg.Offer).hand)
        assertNotEquals(offer, Msg.Offer(offerId, 1, 1, emptyList(), "x", null, 5_000))
        val claim = Msg.Claim(offerId, emptyList(), hand, 437)
        assertEquals(claim, Msg.decode(claim.encode()))
        // An older app's messages have neither field.
        val old = Msg.decode("""{"t":"offer","offer":"$offerId","count":1,"bytes":1,"kinds":[],"label":"x","ttl":5000}""") as Msg.Offer
        assertNull(old.hand)
        val oldClaim = Msg.decode("""{"t":"claim","offer":"$offerId","have":[]}""") as Msg.Claim
        assertNull(oldClaim.hand)
        assertNull(oldClaim.reach)
        // Advisory values that make no sense count as missing...
        for (bad in listOf("\"\"", "\"!!\"", "\"${"A".repeat(200)}\"", "\"AAAA\"")) {
            assertNull((Msg.decode("""{"t":"claim","offer":"$offerId","have":[],"hand":$bad}""") as Msg.Claim).hand, bad)
            assertNull((Msg.decode("""{"t":"offer","offer":"$offerId","count":1,"bytes":1,"kinds":[],"label":"x","ttl":5000,"hand":$bad}""") as Msg.Offer).hand, bad)
        }
        for (r in listOf(-1, 1001, 99999)) assertNull((Msg.decode("""{"t":"claim","offer":"$offerId","have":[],"reach":$r}""") as Msg.Claim).reach, "$r")
        assertEquals(0, (Msg.decode("""{"t":"claim","offer":"$offerId","have":[],"reach":0}""") as Msg.Claim).reach)
        assertEquals(1000, (Msg.decode("""{"t":"claim","offer":"$offerId","have":[],"reach":1000}""") as Msg.Claim).reach)
        // ...and so do values of another type (a newer app's format): the offer or claim itself still counts.
        for (odd in listOf("\"near\"", "0.5", "[]", "{}", "true", "null")) {
            val c = Msg.decode("""{"t":"claim","offer":"$offerId","have":[],"reach":$odd,"hand":$odd}""") as Msg.Claim
            assertNull(c.reach, odd)
            assertNull(c.hand, odd)
            assertNull((Msg.decode("""{"t":"offer","offer":"$offerId","count":1,"bytes":1,"kinds":[],"label":"x","ttl":5000,"hand":$odd}""") as Msg.Offer).hand, odd)
        }
        // The fields that matter are as strict as ever.
        rejects("""{"t":"claim","offer":"$offerId","have":"all","hand":"AAAA"}""")
    }

    @Test
    fun aLookTravelsBesideThePrintAndIsAdvisoryToo() {
        val look = HandLook.decode(java.util.Base64.getEncoder().withoutPadding().encodeToString(byteArrayOf(0, 100, -1, -50, 1, 0)))!!
        val offer = Msg.Offer(offerId, 1, 1, emptyList(), "x", null, 5_000, look = look)
        assertEquals(offer, Msg.decode(offer.encode()))
        assertNotEquals(offer, Msg.Offer(offerId, 1, 1, emptyList(), "x", null, 5_000))
        val claim = Msg.Claim(offerId, emptyList(), null, 300, look)
        assertEquals(claim, Msg.decode(claim.encode()))
        for (odd in listOf("5", "[]", "\"nope\"", "\"AAAAAAAAAAAAAAAAAAAA\"")) {
            assertNull((Msg.decode("""{"t":"claim","offer":"$offerId","have":[],"look":$odd}""") as Msg.Claim).look, odd)
        }
    }
}
