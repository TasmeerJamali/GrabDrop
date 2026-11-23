package app.grabdrop.core.node

import app.grabdrop.core.files.FileKind
import app.grabdrop.core.gesture.HandLook
import app.grabdrop.core.gesture.HandPrint
import app.grabdrop.core.peers.Beacon
import app.grabdrop.core.peers.PeerEndpoint
import app.grabdrop.core.protocol.Frame
import app.grabdrop.core.protocol.FrameLimits
import app.grabdrop.core.protocol.ItemMeta
import app.grabdrop.core.protocol.Msg
import app.grabdrop.core.protocol.Protocol
import app.grabdrop.core.protocol.ProtocolException
import app.grabdrop.core.protocol.Purpose
import app.grabdrop.core.protocol.Reasons
import app.grabdrop.core.security.NodeIdentity
import app.grabdrop.core.security.Sas
import app.grabdrop.core.security.Tls
import app.grabdrop.core.transfer.IncomingContext
import app.grabdrop.core.transfer.IncomingSink
import app.grabdrop.core.transfer.ItemWriter
import app.grabdrop.core.transfer.OutgoingItem
import app.grabdrop.core.transfer.ReceivedItem
import app.grabdrop.core.trust.PairedDevice
import app.grabdrop.core.trust.TrustDecision
import app.grabdrop.core.trust.TrustStore
import app.grabdrop.core.util.Clock
import app.grabdrop.core.util.Hex
import app.grabdrop.core.util.Sha256
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.net.ServerSocket
import java.net.Socket
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One GrabDrop device on the network: a TLS server other devices connect to, plus the client
 * side that offers grabbed items, claims dropped ones and pairs with other devices.
 *
 * All networking and protocol rules live here so they can be tested on a desktop JVM. The
 * Android app supplies the identity (Keystore), the sink (MediaStore) and the UI.
 */
class GrabDropNode(
    private val identity: NodeIdentity,
    private val trust: TrustStore,
    private val sink: IncomingSink,
    parentScope: CoroutineScope,
    private val deviceName: () -> String,
    private val config: NodeConfig = NodeConfig(),
    private val clock: Clock = Clock.MONOTONIC,
    private val wallClock: Clock = Clock.WALL,
) {
    val deviceId: String get() = identity.deviceId

    private val ssl: SSLContext = Tls.context(identity)
    private val secureRandom = SecureRandom()
    private val supervisor = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + supervisor + Dispatchers.IO)

    private val _snapshot = MutableStateFlow(NodeSnapshot())
    val snapshot: StateFlow<NodeSnapshot> = _snapshot.asStateFlow()

    private val _events = MutableSharedFlow<NodeEvent>(extraBufferCapacity = 512)
    val events: SharedFlow<NodeEvent> = _events.asSharedFlow()

    @Volatile
    var visibility: Visibility = Visibility.PAIRED_ONLY

    @Volatile
    var port: Int = 0
        private set

    val isRunning: Boolean get() = running.get()

    private val running = AtomicBoolean(false)
    private var server: ServerSocket? = null
    private val connections: MutableSet<Connection> = ConcurrentHashMap.newKeySet()
    private val inboundTotal = AtomicInteger()
    private val inboundByAddress = ConcurrentHashMap<InetAddress, Int>()

    /** Until when each address must wait before asking to pair again (see [NodeConfig.pairingCooldownMs]). */
    private val pairingCooldown = ConcurrentHashMap<InetAddress, Long>()

    private val lock = Any()
    private var outgoing: OutgoingOffer? = null
    private val retryableOffers = LinkedHashMap<String, OutgoingOffer>()
    private val incoming = LinkedHashMap<String, IncomingSession>()
    private val transfers = LinkedHashMap<String, TransferRecord>()
    private var pairing: PairingSession? = null

    // ------------------------------------------------------------------ lifecycle

    /** Opens the listening socket and returns its port. */
    fun start(): Int {
        check(running.compareAndSet(false, true)) { "node already started" }
        val ss = (if (config.preferredPort != 0) bind(config.preferredPort) else null) ?: bind(0)
        if (ss == null) {
            running.set(false)
            throw IOException("cannot open a listening socket")
        }
        server = ss
        port = ss.localPort
        scope.launch { acceptLoop(ss) }
        return port
    }

    /** Closes everything. A stopped node cannot be restarted; create a new one. */
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        closeQuietly(server)
        val active = synchronized(lock) {
            for (s in incoming.values) s.decision.complete(LocalDecision.Ignore)
            pairing?.localDecision?.complete(false)
            outgoing
        }
        active?.cancel(Reasons.CANCELLED)
        for (c in ArrayList(connections)) c.close()
        supervisor.cancel()
    }

    private fun bind(p: Int): ServerSocket? {
        val ss = ServerSocket()
        return try {
            ss.bind(InetSocketAddress(config.bindAddress, p), 50)
            ss
        } catch (e: IOException) {
            closeQuietly(ss)
            null
        }
    }

    private suspend fun acceptLoop(ss: ServerSocket) {
        while (running.get()) {
            val socket = try {
                ss.accept()
            } catch (e: IOException) {
                if (!running.get() || ss.isClosed) return
                delay(50)
                continue
            }
            val address = socket.inetAddress
            val allowed = try {
                config.inboundFilter.allows(address, socket.localAddress)
            } catch (e: Exception) {
                false
            }
            if (!allowed || !admitSocket(address)) {
                closeQuietly(socket)
                continue
            }
            scope.launch {
                try {
                    handleInbound(socket)
                } finally {
                    releaseSocket(address)
                }
            }
        }
    }

    /**
     * Every accepted socket counts from accept until it closes, including ones still in the TLS
     * handshake, so idle or half-open connections cannot pile up and starve the node: at most
     * [NodeConfig.maxConnections] in all and [NodeConfig.maxConnectionsPerAddress] from one address.
     */
    private fun admitSocket(address: InetAddress): Boolean {
        if (connections.size >= config.maxConnections) return false
        if (inboundTotal.incrementAndGet() > config.maxConnections) {
            inboundTotal.decrementAndGet()
            return false
        }
        var allowed = false
        inboundByAddress.compute(address) { _, n ->
            val count = n ?: 0
            if (count < config.maxConnectionsPerAddress) {
                allowed = true
                count + 1
            } else {
                n
            }
        }
        if (!allowed) inboundTotal.decrementAndGet()
        return allowed
    }

    private fun releaseSocket(address: InetAddress) {
        inboundTotal.decrementAndGet()
        inboundByAddress.compute(address) { _, n -> if (n == null || n <= 1) null else n - 1 }
    }

    // ------------------------------------------------------------------ connections

    /** Runs the TLS handshake over an already-connected TCP socket. */
    private fun handshake(raw: Socket, serverMode: Boolean): Connection {
        raw.soTimeout = config.handshakeTimeoutMs
        raw.tcpNoDelay = true
        val host = raw.inetAddress?.hostAddress ?: "peer"
        val socket = ssl.socketFactory.createSocket(raw, host, raw.port, true) as SSLSocket
        try {
            socket.useClientMode = !serverMode
            Tls.configure(socket, serverMode)
            socket.startHandshake()
        } catch (e: Exception) {
            closeQuietly(socket)
            closeQuietly(raw)
            throw e
        }
        val conn = Connection(raw, socket, clock) { connections.remove(it) }
        connections.add(conn)
        if (!running.get()) {
            conn.close()
            throw IOException("node stopped")
        }
        return conn
    }

    private fun hello(purpose: Purpose) = Msg.Hello(
        protocol = Protocol.VERSION,
        deviceId = identity.deviceId,
        name = deviceName().take(Protocol.MAX_DEVICE_NAME_CHARS),
        appVersion = config.appVersion.take(Protocol.MAX_APP_VERSION_CHARS),
        purpose = purpose,
        serverPort = port,
    )

    /** Validates a peer's hello. Returns null (after telling the peer why) if it is refused. */
    private fun admit(conn: Connection, hello: Msg.Hello, expectedId: String?): PeerInfo? {
        fun refuse(code: String, message: String): PeerInfo? {
            conn.trySend(Msg.Error(code, message))
            return null
        }
        if (hello.protocol != Protocol.VERSION) {
            return refuse(Reasons.VERSION, "protocol ${hello.protocol} is not supported; this device speaks ${Protocol.VERSION}")
        }
        if (hello.deviceId != conn.peerDeviceId) return refuse(Reasons.IDENTITY, "device id does not match the certificate")
        if (hello.deviceId == identity.deviceId) return refuse(Reasons.IDENTITY, "connected to itself")
        if (expectedId != null && expectedId != hello.deviceId) return refuse(Reasons.IDENTITY, "a different device answered at that address")
        val name = Beacon.displayName(hello.name).take(Protocol.MAX_DEVICE_NAME_CHARS)
            .ifEmpty { "GrabDrop " + hello.deviceId.substring(0, 4) }
        when (trust.verify(hello.deviceId, conn.peerSpkiHex)) {
            TrustDecision.KEY_MISMATCH -> {
                emit(NodeEvent.SecurityWarning(hello.deviceId, name, "$name presented a different key from the one it paired with, so the connection was refused."))
                return refuse(Reasons.IDENTITY, "key does not match the paired device")
            }
            TrustDecision.PAIRED -> trust.rename(hello.deviceId, name)
            TrustDecision.UNKNOWN -> Unit
        }
        return PeerInfo(hello.deviceId, name, conn.peerSpkiHex, conn.remoteHost, hello.serverPort, trust.isPaired(hello.deviceId))
    }

    private suspend fun connect(target: PeerTarget, purpose: Purpose): Pair<Connection, PeerInfo> = withContext(Dispatchers.IO) {
        if (target.endpoints.isEmpty()) throw IOException("no address known for ${target.name}")
        var last: Exception? = null
        for (endpoint in target.endpoints) {
            val socket = Socket()
            try {
                socket.connect(config.outgoingRoute.prepare(socket, endpoint.host, endpoint.port), config.connectTimeoutMs)
                val conn = handshake(socket, serverMode = false)
                try {
                    conn.send(hello(purpose))
                    val reply = conn.expect<Msg.Hello>()
                    val peer = admit(conn, reply, target.deviceId) ?: throw IOException("$endpoint refused the connection")
                    emit(NodeEvent.PeerContact(peer))
                    return@withContext conn to peer
                } catch (e: Exception) {
                    conn.close()
                    throw e
                }
            } catch (e: CancellationException) {
                closeQuietly(socket)
                throw e
            } catch (e: Exception) {
                closeQuietly(socket)
                last = e
            }
        }
        throw last ?: IOException("could not reach ${target.name}")
    }

    private suspend fun handleInbound(socket: Socket) {
        val conn = try {
            handshake(socket, serverMode = true)
        } catch (e: Exception) {
            closeQuietly(socket)
            return
        }
        try {
            val hello = conn.expect<Msg.Hello>()
            val peer = admit(conn, hello, expectedId = null) ?: return
            conn.send(hello(hello.purpose))
            emit(NodeEvent.PeerContact(peer))
            when (hello.purpose) {
                Purpose.PROBE -> Unit
                Purpose.OFFER -> receiveOffer(conn, peer)
                Purpose.CLAIM -> {
                    conn.setReadTimeout(config.handshakeTimeoutMs)
                    serveClaim(conn, peer, conn.expect<Msg.Claim>(), viaOffer = false)
                }
                Purpose.PAIR -> {
                    val until = pairingCooldown[conn.raw.inetAddress]
                    if (until != null && clock.millis() < until) {
                        conn.trySend(Msg.Error(Reasons.BUSY, "pairing was just refused; try again in a moment"))
                    } else {
                        runPairing(conn, peer, newId(), PairingRole.RESPONDER)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            notice("Connection from ${conn.remoteHost} ended: ${describe(e)}")
        } finally {
            conn.close()
        }
    }

    /** Asks a device at an address who it is. */
    suspend fun probe(endpoint: PeerEndpoint): PeerInfo {
        val (conn, peer) = connect(PeerTarget(null, endpoint.toString(), listOf(endpoint)), Purpose.PROBE)
        conn.close()
        return peer
    }

    // ------------------------------------------------------------------ sending

    /**
     * The grab gesture: makes [items] available to [targets] for [ttlMs]. The first device to
     * claim it receives it. A new grab replaces (and withdraws) any previous one.
     */
    fun grab(
        items: List<OutgoingItem>,
        label: String,
        kinds: List<FileKind>,
        thumbnail: ByteArray?,
        targets: List<PeerTarget>,
        ttlMs: Long = config.offerTtlMs,
        /** The print of the hand that grabbed (see [HandPrint]), when the camera measured it. */
        hand: HandPrint? = null,
        /** How the grabbing hand looked past the wrist (see [HandLook]), when the camera saw it. */
        look: HandLook? = null,
    ): String {
        require(items.isNotEmpty()) { "nothing to send" }
        require(items.size <= Protocol.MAX_ITEMS) { "at most ${Protocol.MAX_ITEMS} items per grab" }
        check(running.get()) { "node is not running" }
        val offer = OutgoingOffer(
            offerId = newId(),
            items = items.toList(),
            label = label.take(Protocol.MAX_LABEL_CHARS),
            kinds = kinds.distinct().take(Protocol.MAX_KINDS),
            thumbnail = thumbnail?.takeIf { it.isNotEmpty() && it.size <= Protocol.MAX_THUMBNAIL_BYTES },
            createdAtMs = clock.millis(),
            ttlMs = ttlMs.coerceIn(Protocol.MIN_TTL_MS, Protocol.MAX_TTL_MS),
            retryWindowMs = config.retryWindowMs,
            hand = hand,
            look = look,
        )
        val previous = synchronized(lock) {
            val p = outgoing
            outgoing = offer
            p
        }
        if (previous != null) cancelOfferInternal(previous, Reasons.REPLACED)
        publish()
        emit(NodeEvent.OutgoingUpdated(offer.view()))
        scope.launch {
            delay(offer.ttlMs)
            if (offer.expire()) {
                publish()
                emit(NodeEvent.OutgoingUpdated(offer.view()))
            }
        }
        addTargets(offer.offerId, targets)
        return offer.offerId
    }

    /**
     * Offers an in-flight grab to devices that appeared after it started. A device already being
     * offered it is not offered twice; a repeat only tells the delivery where the device is now.
     */
    fun addTargets(offerId: String, targets: List<PeerTarget>) {
        val offer = synchronized(lock) { outgoing?.takeIf { it.offerId == offerId } } ?: return
        for (t in targets) {
            val key = t.deviceId ?: t.endpoints.firstOrNull()?.toString() ?: continue
            if (!offer.markTargeted(key, t)) continue
            scope.launch { offerTo(offer, key) }
        }
    }

    fun cancelOffer(offerId: String, reason: String = Reasons.CANCELLED) {
        val offer = synchronized(lock) { outgoing?.takeIf { it.offerId == offerId } ?: retryableOffers[offerId] } ?: return
        cancelOfferInternal(offer, reason)
    }

    /** Removes a finished grab from [NodeSnapshot.outgoing]. An interrupted one stays resumable. */
    fun dismissOutgoing(offerId: String) {
        synchronized(lock) {
            val o = outgoing ?: return
            if (o.offerId != offerId) return
            when (o.state()) {
                OutgoingState.BROADCASTING, OutgoingState.CLAIMED, OutgoingState.TRANSFERRING -> return
                OutgoingState.FAILED -> retryableOffers[o.offerId] = o
                else -> Unit
            }
            outgoing = null
        }
        publish()
    }

    private fun cancelOfferInternal(offer: OutgoingOffer, reason: String) {
        val before = offer.cancel(reason) ?: return
        if (before == OutgoingState.CLAIMED || before == OutgoingState.TRANSFERRING) {
            val active = synchronized(lock) {
                transfers.values.filter { it.direction == Direction.OUTGOING && it.offerId == offer.offerId && it.state == TransferState.ACTIVE }
            }
            for (r in active) requestCancel(r, reason)
        }
        synchronized(lock) { retryableOffers.remove(offer.offerId) }
        publish()
        emit(NodeEvent.OutgoingUpdated(offer.view()))
    }

    private fun findOffer(offerId: String): OutgoingOffer? = synchronized(lock) {
        val now = clock.millis()
        retryableOffers.values.removeAll { !it.isRetryable(now) }
        outgoing?.takeIf { it.offerId == offerId } ?: retryableOffers[offerId]
    }

    /**
     * Keeps a grab on offer to one device until that device answers, someone catches it, or it is
     * withdrawn. A device that cannot be reached, or whose connection breaks before anyone claims, is
     * tried again (at its newest address): a phone moving between a router's networks, or dozing
     * between Wi-Fi beacons, is gone for seconds, and a grab that silently skipped it would never show.
     */
    private suspend fun offerTo(offer: OutgoingOffer, key: String) {
        var attempt = 0
        while (offer.isBroadcasting()) {
            val target = offer.latestTarget(key) ?: return
            if (offerOnce(offer, target) == Delivery.ANSWERED) return
            val pause = OFFER_RETRY_MS[minOf(attempt++, OFFER_RETRY_MS.lastIndex)]
            if (offer.expiresAtMs - clock.millis() - pause < Protocol.MIN_TTL_MS) return
            withTimeoutOrNull(pause) { offer.withdrawn.await() }
        }
    }

    /** One delivery attempt. [Delivery.AGAIN] when the device was not reached or the link broke. */
    private suspend fun offerOnce(offer: OutgoingOffer, target: PeerTarget): Delivery {
        val (conn, peer) = try {
            connect(target, Purpose.OFFER)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            offer.declined(target.name, Reasons.CONNECTION_LOST)
            publish()
            return Delivery.AGAIN
        }
        var delivery = Delivery.ANSWERED
        try {
            if (!peer.paired && visibility != Visibility.EVERYONE) {
                offer.declined(peer.name, Reasons.NOT_PAIRED)
                publish()
                conn.trySend(Msg.Cancel(Reasons.NOT_PAIRED))
                return Delivery.ANSWERED
            }
            val remaining = offer.expiresAtMs - clock.millis()
            if (!offer.isBroadcasting() || remaining < Protocol.MIN_TTL_MS) return Delivery.ANSWERED
            conn.setReadTimeout(config.handshakeTimeoutMs)
            conn.send(
                Msg.Offer(
                    offerId = offer.offerId,
                    itemCount = offer.itemCount,
                    totalBytes = offer.totalBytes,
                    kinds = offer.kinds.map { it.wire },
                    label = offer.label,
                    thumbnail = offer.thumbnail,
                    ttlMs = remaining.coerceAtMost(Protocol.MAX_TTL_MS),
                    hand = offer.hand,
                    look = offer.look,
                ),
            )
            val ack = conn.expect<Msg.OfferAck>()
            if (!ack.accepted) {
                val why = ack.reason ?: Reasons.CANCELLED
                offer.declined(peer.name, why)
                publish()
                if (why == Reasons.NOT_PAIRED && peer.paired) {
                    emit(NodeEvent.SecurityWarning(peer.deviceId, peer.name, "${peer.name} no longer recognises this phone. Pair the two phones again."))
                }
                return Delivery.ANSWERED
            }
            offer.reached(peer)
            publish()
            emit(NodeEvent.OutgoingUpdated(offer.view()))
            conn.setReadTimeout(0)
            conn.withPendingRead { pending ->
                val outcome = select<WaitResult> {
                    offer.withdrawn.onAwait { WaitResult.Gone(it) }
                    pending.onAwait { WaitResult.Remote(it) }
                }
                when (outcome) {
                    is WaitResult.Gone -> {
                        val w = outcome.withdrawal
                        conn.trySend(Msg.Withdrawn(offer.offerId, w.reason, w.by))
                        // A claim may already be on its way. Answer it rather than closing on top of
                        // it, which would reset the connection before the peer reads "withdrawn".
                        val late = withTimeoutOrNull(LINGER_MS) { pending.await() }?.getOrNull()
                        if (late is Msg.Claim) conn.trySend(Msg.Denied(offer.offerId, w.reason, w.by))
                    }
                    is WaitResult.Remote -> when (val m = outcome.result.getOrNull()) {
                        is Msg.Claim ->
                            if (m.offerId == offer.offerId) serveClaim(conn, peer, m, viaOffer = true)
                            else conn.trySend(Msg.Denied(m.offerId, Reasons.UNKNOWN_OFFER, null))
                        is Msg.Cancel -> {
                            offer.dropped(peer)
                            offer.declined(peer.name, m.reason)
                            publish()
                        }
                        null -> {
                            // The link broke with nobody's answer on it: offer it again.
                            offer.dropped(peer)
                            publish()
                            delivery = Delivery.AGAIN
                        }
                        else -> conn.trySend(Msg.Error(Reasons.PROTOCOL, "unexpected '${m.type}'"))
                    }
                    else -> Unit
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            offer.dropped(peer)
            offer.declined(peer.name, Reasons.CONNECTION_LOST)
            publish()
            delivery = Delivery.AGAIN
        } finally {
            conn.close()
        }
        return delivery
    }

    /**
     * [viaOffer] is true when the claim arrived on the connection the offer was sent over. A claim
     * on a fresh connection may only resume an interrupted transfer: a live grab can only be
     * caught by a device it was actually offered to.
     */
    private suspend fun serveClaim(conn: Connection, peer: PeerInfo, claim: Msg.Claim, viaOffer: Boolean) {
        val offer = findOffer(claim.offerId)
        if (offer == null || (!viaOffer && offer.isBroadcasting())) {
            conn.trySend(Msg.Denied(claim.offerId, Reasons.UNKNOWN_OFFER, null))
            return
        }
        val evidence = CatchEvidence(claim.hand, claim.reach?.let { it / 1000f }, claim.look)
        val decision = when (val p = offer.propose(peer, clock.millis(), evidence, weigh = viaOffer, alive = { !conn.isClosed })) {
            is OutgoingOffer.Proposal.Now -> p.decision
            is OutgoingOffer.Proposal.Later -> {
                if (p.opensWindow) {
                    scope.launch {
                        delay(config.catchWindowMs)
                        if (offer.resolve(clock.millis()) != null) {
                            publish()
                            emit(NodeEvent.OutgoingUpdated(offer.view()))
                        }
                    }
                }
                p.contender.decision.await()
            }
        }
        if (decision is OutgoingOffer.Decision.Denied) {
            conn.trySend(Msg.Denied(offer.offerId, decision.reason, decision.by))
            publish()
            return
        }
        val have = claim.have.filter { it in offer.items.indices }.toSet()
        val toSend = offer.items.indices.filter { it !in have }
        val bytes = if (toSend.any { offer.items[it].size < 0 }) -1L else toSend.sumOf { offer.items[it].size }
        // The record first, so a cancel from here on finds the transfer and stops it.
        val record = startTransfer(Direction.OUTGOING, peer, offer.offerId, offer.label, offer.itemCount, bytes, conn)
        if (!offer.markTransferring()) {
            // Put back, replaced or cancelled between the claim and now: nothing is sent.
            finishTransfer(record, TransferState.CANCELLED, offer.endReason(), canRetry = false)
            conn.trySend(Msg.Denied(offer.offerId, offer.endReason(), null))
            publish()
            return
        }
        publish()
        emit(NodeEvent.OutgoingUpdated(offer.view()))
        try {
            conn.send(Msg.Granted(offer.offerId, offer.itemCount, bytes))
            streamItems(conn, offer, toSend, record)
            val state = when {
                record.itemsFailed == 0 -> TransferState.COMPLETED
                record.itemsDone > 0 -> TransferState.PARTIAL
                else -> TransferState.FAILED
            }
            offer.markCompleted()
            finishTransfer(record, state, if (state == TransferState.COMPLETED) null else Reasons.SOME_FAILED, canRetry = false)
        } catch (e: CancellationException) {
            offer.markFailed(clock.millis(), Reasons.CANCELLED, retryable = false)
            finishTransfer(record, TransferState.CANCELLED, Reasons.CANCELLED, canRetry = false)
            throw e
        } catch (e: Exception) {
            val failure = classify(e, record)
            val retryable = failure.state == TransferState.FAILED &&
                (failure.reason == Reasons.CONNECTION_LOST || failure.reason == Reasons.TIMEOUT)
            offer.markFailed(clock.millis(), failure.reason, retryable)
            if (retryable) synchronized(lock) { retryableOffers[offer.offerId] = offer }
            finishTransfer(record, failure.state, failure.reason, canRetry = false)
        }
        publish()
        emit(NodeEvent.OutgoingUpdated(offer.view()))
    }

    private suspend fun streamItems(conn: Connection, offer: OutgoingOffer, indexes: List<Int>, record: TransferRecord) = coroutineScope {
        conn.setReadTimeout(0) // results arrive only between files; the watchdog guards liveness
        val results = ConcurrentHashMap<Int, Boolean>()
        val doneAck = CompletableDeferred<Msg.DoneAck>()
        val readerFailure = AtomicReference<Throwable?>(null)
        val reader = launch(Dispatchers.IO) {
            try {
                while (true) {
                    when (val m = conn.readMsg()) {
                        is Msg.FileResult -> results[m.index] = m.ok
                        is Msg.DoneAck -> {
                            doneAck.complete(m)
                            return@launch
                        }
                        is Msg.Cancel -> throw RemoteCancelledException(m.reason)
                        is Msg.Error -> throw RemoteErrorException(m.code, m.message)
                        else -> throw ProtocolException("unexpected '${m.type}' while sending")
                    }
                }
            } catch (e: Throwable) {
                readerFailure.set(e)
                doneAck.completeExceptionally(e)
                conn.close() // unblocks the writer if it is stuck
            }
        }
        val watchdog = launch { watch(conn) }
        try {
            val buffer = ByteArray(FrameLimits.CHUNK_BYTES)
            for (index in indexes) {
                if (doneAck.isCompleted) break
                val item = offer.items[index]
                record.currentItem = item.name
                publish()
                val input = try {
                    item.open()
                } catch (e: Exception) {
                    null
                }
                if (input == null) {
                    conn.send(Msg.FileAbort(index, Reasons.SOURCE_ERROR))
                    record.itemsFailed++
                    continue
                }
                var sourceFailed = false
                input.use { stream ->
                    conn.send(Msg.FileStart(ItemMeta(index, item.name, item.mime, item.size, item.isText)))
                    val digest = Sha256.digest()
                    var count = 0L
                    while (true) {
                        val n = try {
                            stream.read(buffer)
                        } catch (e: IOException) {
                            sourceFailed = true
                            -1
                        }
                        if (n < 0) break
                        if (n == 0) continue
                        if (record.userCancelled) throw LocalCancelException()
                        digest.update(buffer, 0, n)
                        conn.sendData(buffer, 0, n)
                        count += n
                        record.addBytes(n.toLong(), clock.millis())
                        maybePublish(record)
                    }
                    if (sourceFailed) {
                        conn.send(Msg.FileAbort(index, Reasons.SOURCE_ERROR))
                    } else {
                        conn.send(Msg.FileEnd(index, count, Hex.encode(digest.digest())))
                    }
                }
                if (sourceFailed) record.itemsFailed++
            }
            conn.send(Msg.Done(offer.offerId))
            // No fixed deadline: a receiver still saving a backlog of items keeps sending results,
            // and the watchdog closes the connection if it ever goes silent for ioTimeoutMs.
            val ack = doneAck.await()
            val ok = ack.received.toSet()
            record.itemsDone = indexes.count { it in ok }
            record.itemsFailed = indexes.size - record.itemsDone
        } catch (e: IOException) {
            throw readerFailure.get() ?: e // prefer the peer's stated reason over "socket closed"
        } finally {
            watchdog.cancel()
            if (record.userCancelled && reader.isActive) {
                // Let the receiver read our cancel and hang up first (see requestCancel).
                try {
                    withTimeoutOrNull(LINGER_MS) { reader.join() }
                } catch (e: CancellationException) {
                    // The node is stopping; close straight away below.
                }
            }
            if (reader.isActive) conn.close()
        }
    }

    // ------------------------------------------------------------------ receiving

    /** The drop gesture on a specific offer; [evidence] is what the camera saw of the hand, if anything. */
    fun claim(localId: String, evidence: CatchEvidence? = null): Boolean {
        val s = synchronized(lock) { incoming[localId] } ?: return false
        return s.decision.complete(LocalDecision.Claim(evidence))
    }

    /** The drop gesture with no offer chosen: claims the newest one waiting. */
    fun claimLatest(evidence: CatchEvidence? = null): Boolean {
        val s = synchronized(lock) { incoming.values.lastOrNull { it.state == IncomingOfferState.ARMED } } ?: return false
        return s.decision.complete(LocalDecision.Claim(evidence))
    }

    fun ignore(localId: String) {
        synchronized(lock) { incoming[localId] }?.decision?.complete(LocalDecision.Ignore)
    }

    private fun hasRoomFor(totalBytes: Long): Boolean {
        if (totalBytes < 0) return true
        val available = sink.availableBytes()
        return available < 0 || available >= totalBytes + config.storageMarginBytes
    }

    private suspend fun receiveOffer(conn: Connection, peer: PeerInfo) {
        conn.setReadTimeout(config.handshakeTimeoutMs)
        val offer = conn.expect<Msg.Offer>()
        val refusal = when {
            visibility == Visibility.RECEIVING_OFF -> Reasons.RECEIVING_OFF
            !peer.paired && visibility != Visibility.EVERYONE -> Reasons.NOT_PAIRED
            else -> null
        }
        if (refusal != null) {
            conn.trySend(Msg.OfferAck(false, refusal))
            return
        }
        // The same grab from the same device again means its old connection broke (the sender lost its
        // network for a moment) though this side may not have noticed. The new connection takes over the
        // waiting offer under the same local id, so the catch sheet shows it once and never flickers.
        var replaced: IncomingSession? = null
        val session = synchronized(lock) {
            val waiting = incoming.values.firstOrNull {
                it.from.deviceId == peer.deviceId && it.offer.offerId == offer.offerId && it.state == IncomingOfferState.ARMED
            }
            when {
                waiting != null -> IncomingSession(waiting.localId, offer, peer, clock.millis()).also {
                    incoming[it.localId] = it
                    replaced = waiting
                }
                incoming.size >= config.maxIncomingOffers -> null
                else -> IncomingSession(newId(), offer, peer, clock.millis()).also { incoming[it.localId] = it }
            }
        }
        if (session == null) {
            conn.trySend(Msg.OfferAck(false, Reasons.BUSY))
            return
        }
        replaced?.decision?.complete(LocalDecision.Superseded)
        var endReason = Reasons.CONNECTION_LOST
        var endBy: String? = null
        try {
            conn.send(Msg.OfferAck(true, null))
            publish()
            if (replaced == null) emit(NodeEvent.OfferArrived(session.view()))
            conn.setReadTimeout(0)
            conn.withPendingRead { pending ->
                val timer = async { delay(offer.ttlMs + OFFER_GRACE_MS) }
                try {
                    val first = select<WaitResult> {
                        pending.onAwait { WaitResult.Remote(it) }
                        session.decision.onAwait { WaitResult.Local(it) }
                        timer.onAwait { WaitResult.TimedOut }
                    }
                    when (first) {
                        WaitResult.TimedOut -> endReason = Reasons.EXPIRED
                        is WaitResult.Remote -> {
                            val m = first.result.getOrNull()
                            if (m is Msg.Withdrawn) {
                                endReason = m.reason
                                endBy = m.by
                            }
                        }
                        is WaitResult.Local -> when (first.decision) {
                            // Its replacement holds the offer now; this connection just ends, unannounced.
                            LocalDecision.Superseded -> Unit
                            LocalDecision.Ignore -> {
                                conn.trySend(Msg.Cancel(Reasons.IGNORED))
                                endReason = Reasons.IGNORED
                            }
                            is LocalDecision.Claim -> {
                                if (!hasRoomFor(offer.totalBytes)) {
                                    conn.trySend(Msg.Cancel(Reasons.STORAGE_FULL))
                                    endReason = Reasons.STORAGE_FULL
                                } else {
                                    session.state = IncomingOfferState.CLAIMING
                                    publish()
                                    val seen = (first.decision as LocalDecision.Claim).evidence
                                    conn.send(Msg.Claim(offer.offerId, emptyList(), seen?.hand, seen?.reachPerMille, seen?.look))
                                    val reply = withTimeoutOrNull(config.handshakeTimeoutMs.toLong()) { pending.await() }
                                    when (val m = reply?.getOrNull()) {
                                        is Msg.Granted -> {
                                            removeIncoming(session)
                                            val record = startTransfer(Direction.INCOMING, peer, offer.offerId, offer.label, m.itemCount, m.totalBytes, conn)
                                            record.retryEndpoint = peer.endpoint
                                            runReceive(conn, record)
                                        }
                                        is Msg.Denied -> {
                                            endReason = m.reason
                                            endBy = m.by
                                        }
                                        is Msg.Withdrawn -> {
                                            endReason = m.reason
                                            endBy = m.by
                                        }
                                        null -> endReason = if (reply == null) Reasons.TIMEOUT else Reasons.CONNECTION_LOST
                                        else -> endReason = Reasons.PROTOCOL
                                    }
                                }
                            }
                        }
                        else -> Unit
                    }
                } finally {
                    timer.cancel()
                }
            }
        } finally {
            if (removeIncoming(session)) {
                emit(NodeEvent.OfferGone(session.localId, offer.offerId, endReason, endBy))
                publish()
            }
        }
    }

    /** Removes [session] unless a replacement has taken its local id (then the offer stays on screen). */
    private fun removeIncoming(session: IncomingSession): Boolean {
        val removed = synchronized(lock) { incoming.remove(session.localId, session) }
        if (removed) publish()
        return removed
    }

    private suspend fun runReceive(conn: Connection, record: TransferRecord) = coroutineScope {
        val context = IncomingContext(record.id, record.offerId, record.peer.deviceId, record.peer.name)
        var writer: ItemWriter? = null
        var meta: ItemMeta? = null
        var digest = Sha256.digest()
        var count = 0L
        val receivedNow = ArrayList<Int>()
        val seen = HashSet<Int>()
        conn.setReadTimeout(config.ioTimeoutMs)
        val watchdog = launch { watch(conn) }
        try {
            while (true) {
                if (record.userCancelled) throw LocalCancelException()
                val frame = conn.readFrame() ?: throw EOFException("sender closed the connection")
                if (frame is Frame.Data) {
                    val w = writer ?: throw ProtocolException("file data outside a file")
                    try {
                        w.write(frame.buffer, 0, frame.length)
                    } catch (e: IOException) {
                        throw LocalWriteException(e)
                    }
                    digest.update(frame.buffer, 0, frame.length)
                    count += frame.length
                    record.addBytes(frame.length.toLong(), clock.millis())
                    maybePublish(record)
                    continue
                }
                when (val m = Msg.decode((frame as Frame.Control).text)) {
                    is Msg.FileStart -> {
                        if (writer != null) throw ProtocolException("a file started before the previous one ended")
                        val i = m.meta.index
                        if (i >= record.itemCount || !seen.add(i) || i in record.completed) {
                            throw ProtocolException("unexpected item index $i")
                        }
                        writer = try {
                            sink.open(context, m.meta)
                        } catch (e: IOException) {
                            throw LocalWriteException(e)
                        }
                        meta = m.meta
                        digest = Sha256.digest()
                        count = 0L
                        record.currentItem = m.meta.name
                        publish()
                    }
                    is Msg.FileEnd -> {
                        val w = writer ?: throw ProtocolException("file_end without a file")
                        val mt = meta!!
                        if (m.index != mt.index) throw ProtocolException("file_end for the wrong item")
                        writer = null
                        meta = null
                        val failure = when {
                            count != m.size -> Reasons.SIZE_MISMATCH
                            Hex.encode(digest.digest()) != m.sha256 -> Reasons.CHECKSUM
                            else -> null
                        }
                        var item: ReceivedItem? = null
                        var reason = failure
                        if (failure == null) {
                            item = try {
                                w.commit()
                            } catch (e: IOException) {
                                reason = Reasons.WRITE_FAILED
                                null
                            }
                        }
                        if (item == null) {
                            w.abort()
                            record.itemsFailed++
                            conn.send(Msg.FileResult(mt.index, false, reason))
                        } else {
                            record.received.add(item)
                            record.completed.add(mt.index)
                            record.itemsDone++
                            receivedNow.add(mt.index)
                            conn.send(Msg.FileResult(mt.index, true, null))
                            emit(NodeEvent.ItemReceived(record.id, record.peer, item))
                        }
                        record.currentItem = null
                        publish()
                    }
                    is Msg.FileAbort -> {
                        val current = meta
                        when {
                            // The sender's file broke mid-way: drop what arrived so far.
                            current != null && current.index == m.index -> {
                                writer?.abort()
                                writer = null
                                meta = null
                            }
                            // The sender could not even open it: the item is skipped.
                            current == null && m.index < record.itemCount && m.index !in record.completed && seen.add(m.index) -> Unit
                            else -> throw ProtocolException("file_abort for item ${m.index}, which is not in progress")
                        }
                        record.itemsFailed++
                        record.currentItem = null
                        publish()
                    }
                    is Msg.Done -> {
                        if (writer != null) throw ProtocolException("done while a file is in progress")
                        conn.send(Msg.DoneAck(receivedNow))
                        break
                    }
                    is Msg.Cancel -> throw RemoteCancelledException(m.reason)
                    is Msg.Error -> throw RemoteErrorException(m.code, m.message)
                    else -> throw ProtocolException("unexpected '${m.type}' during a transfer")
                }
            }
            val state = when {
                record.itemsFailed == 0 -> TransferState.COMPLETED
                record.itemsDone > 0 -> TransferState.PARTIAL
                else -> TransferState.FAILED
            }
            finishTransfer(record, state, if (state == TransferState.COMPLETED) null else Reasons.SOME_FAILED, canRetry = false)
        } catch (e: CancellationException) {
            writer?.abort()
            finishTransfer(record, TransferState.CANCELLED, Reasons.CANCELLED, canRetry = false)
            throw e
        } catch (e: Exception) {
            writer?.abort()
            if (e is LocalWriteException) conn.trySend(Msg.Cancel(if (isNoSpace(e)) Reasons.STORAGE_FULL else Reasons.WRITE_FAILED))
            // We stopped while the sender was still streaming: let it read our cancel and hang up.
            if (e is LocalWriteException || record.userCancelled) drainUntilClosed(conn)
            val failure = classify(e, record)
            val canRetry = failure.state == TransferState.FAILED && record.retryEndpoint != null &&
                (failure.reason == Reasons.CONNECTION_LOST || failure.reason == Reasons.TIMEOUT)
            finishTransfer(record, failure.state, failure.reason, canRetry)
        } finally {
            watchdog.cancel()
        }
    }

    /** Resumes an interrupted incoming transfer; items already received are not sent again. */
    fun retry(transferId: String): Boolean {
        val r = synchronized(lock) { transfers[transferId] } ?: return false
        val endpoint = r.retryEndpoint
        if (r.direction != Direction.INCOMING || !r.canRetry || r.state == TransferState.ACTIVE || endpoint == null) return false
        r.restart(clock.millis())
        publish()
        scope.launch {
            try {
                val (conn, _) = connect(PeerTarget(r.peer.deviceId, r.peer.name, listOf(endpoint)), Purpose.CLAIM)
                try {
                    r.connection = conn
                    conn.setReadTimeout(config.handshakeTimeoutMs)
                    conn.send(Msg.Claim(r.offerId, r.completed.sorted()))
                    when (val m = conn.readMsg()) {
                        is Msg.Granted -> {
                            r.bytesTotal = m.totalBytes
                            runReceive(conn, r)
                        }
                        is Msg.Denied -> finishTransfer(r, TransferState.FAILED, m.reason, canRetry = false)
                        is Msg.Error -> finishTransfer(r, TransferState.FAILED, m.code, canRetry = false)
                        else -> finishTransfer(r, TransferState.FAILED, Reasons.PROTOCOL, canRetry = false)
                    }
                } finally {
                    conn.close()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                finishTransfer(r, TransferState.FAILED, Reasons.CONNECTION_LOST, canRetry = true)
            }
        }
        return true
    }

    fun cancelTransfer(transferId: String) {
        val r = synchronized(lock) { transfers[transferId] } ?: return
        if (r.state != TransferState.ACTIVE) return
        requestCancel(r, Reasons.USER)
    }

    /**
     * Stops a transfer from this side. The transfer loop notices the flag and the peer is told why.
     * The socket is closed only after the peer has had time to read that: closing a socket that
     * still holds unread data resets it, and the peer would see "connection lost" instead.
     */
    private fun requestCancel(r: TransferRecord, reason: String) {
        r.userCancelled = true
        val conn = r.connection ?: return
        conn.trySend(Msg.Cancel(reason))
        scope.launch {
            delay(HARD_CLOSE_MS)
            conn.close()
        }
    }

    /** Removes a finished transfer from [NodeSnapshot.transfers]. */
    fun dismissTransfer(transferId: String) {
        synchronized(lock) {
            val r = transfers[transferId] ?: return
            if (r.state == TransferState.ACTIVE) return
            transfers.remove(transferId)
        }
        publish()
    }

    // ------------------------------------------------------------------ pairing

    /** Starts pairing with a device. Returns the session id, or null if a pairing is already running. */
    fun pair(target: PeerTarget): String? {
        val current = synchronized(lock) { pairing }
        if (current != null) {
            // A request from another device that nobody here has answered must not stop the person
            // holding this phone from pairing (anyone on the network can send one): decline it.
            if (current.role != PairingRole.RESPONDER || current.localAccepted != null) return null
            current.localDecision.complete(false)
            current.connection?.close()
        }
        val sessionId = newId()
        scope.launch {
            if (current != null) withTimeoutOrNull(PAIRING_HANDOVER_MS) { while (synchronized(lock) { pairing } != null) delay(20) }
            val (conn, peer) = try {
                connect(target, Purpose.PAIR)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emit(NodeEvent.PairingFinished(sessionId, target.name, null, false, describe(e)))
                return@launch
            }
            try {
                runPairing(conn, peer, sessionId, PairingRole.INITIATOR)
            } finally {
                conn.close()
            }
        }
        return sessionId
    }

    /** The user's answer to "do the codes match?". */
    fun answerPairing(sessionId: String, accept: Boolean) {
        // Nobody can have compared a code that does not exist yet, so an early answer is ignored.
        val s = synchronized(lock) { pairing?.takeIf { it.sessionId == sessionId && it.code.isNotEmpty() } } ?: return
        s.localDecision.complete(accept)
    }

    fun unpair(deviceId: String): Boolean = trust.remove(deviceId)

    private suspend fun runPairing(conn: Connection, peer: PeerInfo, sessionId: String, role: PairingRole) {
        val session = PairingSession(sessionId, peer, role)
        val busy = synchronized(lock) {
            if (pairing != null) true else {
                pairing = session
                false
            }
        }
        if (busy) {
            conn.trySend(Msg.Error(Reasons.BUSY, "another pairing is in progress"))
            emit(NodeEvent.PairingFinished(sessionId, peer.name, peer, false, Reasons.BUSY))
            return
        }
        session.connection = conn
        var success = false
        var reason: String? = null
        try {
            // The code exists only after the nonce exchange, so nobody can predict it in advance.
            conn.setReadTimeout(config.handshakeTimeoutMs)
            session.code = withContext(Dispatchers.IO) { exchangeNonces(conn, peer, role) }
            publish()
            emit(NodeEvent.PairingRequested(session.view()))
            conn.setReadTimeout(0)
            withTimeout(config.pairingTimeoutMs) {
                conn.withPendingRead { pending ->
                    while (session.localAccepted == null || session.remoteAccepted == null) {
                        if (session.localAccepted == false || session.remoteAccepted == false) break
                        select<Unit> {
                            if (session.localAccepted == null) {
                                session.localDecision.onAwait { accepted ->
                                    session.localAccepted = accepted
                                    conn.send(Msg.PairDecision(accepted))
                                    publish()
                                }
                            }
                            if (session.remoteAccepted == null) {
                                pending.onAwait { result ->
                                    val m = result.getOrNull()
                                    session.remoteAccepted = (m as? Msg.PairDecision)?.accept ?: false
                                    if (m !is Msg.PairDecision) reason = Reasons.CONNECTION_LOST
                                    publish()
                                }
                            }
                        }
                    }
                    success = session.localAccepted == true && session.remoteAccepted == true
                    if (!success) {
                        if (session.localAccepted == null) conn.trySend(Msg.PairDecision(false))
                        if (reason == null) reason = if (session.localAccepted == false) "declined on this phone" else "declined on ${peer.name}"
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            conn.trySend(Msg.PairDecision(false))
            reason = Reasons.TIMEOUT
        } catch (e: CancellationException) {
            throw e
        } catch (e: PairingCheckFailedException) {
            conn.trySend(Msg.Error(Reasons.IDENTITY, "pairing data did not check out"))
            reason = Reasons.IDENTITY
            emit(NodeEvent.SecurityWarning(peer.deviceId, peer.name, "Pairing with ${peer.name} was stopped because its pairing data did not check out. Someone may be interfering with the connection."))
        } catch (e: Exception) {
            reason = describe(e)
        } finally {
            synchronized(lock) { if (pairing === session) pairing = null }
        }
        if (success) trust.add(PairedDevice(peer.deviceId, peer.name, peer.spkiSha256, wallClock.millis()))
        if (!success && role == PairingRole.RESPONDER) {
            // Whoever asked waits before asking again, so refusing a request actually stops it.
            val now = clock.millis()
            pairingCooldown.entries.removeIf { it.value <= now }
            pairingCooldown[conn.raw.inetAddress] = now + config.pairingCooldownMs
        }
        publish()
        emit(NodeEvent.PairingFinished(sessionId, peer.name, peer.copy(paired = success || peer.paired), success, if (success) null else reason))
    }

    /**
     * Commit-then-reveal exchange of one random nonce per side (see [Sas]). The initiator commits
     * before it sees the responder's nonce and reveals only after; the responder checks the
     * commitment. Returns the six digits both screens show.
     */
    private fun exchangeNonces(conn: Connection, peer: PeerInfo, role: PairingRole): String {
        val own = identity.spkiSha256
        val theirs = Hex.decode(peer.spkiSha256)
        val nonce = Sas.newNonce(secureRandom)
        return when (role) {
            PairingRole.INITIATOR -> {
                conn.send(Msg.PairCommit(Sas.commitment(own, theirs, nonce)))
                val responderNonce = conn.expect<Msg.PairNonce>().nonce
                conn.send(Msg.PairReveal(nonce))
                Sas.code(own, theirs, nonce, responderNonce)
            }
            PairingRole.RESPONDER -> {
                val commitment = conn.expect<Msg.PairCommit>().commitment
                conn.send(Msg.PairNonce(nonce))
                val initiatorNonce = conn.expect<Msg.PairReveal>().nonce
                if (!Sas.verify(commitment, theirs, own, initiatorNonce)) throw PairingCheckFailedException()
                Sas.code(theirs, own, initiatorNonce, nonce)
            }
        }
    }

    // ------------------------------------------------------------------ state

    private fun startTransfer(
        direction: Direction,
        peer: PeerInfo,
        offerId: String,
        label: String,
        itemCount: Int,
        bytesTotal: Long,
        conn: Connection,
    ): TransferRecord {
        val r = TransferRecord(newId(), direction, peer, offerId, label, itemCount, bytesTotal, clock.millis())
        r.connection = conn
        synchronized(lock) {
            transfers[r.id] = r
            val finished = transfers.values.filter { it.state != TransferState.ACTIVE }
            val excess = finished.size - config.keepFinishedTransfers
            if (excess > 0) finished.take(excess).forEach { transfers.remove(it.id) }
        }
        publish()
        emit(NodeEvent.TransferStarted(r.view()))
        return r
    }

    private fun finishTransfer(r: TransferRecord, state: TransferState, reason: String?, canRetry: Boolean) {
        r.state = state
        r.reason = reason
        r.canRetry = canRetry
        r.finish(clock.millis())
        r.currentItem = null
        r.connection = null
        publish()
        emit(NodeEvent.TransferFinished(r.view()))
    }

    private class Failure(val state: TransferState, val reason: String)

    private fun classify(e: Throwable, record: TransferRecord): Failure = when {
        record.userCancelled -> Failure(TransferState.CANCELLED, Reasons.USER)
        e is RemoteCancelledException -> Failure(TransferState.CANCELLED, e.reason)
        e is LocalWriteException -> Failure(TransferState.FAILED, if (isNoSpace(e)) Reasons.STORAGE_FULL else Reasons.WRITE_FAILED)
        e is RemoteErrorException -> Failure(TransferState.FAILED, e.code)
        e is ProtocolException -> Failure(TransferState.FAILED, Reasons.PROTOCOL)
        e is SocketTimeoutException || e is TimeoutCancellationException -> Failure(TransferState.FAILED, Reasons.TIMEOUT)
        else -> Failure(TransferState.FAILED, Reasons.CONNECTION_LOST)
    }

    private fun isNoSpace(e: Throwable): Boolean = generateSequence(e) { it.cause }.any {
        val m = it.message ?: return@any false
        m.contains("ENOSPC") || m.contains("No space left", ignoreCase = true) || m.contains("not enough space", ignoreCase = true)
    }

    private suspend fun watch(conn: Connection) {
        while (true) {
            delay(WATCHDOG_TICK_MS)
            if (clock.millis() - conn.lastActivityMs > config.ioTimeoutMs) {
                conn.close()
                return
            }
        }
    }

    private fun publish() {
        synchronized(lock) {
            _snapshot.value = NodeSnapshot(
                incomingOffers = incoming.values.map { it.view() },
                outgoing = outgoing?.view(),
                transfers = transfers.values.map { it.view() },
                pairing = pairing?.takeIf { it.code.isNotEmpty() }?.view(),
            )
        }
    }

    private fun maybePublish(r: TransferRecord) {
        val now = clock.millis()
        if (now - r.lastPublishMs >= config.progressIntervalMs) {
            r.lastPublishMs = now
            publish()
        }
    }

    private fun emit(event: NodeEvent) {
        _events.tryEmit(event)
    }

    private fun notice(message: String) = emit(NodeEvent.Notice(message))

    private fun describe(e: Throwable): String = e.message ?: e.javaClass.simpleName

    private fun newId(): String = UUID.randomUUID().toString()

    private fun closeQuietly(c: Closeable?) {
        try {
            c?.close()
        } catch (e: IOException) {
            // Closing is best effort.
        }
    }

    // ------------------------------------------------------------------ internals

    private class LocalWriteException(cause: IOException) : IOException(cause.message, cause)

    private class LocalCancelException : IOException("cancelled on this device")

    /** The responder's check of the initiator's commitment failed: an attack, or a broken peer. */
    private class PairingCheckFailedException : IOException("pairing data did not check out")

    /** Reads and discards until the peer closes, for at most [LINGER_MS]. */
    private fun drainUntilClosed(conn: Connection) {
        val deadline = clock.millis() + LINGER_MS
        val buf = ByteArray(16 * 1024)
        try {
            conn.socket.soTimeout = 100
            val input = conn.socket.inputStream
            while (clock.millis() < deadline) {
                try {
                    if (input.read(buf) < 0) return
                } catch (e: SocketTimeoutException) {
                    // Keep waiting for the peer to close.
                }
            }
        } catch (e: IOException) {
            // Closed or reset: either way the peer has gone.
        }
    }

    private sealed class LocalDecision {
        class Claim(val evidence: CatchEvidence?) : LocalDecision()
        object Ignore : LocalDecision()

        /** The sender offered the same grab again over a new connection, which takes this one's place. */
        object Superseded : LocalDecision()
    }

    private sealed class WaitResult {
        class Remote(val result: Result<Msg>) : WaitResult()
        class Local(val decision: LocalDecision) : WaitResult()
        class Gone(val withdrawal: OutgoingOffer.Withdrawal) : WaitResult()
        object TimedOut : WaitResult()
    }

    private inner class IncomingSession(
        val localId: String,
        val offer: Msg.Offer,
        val from: PeerInfo,
        val receivedAt: Long,
    ) {
        val decision = CompletableDeferred<LocalDecision>()

        @Volatile
        var state = IncomingOfferState.ARMED

        fun view() = IncomingOfferView(
            localId = localId,
            offerId = offer.offerId,
            from = from,
            itemCount = offer.itemCount,
            totalBytes = offer.totalBytes,
            kinds = offer.kinds.mapNotNull { FileKind.fromWire(it) },
            label = offer.label,
            thumbnail = offer.thumbnail,
            receivedAtMs = receivedAt,
            expiresAtMs = receivedAt + offer.ttlMs,
            state = state,
            hand = offer.hand,
            look = offer.look,
        )
    }

    private class PairingSession(val sessionId: String, val peer: PeerInfo, val role: PairingRole) {
        val localDecision = CompletableDeferred<Boolean>()

        /** Empty until the nonce exchange finishes; the session is not shown before that. */
        @Volatile
        var code: String = ""

        /** Closed to end the session at once when the person here starts a pairing of their own. */
        @Volatile
        var connection: Connection? = null

        @Volatile
        var localAccepted: Boolean? = null

        @Volatile
        var remoteAccepted: Boolean? = null

        fun view() = PairingView(sessionId, peer, code, role, localAccepted, remoteAccepted)
    }

    private class TransferRecord(
        val id: String,
        val direction: Direction,
        val peer: PeerInfo,
        val offerId: String,
        val label: String,
        val itemCount: Int,
        @Volatile var bytesTotal: Long,
        val startedAt: Long,
    ) {
        @Volatile var connection: Connection? = null
        @Volatile var itemsDone = 0
        @Volatile var itemsFailed = 0
        @Volatile var bytesDone = 0L
        @Volatile var bytesPerSecond = 0L
        @Volatile var state = TransferState.ACTIVE
        @Volatile var reason: String? = null
        @Volatile var finishedAt: Long? = null
        @Volatile var canRetry = false
        @Volatile var currentItem: String? = null
        @Volatile var userCancelled = false
        @Volatile var retryEndpoint: PeerEndpoint? = null
        @Volatile var lastPublishMs = 0L
        val received = CopyOnWriteArrayList<ReceivedItem>()
        val completed: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        private var runStartedAt = startedAt
        private var windowStart = startedAt
        private var windowBytes = 0L

        /** Live speed: a smoothed average over half-second windows, for the progress line and its estimate. */
        fun addBytes(n: Long, now: Long) {
            bytesDone += n
            windowBytes += n
            val dt = now - windowStart
            if (dt >= 500) {
                val instant = windowBytes * 1000 / dt
                bytesPerSecond = if (bytesPerSecond == 0L) instant else (bytesPerSecond * 6 + instant * 4) / 10
                windowStart = now
                windowBytes = 0
            }
        }

        /** A finished transfer reports its true average, even one too quick for a single speed window. */
        fun finish(now: Long) {
            finishedAt = now
            if (bytesDone > 0) bytesPerSecond = bytesDone * 1000 / maxOf(1L, now - runStartedAt)
        }

        fun restart(now: Long) {
            state = TransferState.ACTIVE
            canRetry = false
            reason = null
            finishedAt = null
            userCancelled = false
            bytesDone = 0
            itemsFailed = 0
            bytesPerSecond = 0
            runStartedAt = now
            windowStart = now
            windowBytes = 0
        }

        fun view() = TransferView(
            transferId = id,
            direction = direction,
            peer = peer,
            offerId = offerId,
            label = label,
            itemCount = itemCount,
            itemsDone = itemsDone,
            itemsFailed = itemsFailed,
            bytesDone = bytesDone,
            bytesTotal = bytesTotal,
            bytesPerSecond = bytesPerSecond,
            state = state,
            reason = reason,
            received = received.toList(),
            currentItemName = currentItem,
            startedAtMs = startedAt,
            finishedAtMs = finishedAt,
            canRetry = canRetry,
        )
    }

    /** How one delivery attempt of a grab to a device ended. */
    private enum class Delivery { ANSWERED, AGAIN }

    private companion object {
        const val OFFER_GRACE_MS = 2_000L
        const val WATCHDOG_TICK_MS = 1_000L
        const val LINGER_MS = 1_000L
        const val HARD_CLOSE_MS = 1_500L

        /** Pauses between delivery attempts to a device that could not be reached; the last one repeats. */
        val OFFER_RETRY_MS = longArrayOf(500L, 1_000L, 2_000L, 3_000L)

        /** How long a pairing started here waits for a declined request from elsewhere to clear. */
        const val PAIRING_HANDOVER_MS = 3_000L
    }
}
