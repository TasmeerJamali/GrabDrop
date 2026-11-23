package app.grabdrop.core.node

import app.grabdrop.core.files.FileKind
import app.grabdrop.core.peers.PeerEndpoint
import app.grabdrop.core.transfer.ReceivedItem
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Picks the network an outgoing connection goes over, before it is made: [prepare] may tie [Socket] to a
 * network, and returns the address to connect to (resolving the host there). The default leaves both to
 * the operating system. The Android app ties every connection to the Wi-Fi or Ethernet network that
 * reaches the address, so nothing leaves over mobile data, and a Wi-Fi without internet still works while
 * mobile data is the phone's default network. Throwing refuses the connection: an offer then tries again
 * later, as for a device that cannot be reached.
 */
fun interface OutgoingRoute {
    fun prepare(socket: Socket, host: String, port: Int): InetSocketAddress

    companion object {
        val SYSTEM = OutgoingRoute { _, host, port -> InetSocketAddress(host, port) }
    }
}

/**
 * Decides whether an accepted connection may stay, from the peer's address and the local address it
 * reached (which says the network it arrived on). The default takes every connection. The Android app
 * keeps only connections that reached one of the phone's local-network addresses (Wi-Fi, Ethernet, its
 * own hotspot) or loopback, so nobody reaches GrabDrop over mobile data or a VPN. A refused connection
 * is closed before the TLS handshake.
 */
fun interface InboundFilter {
    fun allows(remote: InetAddress, local: InetAddress): Boolean

    companion object {
        val ALL = InboundFilter { _, _ -> true }
    }
}

/** Who may send to this device. */
enum class Visibility {
    /** Only paired devices can offer content (the default). */
    PAIRED_ONLY,

    /** Any GrabDrop device on the network can offer content; still needs a catch gesture. */
    EVERYONE,

    /** Refuse all offers. Sending still works. */
    RECEIVING_OFF,
}

enum class Direction { INCOMING, OUTGOING }

data class NodeConfig(
    val appVersion: String = "1.0.0",
    /** Tried first so devices can be reached at a predictable port; any free port otherwise. 0 = any. */
    val preferredPort: Int = 53318,
    val bindAddress: InetAddress? = null,
    val connectTimeoutMs: Int = 4_000,
    val handshakeTimeoutMs: Int = 10_000,
    /** A transfer with no bytes moving for this long is considered dead. */
    val ioTimeoutMs: Int = 30_000,
    /** How long a grabbed item waits to be caught. */
    val offerTtlMs: Long = 20_000,
    /** How long after an interrupted transfer the receiver may resume it. */
    val retryWindowMs: Long = 120_000,
    /**
     * When a grab reached more than one phone, how long after the first catch other catches still
     * count (see CatchRanking). Two phones that both saw one hand open catch within about a tenth of
     * a second of each other; a grab that reached one phone is given at once.
     */
    val catchWindowMs: Long = 250,
    val maxConnections: Int = 32,
    /** Connections from any one address, counted from accept (so half-open ones count too). */
    val maxConnectionsPerAddress: Int = 8,
    val maxIncomingOffers: Int = 4,
    val pairingTimeoutMs: Long = 90_000,
    /** After a pairing request from an address fails or is refused, further requests from it wait this long. */
    val pairingCooldownMs: Long = 15_000,
    /** Free space kept in reserve when checking whether an offer fits. */
    val storageMarginBytes: Long = 32L * 1024 * 1024,
    val progressIntervalMs: Long = 100,
    val keepFinishedTransfers: Int = 30,
    val outgoingRoute: OutgoingRoute = OutgoingRoute.SYSTEM,
    val inboundFilter: InboundFilter = InboundFilter.ALL,
)

/** A device as seen through an authenticated connection. */
data class PeerInfo(
    val deviceId: String,
    val name: String,
    val spkiSha256: String,
    val host: String,
    val serverPort: Int,
    val paired: Boolean,
) {
    val endpoint: PeerEndpoint? get() = if (serverPort in 1..65535) PeerEndpoint(host, serverPort) else null
}

/** Where to reach a device. [deviceId], when known, must match the device that answers. */
data class PeerTarget(val deviceId: String?, val name: String, val endpoints: List<PeerEndpoint>)

enum class IncomingOfferState { ARMED, CLAIMING }

class IncomingOfferView(
    val localId: String,
    val offerId: String,
    val from: PeerInfo,
    val itemCount: Int,
    val totalBytes: Long,
    val kinds: List<FileKind>,
    val label: String,
    val thumbnail: ByteArray?,
    val receivedAtMs: Long,
    val expiresAtMs: Long,
    val state: IncomingOfferState,
    /** The print of the hand that grabbed it, when the sending phone measured one. */
    val hand: app.grabdrop.core.gesture.HandPrint? = null,
    /** How the grabbing hand looked past the wrist, when the sending phone saw it. */
    val look: app.grabdrop.core.gesture.HandLook? = null,
) {
    override fun toString() = "IncomingOffer($offerId from ${from.name}, $itemCount items, $state)"
}

enum class OutgoingState { BROADCASTING, CLAIMED, TRANSFERRING, COMPLETED, FAILED, EXPIRED, CANCELLED }

data class Declined(val name: String, val reason: String)

class OutgoingOfferView(
    val offerId: String,
    val label: String,
    val itemCount: Int,
    val totalBytes: Long,
    val kinds: List<FileKind>,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val state: OutgoingState,
    /** Devices that received the offer and are waiting for a catch gesture. */
    val reached: List<PeerInfo>,
    val declined: List<Declined>,
    val claimedBy: PeerInfo?,
    val reason: String?,
    val retryDeadlineMs: Long?,
) {
    override fun toString() = "OutgoingOffer($offerId, $state, reached=${reached.map { it.name }}, claimedBy=${claimedBy?.name})"
}

enum class TransferState { ACTIVE, COMPLETED, PARTIAL, FAILED, CANCELLED }

data class TransferView(
    val transferId: String,
    val direction: Direction,
    val peer: PeerInfo,
    val offerId: String,
    val label: String,
    val itemCount: Int,
    val itemsDone: Int,
    val itemsFailed: Int,
    val bytesDone: Long,
    /** -1 when unknown. */
    val bytesTotal: Long,
    val bytesPerSecond: Long,
    val state: TransferState,
    val reason: String?,
    val received: List<ReceivedItem>,
    val currentItemName: String?,
    val startedAtMs: Long,
    val finishedAtMs: Long?,
    val canRetry: Boolean,
) {
    val isFinished: Boolean get() = state != TransferState.ACTIVE
}

enum class PairingRole { INITIATOR, RESPONDER }

data class PairingView(
    val sessionId: String,
    val peer: PeerInfo,
    /** Six digits both phones show; see [app.grabdrop.core.security.Sas]. */
    val code: String,
    val role: PairingRole,
    val localAccepted: Boolean?,
    val remoteAccepted: Boolean?,
)

data class NodeSnapshot(
    val incomingOffers: List<IncomingOfferView> = emptyList(),
    val outgoing: OutgoingOfferView? = null,
    val transfers: List<TransferView> = emptyList(),
    val pairing: PairingView? = null,
)

sealed class NodeEvent {
    data class OfferArrived(val offer: IncomingOfferView) : NodeEvent()

    /** An incoming offer ended without being received here (caught elsewhere, expired, ignored...). */
    data class OfferGone(val localId: String, val offerId: String, val reason: String, val by: String?) : NodeEvent()
    data class OutgoingUpdated(val offer: OutgoingOfferView) : NodeEvent()
    data class TransferStarted(val transfer: TransferView) : NodeEvent()
    data class TransferFinished(val transfer: TransferView) : NodeEvent()
    data class ItemReceived(val transferId: String, val from: PeerInfo, val item: ReceivedItem) : NodeEvent()
    data class PairingRequested(val pairing: PairingView) : NodeEvent()
    data class PairingFinished(val sessionId: String, val peerName: String, val peer: PeerInfo?, val success: Boolean, val reason: String?) : NodeEvent()

    /** A connection revealed where a device can be reached; feeds the peer registry. */
    data class PeerContact(val peer: PeerInfo) : NodeEvent()
    data class SecurityWarning(val deviceId: String, val name: String, val message: String) : NodeEvent()
    data class Notice(val message: String) : NodeEvent()
}
