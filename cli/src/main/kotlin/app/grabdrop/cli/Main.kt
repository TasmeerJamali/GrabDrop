package app.grabdrop.cli

import app.grabdrop.core.files.MimeTypes
import app.grabdrop.core.json.Json
import app.grabdrop.core.node.Direction
import app.grabdrop.core.node.GrabDropNode
import app.grabdrop.core.node.NodeConfig
import app.grabdrop.core.node.NodeEvent
import app.grabdrop.core.node.OutgoingState
import app.grabdrop.core.node.PeerTarget
import app.grabdrop.core.node.TransferState
import app.grabdrop.core.node.Visibility
import app.grabdrop.core.peers.Beacon
import app.grabdrop.core.peers.PeerEndpoint
import app.grabdrop.core.security.Fingerprints
import app.grabdrop.core.security.NodeIdentity
import app.grabdrop.core.security.Sas
import app.grabdrop.core.transfer.DirectorySink
import app.grabdrop.core.transfer.FileItem
import app.grabdrop.core.transfer.TextItem
import app.grabdrop.core.trust.TrustStore
import java.io.File
import java.math.BigInteger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

/** The beacon port phones listen and announce on (BeaconDiscovery.PORT in the app). */
internal const val BEACON_PORT = 47361

/**
 * A phone heard announcing itself (every 2 s) is answered at most this often. Phones drop a device
 * 9 s after last hearing it, so a reply every 3 to 4 s keeps this computer listed on a phone that
 * misses every one of its broadcasts, with room for a lost reply.
 */
private const val REPLY_COOLDOWN_MS = 3_000L

private val LIMITED_BROADCAST: InetAddress = InetAddress.getByAddress(byteArrayOf(-1, -1, -1, -1))

/**
 * Where a beacon goes: the broadcast address of every network this computer is on, plus the
 * limited broadcast. A broadcast to 255.255.255.255 leaves on one adapter only (the one with the
 * best route), so a computer with Ethernet and Wi-Fi both connected reaches only one of them that way.
 */
internal fun beaconTargets(interfaces: List<NetworkInterface> = try {
    NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
} catch (e: Exception) {
    emptyList()
}): Set<InetAddress> {
    val targets = LinkedHashSet<InetAddress>()
    for (nif in interfaces) {
        val usable = try {
            nif.isUp && !nif.isLoopback
        } catch (e: Exception) {
            false
        }
        if (!usable) continue
        for (a in nif.interfaceAddresses) a.broadcast?.let { targets.add(it) }
    }
    targets.add(LIMITED_BROADCAST)
    return targets
}

private const val USAGE = """GrabDrop desktop companion

  grabdrop serve  [--dir DIR] [--port N] [--name NAME] [--everyone] [--auto-claim-ms N] [--auto-pair] [--no-beacons] [--state DIR]
      Receive drops from phones into DIR (default ./GrabDrop). With --auto-claim-ms the computer catches
      every offer after N ms; otherwise press Enter to catch the newest one. A phone asking to pair
      shows a code here to confirm with y (or every request is accepted with --auto-pair).

  grabdrop send   --to HOST:PORT [--name NAME] [--everyone] [--text TEXT] [--ttl-ms N] [--state DIR] FILE|FOLDER...
      Offer files (or --text) to the phone at HOST:PORT, wait until it is caught, then send.

  grabdrop pair   --to HOST:PORT [--name NAME] [--yes] [--state DIR]
      Pair with a phone. Both screens show the same 6-digit code; confirm on both.

  grabdrop probe  --to HOST:PORT
      Show which GrabDrop device answers at an address.

  Beaming: no network, no Bluetooth, nothing but a screen and a camera.

  grabdrop beam   [--cell PX] [--fps N] [--seconds N] [--no-listen] [--private] FILE...
      This computer's screen beams the FILEs, in one beam, to a phone's camera (GrabDrop > Catch beam). The phone answers
      with a chime; heard on this computer's microphone, the window closes (nothing is recorded). --private seals it for
      the phone that answers with its key (chimed), so a camera filming the screen gets nothing.

  grabdrop beam-read [--out DIR] [--quiet] [--key SECRET] [--offers] (PICTURE|FOLDER... | --raw WxH)
      Catch a beam from pictures in name order, or from raw RGB frames on standard input, e.g. a webcam:
      ffmpeg -f dshow -i video="CAMERA" -s 1280x720 -f rawvideo -pix_fmt rgb24 - | grabdrop beam-read --raw 1280x720
      Once caught, a chime tells the phone (not with --quiet). A private beam is opened with this computer's one-time key,
      chimed to the beaming phone (--key: a fixed key in hex, for tests).

  grabdrop beam-frames [--width W] [--height H] [--cell PX] [--frames N] [--out DIR] [--for PUBLIC] FILE...
      The frames a phone with a WxH screen shows while it beams the FILEs, as numbered PNGs. --for seals them for that
      public key (hex), as a private beam is once the catching side's key is heard.

  grabdrop beam-key-frame --key SECRET [--width W] [--height H] [--out FILE]
      The frame a phone shows face up under a beaming one: its key by light, for that phone's front camera.

State (identity and paired devices) lives in --state, default ~/.grabdrop. Events print as JSON lines.
"""

fun main(args: Array<String>) {
    if (args.isEmpty() || args[0] in setOf("-h", "--help", "help")) {
        print(USAGE)
        return
    }
    val opts = Options.parse(args.drop(1))
    val code = try {
        when (args[0]) {
            "serve" -> Cli(opts).serve()
            "send" -> Cli(opts).send()
            "pair" -> Cli(opts).pair()
            "probe" -> Cli(opts).probe()
            "beam" -> BeamCommands.window(opts)
            "beam-read" -> BeamCommands.read(opts)
            "beam-frames" -> BeamCommands.frames(opts)
            "beam-key-frame" -> BeamCommands.keyFrame(opts)
            else -> {
                System.err.println("Unknown command '${args[0]}'.\n\n$USAGE")
                2
            }
        }
    } catch (e: UsageException) {
        System.err.println("${e.message}\n\n$USAGE")
        2
    }
    exitProcess(code)
}

class UsageException(message: String) : RuntimeException(message)

class Options(private val values: Map<String, String>, private val flags: Set<String>, val positional: List<String>) {
    fun string(name: String): String? = values[name]
    fun int(name: String, default: Int): Int = values[name]?.let { it.toIntOrNull() ?: throw UsageException("--$name must be a number") } ?: default
    fun long(name: String, default: Long): Long = values[name]?.let { it.toLongOrNull() ?: throw UsageException("--$name must be a number") } ?: default
    fun flag(name: String): Boolean = name in flags

    companion object {
        private val withValue = setOf(
            "dir", "port", "name", "auto-claim-ms", "to", "text", "ttl-ms", "state",
            "out", "width", "height", "cell", "frames", "stream", "raw", "fps", "seconds", "key", "for",
        )

        fun parse(args: List<String>): Options {
            val values = HashMap<String, String>()
            val flags = HashSet<String>()
            val positional = ArrayList<String>()
            var i = 0
            while (i < args.size) {
                val a = args[i]
                if (a.startsWith("--")) {
                    val name = a.removePrefix("--")
                    if (name in withValue) {
                        values[name] = args.getOrNull(i + 1) ?: throw UsageException("--$name needs a value")
                        i += 2
                        continue
                    }
                    flags.add(name)
                } else {
                    positional.add(a)
                }
                i++
            }
            return Options(values, flags, positional)
        }
    }
}

/** Identity and paired devices persisted between runs. */
class State(private val dir: File) {
    private val keystoreFile = File(dir, "identity.p12")
    private val trustFile = File(dir, "trust.json")

    init {
        dir.mkdirs()
    }

    fun identity(): NodeIdentity {
        // The PKCS12 password protects nothing on its own; keep this folder private like an SSH key.
        val password = "grabdrop".toCharArray()
        val ks = KeyStore.getInstance("PKCS12")
        if (keystoreFile.isFile) {
            keystoreFile.inputStream().use { ks.load(it, password) }
            val key = ks.getKey("grabdrop", password) as PrivateKey
            return NodeIdentity(key, ks.getCertificate("grabdrop") as X509Certificate)
        }
        val kpg = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val kp = kpg.generateKeyPair()
        val now = System.currentTimeMillis()
        val subject = X500Name("CN=GrabDrop desktop")
        val cert = JcaX509CertificateConverter().getCertificate(
            JcaX509v3CertificateBuilder(subject, BigInteger.valueOf(now), Date(now - 86_400_000L), Date(now + 30L * 365 * 86_400_000L), subject, kp.public)
                .build(JcaContentSignerBuilder("SHA256withECDSA").build(kp.private)),
        )
        ks.load(null, password)
        ks.setKeyEntry("grabdrop", kp.private, password, arrayOf(cert))
        keystoreFile.outputStream().use { ks.store(it, password) }
        return NodeIdentity(kp.private, cert)
    }

    fun trust(): TrustStore {
        val initial = if (trustFile.isFile) TrustStore.decode(trustFile.readText()) else emptyList()
        return TrustStore(initial) { list ->
            val tmp = File(dir, "trust.json.tmp")
            tmp.writeText(TrustStore.encode(list))
            if (!tmp.renameTo(trustFile)) {
                trustFile.delete()
                tmp.renameTo(trustFile)
            }
        }
    }
}

class Cli(private val opts: Options) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateDir = File(opts.string("state") ?: (System.getProperty("user.home") + File.separator + ".grabdrop"))
    private val name = opts.string("name") ?: (runCatching { InetAddress.getLocalHost().hostName }.getOrNull() ?: "Computer")

    private fun emit(event: String, fields: Map<String, Any?>) {
        println(Json.stringify(LinkedHashMap<String, Any?>().apply { put("event", event); putAll(fields) }))
        System.out.flush()
    }

    private fun target(): PeerTarget {
        val raw = opts.string("to") ?: throw UsageException("--to HOST:PORT is required")
        val host = raw.substringBeforeLast(':')
        val port = raw.substringAfterLast(':').toIntOrNull() ?: throw UsageException("--to must look like 192.168.1.20:47362")
        return PeerTarget(null, raw, listOf(PeerEndpoint(host.removePrefix("[").removeSuffix("]"), port)))
    }

    private fun node(state: State, sinkDir: File, port: Int): GrabDropNode {
        val node = GrabDropNode(
            identity = state.identity(),
            trust = state.trust(),
            sink = DirectorySink(sinkDir),
            parentScope = scope,
            deviceName = { name },
            config = NodeConfig(appVersion = "cli-1.0.0", preferredPort = port),
        )
        node.visibility = if (opts.flag("everyone")) Visibility.EVERYONE else Visibility.PAIRED_ONLY
        return node
    }

    private fun logEvents(node: GrabDropNode, onEvent: (NodeEvent) -> Unit = {}) {
        scope.launch {
            node.events.collect { e ->
                when (e) {
                    is NodeEvent.OfferArrived -> emit("offer", mapOf("from" to e.offer.from.name, "label" to e.offer.label, "items" to e.offer.itemCount, "bytes" to e.offer.totalBytes, "id" to e.offer.localId))
                    is NodeEvent.OfferGone -> emit("offer_gone", mapOf("reason" to e.reason, "by" to e.by))
                    is NodeEvent.ItemReceived -> emit("item", mapOf("name" to e.item.displayName, "mime" to e.item.mime, "kind" to e.item.kind.wire, "size" to e.item.size, "path" to e.item.location, "text" to e.item.text))
                    is NodeEvent.TransferStarted -> emit("transfer_started", mapOf("direction" to e.transfer.direction.name, "peer" to e.transfer.peer.name, "items" to e.transfer.itemCount))
                    is NodeEvent.TransferFinished -> emit("transfer_finished", mapOf("direction" to e.transfer.direction.name, "peer" to e.transfer.peer.name, "state" to e.transfer.state.name, "done" to e.transfer.itemsDone, "failed" to e.transfer.itemsFailed, "bytes" to e.transfer.bytesDone, "reason" to e.transfer.reason))
                    is NodeEvent.OutgoingUpdated -> emit("outgoing", mapOf("state" to e.offer.state.name, "reached" to e.offer.reached.map { it.name }, "declined" to e.offer.declined.map { "${it.name}:${it.reason}" }, "claimedBy" to e.offer.claimedBy?.name))
                    is NodeEvent.PairingRequested -> emit("pairing", mapOf("peer" to e.pairing.peer.name, "code" to Sas.display(e.pairing.code), "role" to e.pairing.role.name))
                    is NodeEvent.PairingFinished -> emit("pairing_finished", mapOf("peer" to e.peerName, "success" to e.success, "reason" to e.reason))
                    is NodeEvent.SecurityWarning -> emit("warning", mapOf("peer" to e.name, "message" to e.message))
                    is NodeEvent.PeerContact, is NodeEvent.Notice -> Unit
                }
                onEvent(e)
            }
        }
    }

    fun serve(): Int {
        val state = State(stateDir)
        val dir = File(opts.string("dir") ?: "GrabDrop").absoluteFile
        val node = node(state, dir, opts.int("port", 47362))
        val autoClaimMs = opts.long("auto-claim-ms", -1)
        val autoPair = opts.flag("auto-pair")
        // A pairing request waiting for the person at the keyboard to compare codes.
        val pendingPairing = AtomicReference<String?>(null)
        logEvents(node) { e ->
            when (e) {
                is NodeEvent.OfferArrived -> if (autoClaimMs >= 0) scope.launch {
                    delay(autoClaimMs)
                    node.claim(e.offer.localId)
                }
                is NodeEvent.PairingRequested -> if (autoPair) {
                    node.answerPairing(e.pairing.sessionId, true)
                } else {
                    pendingPairing.set(e.pairing.sessionId)
                    System.err.println("${e.pairing.peer.name} wants to pair. Does it show ${Sas.display(e.pairing.code)}? Type y and press Enter if it does, anything else to refuse.")
                }
                is NodeEvent.PairingFinished -> pendingPairing.set(null)
                else -> Unit
            }
        }
        val port = node.start()
        val wanted = opts.int("port", 47362)
        if (port != wanted) {
            if (opts.string("port") != null) {
                // An explicit --port is a promise to whoever typed the address into a phone; never move silently.
                node.stop()
                System.err.println("Port $wanted is already in use (is another GrabDrop running?). Stop it or choose another --port.")
                return 1
            }
            System.err.println("Port $wanted is in use, so this computer receives on port $port instead.")
        }
        val id = state.identity()
        emit("ready", mapOf("name" to name, "deviceId" to id.deviceId, "port" to port, "dir" to dir.path, "key" to Fingerprints.grouped(id.spkiSha256).take(39)))
        System.err.println("GrabDrop: receiving as \"$name\" on port $port into $dir")
        if (!opts.flag("no-beacons")) beacons(id.deviceId, port, node)
        if (autoClaimMs < 0) System.err.println("Press Enter to catch the newest offer, or Ctrl+C to stop.")
        if (autoClaimMs < 0 || !autoPair) {
            // One reader for the keyboard: a line answers a waiting pairing request first, otherwise
            // (when offers are caught by hand) it catches the newest offer.
            while (true) {
                val line = readLine() ?: break
                val pairing = pendingPairing.getAndSet(null)
                when {
                    pairing != null -> node.answerPairing(pairing, line.trim().lowercase() in setOf("y", "yes"))
                    autoClaimMs < 0 -> if (!node.claimLatest()) System.err.println("Nothing is being offered right now.")
                }
            }
        }
        runBlocking { while (true) delay(60_000) }
        return 0
    }

    /**
     * Makes this computer findable by phones on the same network, the way the app does: a beacon every
     * 2 s to every network the computer is on (a broadcast to 255.255.255.255 leaves on one adapter
     * only), and a direct reply to each phone heard announcing itself. Phones dozing between Wi-Fi
     * beacons often miss broadcasts but not a packet addressed to them (found with a real phone, Nov 11).
     */
    private fun beacons(deviceId: String, port: Int, node: GrabDropNode) {
        val socket = try {
            DatagramSocket(null).apply { reuseAddress = true; broadcast = true; bind(InetSocketAddress(BEACON_PORT)) }
        } catch (e: Exception) {
            // Another program holds the beacon port: announce from any port (phones are then not answered).
            try {
                DatagramSocket(null).apply { reuseAddress = true; broadcast = true; bind(InetSocketAddress(0)) }
            } catch (e2: Exception) {
                System.err.println("Beacons unavailable: ${e2.message}")
                return
            }
        }
        val own = { Beacon(deviceId, name, port, node.visibility == Visibility.EVERYONE, node.visibility == Visibility.RECEIVING_OFF).encode() }
        scope.launch(Dispatchers.IO) {
            while (true) {
                val b = own()
                for (to in beaconTargets()) {
                    try {
                        socket.send(DatagramPacket(b, b.size, to, BEACON_PORT))
                    } catch (e: Exception) {
                        // No route on that network right now; the next round tries again.
                    }
                }
                delay(2_000)
            }
        }
        if (socket.localPort != BEACON_PORT) return
        scope.launch(Dispatchers.IO) {
            val answered = HashMap<String, Long>()
            val buf = ByteArray(512)
            while (!socket.isClosed) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                } catch (e: Exception) {
                    if (socket.isClosed) return@launch
                    continue
                }
                val heard = Beacon.decode(packet.data, packet.length) ?: continue
                if (heard.deviceId == deviceId) continue // our own broadcast, looped back
                val now = System.currentTimeMillis()
                val last = answered[heard.deviceId]
                if (last != null && now - last < REPLY_COOLDOWN_MS) continue
                answered[heard.deviceId] = now
                if (last == null) emit("phone_heard", mapOf("name" to heard.name, "address" to packet.address.hostAddress))
                val b = own()
                try {
                    socket.send(DatagramPacket(b, b.size, packet.address, BEACON_PORT))
                } catch (e: Exception) {
                    // That phone just left the network.
                }
            }
        }
    }

    fun send(): Int {
        val state = State(stateDir)
        val text = opts.string("text")
        // A folder argument sends every file inside it, so names come straight from the file system.
        val files = opts.positional.map { File(it) }.flatMap { f ->
            if (f.isDirectory) f.walkTopDown().filter { it.isFile }.sortedBy { it.path }.toList() else listOf(f)
        }
        if (files.isEmpty() && text == null) throw UsageException("give at least one FILE or --text")
        files.firstOrNull { !it.isFile }?.let { throw UsageException("not a file: $it") }
        val items = files.map { FileItem(it) } + listOfNotNull(text?.let { TextItem(it) })
        val node = node(state, File(stateDir, "inbox"), 0)
        val finished = CompletableDeferred<Int>()
        logEvents(node) { e ->
            when {
                e is NodeEvent.TransferFinished && e.transfer.direction == Direction.OUTGOING ->
                    finished.complete(if (e.transfer.state == TransferState.COMPLETED) 0 else 1)
                e is NodeEvent.OutgoingUpdated && e.offer.state in setOf(OutgoingState.EXPIRED, OutgoingState.CANCELLED) -> finished.complete(3)
                e is NodeEvent.OutgoingUpdated && e.offer.state == OutgoingState.BROADCASTING && e.offer.reached.isEmpty() && e.offer.declined.isNotEmpty() -> finished.complete(4)
            }
        }
        node.start()
        val kinds = items.map { MimeTypes.kindOf(it.mime, it.name) }.distinct()
        val label = if (items.size == 1) items[0].name else "${items.size} files"
        node.grab(items, label, kinds, null, listOf(target()), opts.long("ttl-ms", 60_000))
        System.err.println("Offered $label. Catch it on the phone.")
        val code = runBlocking { withTimeoutOrNull(opts.long("ttl-ms", 60_000) + 600_000) { finished.await() } } ?: 5
        node.stop()
        return code
    }

    fun pair(): Int {
        val state = State(stateDir)
        val node = node(state, File(stateDir, "inbox"), 0)
        val done = CompletableDeferred<Boolean>()
        logEvents(node) { e ->
            when (e) {
                is NodeEvent.PairingRequested -> {
                    System.err.println("Code: ${Sas.display(e.pairing.code)}  (it must match the phone)")
                    val yes = opts.flag("yes") || run {
                        System.err.print("Do the codes match? [y/N] ")
                        readLine()?.trim()?.lowercase() == "y"
                    }
                    node.answerPairing(e.pairing.sessionId, yes)
                }
                is NodeEvent.PairingFinished -> done.complete(e.success)
                else -> Unit
            }
        }
        node.start()
        node.pair(target()) ?: return 1
        val ok = runBlocking { withTimeoutOrNull(120_000) { done.await() } } ?: false
        node.stop()
        return if (ok) 0 else 1
    }

    fun probe(): Int {
        val state = State(stateDir)
        val node = node(state, File(stateDir, "inbox"), 0)
        node.start()
        val t = target()
        return try {
            val info = runBlocking { node.probe(t.endpoints.single()) }
            emit("probe", mapOf("name" to info.name, "deviceId" to info.deviceId, "port" to info.serverPort, "paired" to info.paired, "key" to info.spkiSha256))
            0
        } catch (e: Exception) {
            emit("probe_failed", mapOf("error" to (e.message ?: e.javaClass.simpleName)))
            1
        } finally {
            node.stop()
        }
    }

}
