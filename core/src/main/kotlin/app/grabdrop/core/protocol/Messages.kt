package app.grabdrop.core.protocol

import app.grabdrop.core.gesture.HandLook
import app.grabdrop.core.gesture.HandPrint
import app.grabdrop.core.json.Json
import app.grabdrop.core.json.JsonException
import app.grabdrop.core.json.JsonObject
import app.grabdrop.core.util.Hex
import java.util.Base64

object Protocol {
    const val VERSION = 1
    const val MAX_ITEMS = 2000
    const val MAX_NAME_CHARS = 1024
    const val MAX_MIME_CHARS = 255
    const val MAX_LABEL_CHARS = 256
    const val MAX_DEVICE_NAME_CHARS = 64
    const val MAX_REASON_CHARS = 64
    const val MAX_APP_VERSION_CHARS = 32
    const val MAX_THUMBNAIL_BYTES = 32 * 1024
    const val MAX_KINDS = 16
    const val MAX_KIND_CHARS = 32
    const val MIN_TTL_MS = 1_000L
    const val MAX_TTL_MS = 120_000L
    const val MAX_OFFER_ID_CHARS = 64
}

/** Machine-readable reason codes carried by denial, withdrawal, cancel and error messages. */
object Reasons {
    const val EXPIRED = "expired"
    const val CLAIMED = "claimed"
    const val CANCELLED = "cancelled"
    const val REPLACED = "replaced"
    const val COMPLETED = "completed"
    const val RECEIVING_OFF = "receiving_off"
    const val NOT_PAIRED = "not_paired"
    const val BUSY = "busy"
    const val STORAGE_FULL = "storage_full"
    const val IGNORED = "ignored"
    const val USER = "user"
    const val CHECKSUM = "checksum"
    const val SIZE_MISMATCH = "size_mismatch"
    const val SOURCE_ERROR = "source_error"
    const val WRITE_FAILED = "write_failed"
    const val TIMEOUT = "timeout"
    const val VERSION = "version"
    const val IDENTITY = "identity"
    const val UNKNOWN_OFFER = "unknown_offer"
    const val PROTOCOL = "protocol"
    const val CONNECTION_LOST = "connection_lost"
    const val SOME_FAILED = "some_failed"
}

enum class Purpose(val wire: String) {
    OFFER("offer"),
    CLAIM("claim"),
    PAIR("pair"),
    PROBE("probe");

    companion object {
        fun fromWire(s: String): Purpose = values().firstOrNull { it.wire == s }
            ?: throw ProtocolException("unknown purpose '$s'")
    }
}

/** Metadata announced at the start of each item in a transfer. */
data class ItemMeta(
    val index: Int,
    val name: String,
    val mime: String,
    /** Declared size in bytes, or -1 when the sender cannot know it in advance. */
    val size: Long,
    /** A text snippet or link rather than a file. */
    val isText: Boolean,
)

/** One protocol control message. Each encodes to a JSON object with a "t" type field. */
sealed class Msg {
    abstract val type: String
    protected abstract fun fields(map: MutableMap<String, Any?>)

    fun encode(): String {
        val map = LinkedHashMap<String, Any?>()
        map["t"] = type
        fields(map)
        return Json.stringify(map)
    }

    data class Hello(
        val protocol: Int,
        val deviceId: String,
        val name: String,
        val appVersion: String,
        val purpose: Purpose,
        /** The port this device's own server listens on, so the peer can connect back. */
        val serverPort: Int,
    ) : Msg() {
        override val type get() = "hello"
        override fun fields(map: MutableMap<String, Any?>) {
            map["v"] = protocol; map["id"] = deviceId; map["name"] = name
            map["app"] = appVersion; map["purpose"] = purpose.wire; map["port"] = serverPort
        }
    }

    data class Error(val code: String, val message: String) : Msg() {
        override val type get() = "error"
        override fun fields(map: MutableMap<String, Any?>) {
            map["code"] = code; map["msg"] = message
        }
    }

    /** Pairing step 1, initiator to responder: a hash committing to the initiator's nonce (see Sas). */
    class PairCommit(val commitment: ByteArray) : Msg() {
        init {
            require(commitment.size == 32) { "commitment must be 32 bytes" }
        }

        override val type get() = "pair_commit"
        override fun fields(map: MutableMap<String, Any?>) {
            map["c"] = Hex.encode(commitment)
        }

        override fun equals(other: Any?) = other is PairCommit && other.commitment.contentEquals(commitment)
        override fun hashCode() = commitment.contentHashCode()
        override fun toString() = "PairCommit(${Hex.encode(commitment)})"
    }

    /** Pairing step 2, responder to initiator: the responder's nonce, sent before it sees the initiator's. */
    class PairNonce(val nonce: ByteArray) : Msg() {
        init {
            require(nonce.size == 32) { "nonce must be 32 bytes" }
        }

        override val type get() = "pair_nonce"
        override fun fields(map: MutableMap<String, Any?>) {
            map["n"] = Hex.encode(nonce)
        }

        override fun equals(other: Any?) = other is PairNonce && other.nonce.contentEquals(nonce)
        override fun hashCode() = nonce.contentHashCode()
        override fun toString() = "PairNonce(${Hex.encode(nonce)})"
    }

    /** Pairing step 3, initiator to responder: the nonce committed to in step 1. */
    class PairReveal(val nonce: ByteArray) : Msg() {
        init {
            require(nonce.size == 32) { "nonce must be 32 bytes" }
        }

        override val type get() = "pair_reveal"
        override fun fields(map: MutableMap<String, Any?>) {
            map["n"] = Hex.encode(nonce)
        }

        override fun equals(other: Any?) = other is PairReveal && other.nonce.contentEquals(nonce)
        override fun hashCode() = nonce.contentHashCode()
        override fun toString() = "PairReveal(${Hex.encode(nonce)})"
    }

    data class PairDecision(val accept: Boolean) : Msg() {
        override val type get() = "pair"
        override fun fields(map: MutableMap<String, Any?>) {
            map["accept"] = accept
        }
    }

    class Offer(
        val offerId: String,
        val itemCount: Int,
        /** Sum of item sizes, or -1 when any size is unknown. */
        val totalBytes: Long,
        val kinds: List<String>,
        val label: String,
        val thumbnail: ByteArray?,
        val ttlMs: Long,
        /** The print of the hand that grabbed, when the camera measured it (optional; older apps omit it). */
        val hand: HandPrint? = null,
        /** How the grabbing hand looked past the wrist against its palm (optional, see HandLook). */
        val look: HandLook? = null,
    ) : Msg() {
        override val type get() = "offer"
        override fun fields(map: MutableMap<String, Any?>) {
            map["offer"] = offerId; map["count"] = itemCount; map["bytes"] = totalBytes
            map["kinds"] = kinds; map["label"] = label; map["ttl"] = ttlMs
            if (thumbnail != null) map["thumb"] = Base64.getEncoder().encodeToString(thumbnail)
            if (hand != null) map["hand"] = hand.encode()
            if (look != null) map["look"] = look.encode()
        }

        override fun equals(other: Any?): Boolean {
            if (other !is Offer) return false
            if (offerId != other.offerId || itemCount != other.itemCount || totalBytes != other.totalBytes) return false
            if (kinds != other.kinds || label != other.label || ttlMs != other.ttlMs || hand != other.hand || look != other.look) return false
            val a = thumbnail
            val b = other.thumbnail
            return if (a == null || b == null) a == null && b == null else a.contentEquals(b)
        }

        override fun hashCode(): Int = offerId.hashCode()
        override fun toString(): String = "Offer($offerId, $itemCount items, $totalBytes bytes, '$label')"
    }

    data class OfferAck(val accepted: Boolean, val reason: String?) : Msg() {
        override val type get() = "offer_ack"
        override fun fields(map: MutableMap<String, Any?>) {
            map["ok"] = accepted
            if (reason != null) map["reason"] = reason
        }
    }

    /**
     * [have] lists items the claimant already holds from an earlier interrupted attempt. [hand] and
     * [reach] (thousandths of the frame) are what the catching phone saw of the hand that opened over
     * it, for when several phones catch at once (see CatchRanking); both optional.
     */
    data class Claim(val offerId: String, val have: List<Int>, val hand: HandPrint? = null, val reach: Int? = null, val look: HandLook? = null) : Msg() {
        override val type get() = "claim"
        override fun fields(map: MutableMap<String, Any?>) {
            map["offer"] = offerId; map["have"] = have
            if (hand != null) map["hand"] = hand.encode()
            if (reach != null) map["reach"] = reach
            if (look != null) map["look"] = look.encode()
        }
    }

    data class Granted(val offerId: String, val itemCount: Int, val totalBytes: Long) : Msg() {
        override val type get() = "granted"
        override fun fields(map: MutableMap<String, Any?>) {
            map["offer"] = offerId; map["count"] = itemCount; map["bytes"] = totalBytes
        }
    }

    data class Denied(val offerId: String, val reason: String, val by: String?) : Msg() {
        override val type get() = "denied"
        override fun fields(map: MutableMap<String, Any?>) {
            map["offer"] = offerId; map["reason"] = reason
            if (by != null) map["by"] = by
        }
    }

    data class Withdrawn(val offerId: String, val reason: String, val by: String?) : Msg() {
        override val type get() = "withdrawn"
        override fun fields(map: MutableMap<String, Any?>) {
            map["offer"] = offerId; map["reason"] = reason
            if (by != null) map["by"] = by
        }
    }

    data class FileStart(val meta: ItemMeta) : Msg() {
        override val type get() = "file"
        override fun fields(map: MutableMap<String, Any?>) {
            map["i"] = meta.index; map["name"] = meta.name; map["mime"] = meta.mime
            map["size"] = meta.size; map["text"] = meta.isText
        }
    }

    data class FileEnd(val index: Int, val size: Long, val sha256: String) : Msg() {
        override val type get() = "file_end"
        override fun fields(map: MutableMap<String, Any?>) {
            map["i"] = index; map["size"] = size; map["sha256"] = sha256
        }
    }

    data class FileAbort(val index: Int, val reason: String) : Msg() {
        override val type get() = "file_abort"
        override fun fields(map: MutableMap<String, Any?>) {
            map["i"] = index; map["reason"] = reason
        }
    }

    data class FileResult(val index: Int, val ok: Boolean, val reason: String?) : Msg() {
        override val type get() = "file_result"
        override fun fields(map: MutableMap<String, Any?>) {
            map["i"] = index; map["ok"] = ok
            if (reason != null) map["reason"] = reason
        }
    }

    data class Done(val offerId: String) : Msg() {
        override val type get() = "done"
        override fun fields(map: MutableMap<String, Any?>) {
            map["offer"] = offerId
        }
    }

    data class DoneAck(val received: List<Int>) : Msg() {
        override val type get() = "done_ack"
        override fun fields(map: MutableMap<String, Any?>) {
            map["ok"] = received
        }
    }

    data class Cancel(val reason: String) : Msg() {
        override val type get() = "cancel"
        override fun fields(map: MutableMap<String, Any?>) {
            map["reason"] = reason
        }
    }

    companion object {
        @Throws(ProtocolException::class)
        fun decode(text: String): Msg {
            val o = try {
                Json.parseObject(text)
            } catch (e: JsonException) {
                throw ProtocolException("malformed control message: ${e.message}")
            }
            return try {
                decodeObject(o)
            } catch (e: JsonException) {
                throw ProtocolException("invalid control message: ${e.message}")
            }
        }

        private fun decodeObject(o: JsonObject): Msg = when (val t = o.string("t")) {
            "hello" -> Hello(
                protocol = o.int("v"),
                deviceId = o.deviceId("id"),
                name = o.bounded("name", Protocol.MAX_DEVICE_NAME_CHARS, allowEmpty = true),
                appVersion = o.bounded("app", Protocol.MAX_APP_VERSION_CHARS, allowEmpty = true),
                purpose = Purpose.fromWire(o.string("purpose")),
                serverPort = o.int("port").also { if (it !in 0..65535) bad("port") },
            )
            "error" -> Error(o.bounded("code", Protocol.MAX_REASON_CHARS), o.bounded("msg", 512, allowEmpty = true))
            "pair" -> PairDecision(o.bool("accept"))
            "pair_commit" -> PairCommit(o.bytes32("c"))
            "pair_nonce" -> PairNonce(o.bytes32("n"))
            "pair_reveal" -> PairReveal(o.bytes32("n"))
            "offer" -> Offer(
                offerId = o.offerId("offer"),
                itemCount = o.int("count").also { if (it !in 1..Protocol.MAX_ITEMS) bad("count") },
                totalBytes = o.size("bytes"),
                kinds = o.stringList("kinds").also { list ->
                    if (list.size > Protocol.MAX_KINDS) bad("kinds")
                    if (list.any { it.isEmpty() || it.length > Protocol.MAX_KIND_CHARS }) bad("kinds")
                },
                label = o.bounded("label", Protocol.MAX_LABEL_CHARS, allowEmpty = true),
                thumbnail = o.optString("thumb")?.let { decodeThumbnail(it) },
                ttlMs = o.long("ttl").also { if (it !in Protocol.MIN_TTL_MS..Protocol.MAX_TTL_MS) bad("ttl") },
                hand = o.handPrint("hand"),
                look = o.handLook("look"),
            )
            "offer_ack" -> OfferAck(o.bool("ok"), o.optBounded("reason", Protocol.MAX_REASON_CHARS))
            "claim" -> Claim(o.offerId("offer"), o.indexList("have"), o.handPrint("hand"), (o.map["reach"] as? Long)?.takeIf { it in 0..1000 }?.toInt(), o.handLook("look"))
            "granted" -> Granted(
                o.offerId("offer"),
                o.int("count").also { if (it !in 1..Protocol.MAX_ITEMS) bad("count") },
                o.size("bytes"),
            )
            "denied" -> Denied(o.offerId("offer"), o.bounded("reason", Protocol.MAX_REASON_CHARS), o.optBounded("by", Protocol.MAX_DEVICE_NAME_CHARS))
            "withdrawn" -> Withdrawn(o.offerId("offer"), o.bounded("reason", Protocol.MAX_REASON_CHARS), o.optBounded("by", Protocol.MAX_DEVICE_NAME_CHARS))
            "file" -> FileStart(
                ItemMeta(
                    index = o.index("i"),
                    name = o.bounded("name", Protocol.MAX_NAME_CHARS, allowEmpty = true),
                    mime = o.bounded("mime", Protocol.MAX_MIME_CHARS, allowEmpty = true),
                    size = o.size("size"),
                    isText = o.bool("text"),
                ),
            )
            "file_end" -> FileEnd(
                o.index("i"),
                o.long("size").also { if (it < 0) bad("size") },
                o.string("sha256").also { if (!Hex.isLowerHex(it, 64)) bad("sha256") },
            )
            "file_abort" -> FileAbort(o.index("i"), o.bounded("reason", Protocol.MAX_REASON_CHARS))
            "file_result" -> FileResult(o.index("i"), o.bool("ok"), o.optBounded("reason", Protocol.MAX_REASON_CHARS))
            "done" -> Done(o.offerId("offer"))
            "done_ack" -> DoneAck(o.indexList("ok"))
            "cancel" -> Cancel(o.bounded("reason", Protocol.MAX_REASON_CHARS))
            else -> throw ProtocolException("unknown message type '$t'")
        }

        private fun decodeThumbnail(b64: String): ByteArray {
            if (b64.length > (Protocol.MAX_THUMBNAIL_BYTES + 2) / 3 * 4) bad("thumb")
            val bytes = try {
                Base64.getDecoder().decode(b64)
            } catch (e: IllegalArgumentException) {
                bad("thumb")
            }
            if (bytes.isEmpty() || bytes.size > Protocol.MAX_THUMBNAIL_BYTES) bad("thumb")
            return bytes
        }

        /**
         * Advisory: a print that is not a string or does not decode (a newer format, say) counts as
         * none, never as an error, so a newer app's catch evidence cannot make an older one refuse
         * the whole offer or claim.
         */
        private fun JsonObject.handPrint(key: String): HandPrint? =
            (map[key] as? String)?.takeIf { it.length <= MAX_HAND_CHARS }?.let { HandPrint.decode(it) }

        private const val MAX_HAND_CHARS = 128

        /** Advisory too, like [handPrint]. */
        private fun JsonObject.handLook(key: String): HandLook? = (map[key] as? String)?.let { HandLook.decode(it) }

        private fun JsonObject.deviceId(key: String): String =
            string(key).also { if (!Hex.isLowerHex(it, 16)) bad(key) }

        private fun JsonObject.bytes32(key: String): ByteArray =
            string(key).let { if (Hex.isLowerHex(it, 64)) Hex.decode(it) else bad(key) }

        private fun JsonObject.offerId(key: String): String = string(key).also { id ->
            if (id.isEmpty() || id.length > Protocol.MAX_OFFER_ID_CHARS) bad(key)
            if (!id.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }) bad(key)
        }

        private fun JsonObject.bounded(key: String, max: Int, allowEmpty: Boolean = false): String =
            string(key).also { if (it.length > max || (!allowEmpty && it.isEmpty())) bad(key) }

        private fun JsonObject.optBounded(key: String, max: Int): String? =
            optString(key)?.also { if (it.isEmpty() || it.length > max) bad(key) }

        private fun JsonObject.index(key: String): Int =
            int(key).also { if (it !in 0 until Protocol.MAX_ITEMS) bad(key) }

        private fun JsonObject.size(key: String): Long =
            long(key).also { if (it < -1) bad(key) }

        private fun JsonObject.indexList(key: String): List<Int> = intList(key).also { list ->
            if (list.size > Protocol.MAX_ITEMS) bad(key)
            if (list.any { it !in 0 until Protocol.MAX_ITEMS }) bad(key)
        }

        private fun bad(field: String): Nothing = throw ProtocolException("invalid value for '$field'")
    }
}
