package app.grabdrop.net.direct

/**
 * The pure half of GrabDrop's direct link: two phones with no Wi-Fi network in common (no router, no
 * hotspot, no internet, no Bluetooth) find each other over Wi-Fi Direct and one of them opens a small
 * Wi-Fi of its own for the other to join. Then GrabDrop runs over it exactly as over any Wi-Fi: the
 * same beacons, the same TLS connections, the same pairing.
 *
 * The Android half ([DirectLink]) feeds this what Wi-Fi Direct reports and does what it decides.
 */

/** The group a phone opens: a name and passphrase anyone can work out from its device id. */
data class DirectCredentials(val networkName: String, val passphrase: String) {
    companion object {
        /**
         * Public on purpose: the group is only the wire, like a café's Wi-Fi with its password on the
         * wall. Who may send to whom is still decided by pairing, and everything on it is TLS, so a
         * stranger who joins learns what one on a shared Wi-Fi would: that a GrabDrop phone is there.
         * Wi-Fi Direct names start with "DIRECT-" and two letters; passphrases are 8 to 63 characters.
         */
        fun forOwner(deviceId: String): DirectCredentials {
            require(deviceId.length == 16 && deviceId.all { it in '0'..'9' || it in 'a'..'f' }) { "a device id is 16 lowercase hex digits" }
            return DirectCredentials("DIRECT-gd-GrabDrop-" + deviceId.take(8), "grabdrop-$deviceId")
        }
    }
}

/**
 * What a phone says about itself in its Wi-Fi Direct service record (DNS-SD TXT), readable before
 * any connection: its device id, and whose group it is in ([groupOf]: its own when it owns one, the
 * owner's when it has joined one, none otherwise). A phone that hears any member of a group can join
 * that group, even when its owner, busy on its own channel, cannot be heard.
 */
data class DirectAd(val deviceId: String, val groupOf: String?) {
    val groupOpen: Boolean get() = groupOf == deviceId

    fun toTxt(): Map<String, String> = buildMap {
        put("v", "1")
        put("id", deviceId)
        put("g", if (groupOpen) "1" else "0")
        if (groupOf != null) put("o", groupOf)
    }

    companion object {
        const val SERVICE_TYPE = "_grabdrop._tcp"

        /** Null for anything that is not a GrabDrop record of this version (another app's, a newer format). */
        fun fromTxt(txt: Map<String, String>?): DirectAd? {
            if (txt == null || txt["v"] != "1") return null
            val id = txt["id"]?.takeIf(::isDeviceId) ?: return null
            val open = when (txt["g"]) {
                "1" -> true
                "0" -> false
                else -> return null
            }
            val of = txt["o"]
            if (of != null && !isDeviceId(of)) return null
            // "g" says whether it owns a group; "o" whose group it is in. They must agree.
            if (open && of != null && of != id) return null
            return DirectAd(id, if (open) id else of?.takeIf { it != id })
        }

        private fun isDeviceId(s: String): Boolean = s.length == 16 && s.all { c -> c in '0'..'9' || c in 'a'..'f' }
    }
}

/** Wi-Fi Direct's addresses: Android gives every group 192.168.49.0/24, its owner 192.168.49.1. */
object DirectRanges {
    fun isDirect(host: String): Boolean {
        val parts = host.split('.')
        return parts.size == 4 && parts[0] == "192" && parts[1] == "168" && parts[2] == "49" && parts[3].toIntOrNull() in 0..255
    }
}

/** A GrabDrop phone heard over Wi-Fi Direct, and whose group it said it was in. */
data class DirectPeer(val deviceId: String, val groupOf: String?, val seenAtMs: Long) {
    val groupOpen: Boolean get() = groupOf == deviceId
}

enum class LinkPhase { IDLE, CREATING, OWNER, JOINING, CLIENT }

/** Where this phone's direct link stands; [ownerId] is whose group it is in (or joining); [clients] for an owner. */
data class LinkState(val phase: LinkPhase, val ownerId: String? = null, val sinceMs: Long = 0, val clients: Int = 0)

sealed interface DirectAction {
    data object Wait : DirectAction

    /** Open this phone's own group. */
    data class Create(val credentials: DirectCredentials) : DirectAction

    /** Join [ownerId]'s group. */
    data class Join(val ownerId: String, val credentials: DirectCredentials) : DirectAction

    /** Close or leave the group (or stop trying to). */
    data object Leave : DirectAction
}


/** What kind of attempt failed (see [DirectPolicy.failed]). */
enum class Attempt { CREATE, JOIN }

/**
 * Decides, every couple of seconds, what the direct link should do.
 *
 * One phone leads: the smallest device id among this phone and the phones it wants. The leader opens
 * its group; every other phone joins the leader's group by its name and passphrase, which follow from
 * the leader's id, so a phone never has to hear that the group is open (a group owner busy on its own
 * channel may not answer service discovery at all): it tries, and tries again with backoff until the
 * group is there. A group heard open is joined first, whoever owns it. A leader that cannot open (three
 * failed opens), or whose group cannot be joined (three failed joins), is passed over for a while, so
 * the next phone leads. Only phones [wanted] count: paired ones not reachable over a shared Wi-Fi (or
 * any GrabDrop phone while pairing is open).
 *
 * An open group stays while anyone is in it or a transfer runs; empty, it gives way to a smaller-id
 * phone's open group, and closes [idleMs] after it opened or its last member left, then is not opened
 * again for [reopenMs] (and if wanted phones were around and none joined, that counts as a failed open). A member leaves once the owner has not been wanted for [leaveGraceMs] (both are on a
 * shared Wi-Fi now, say). Every timing is a constructor argument so tests can run it on a fake clock.
 */
class DirectPolicy(
    private val selfId: String,
    /** A phone not heard for this long is gone. */
    private val freshMs: Long = 90_000,
    private val createTimeoutMs: Long = 20_000,
    private val joinTimeoutMs: Long = 30_000,
    private val idleMs: Long = 90_000,
    private val reopenMs: Long = 60_000,
    private val leaveGraceMs: Long = 30_000,
    /** After a failed attempt, the next waits this long (doubling, up to [maxBackoffMs]). */
    private val backoffMs: Long = 3_000,
    private val maxBackoffMs: Long = 20_000,
    /** Failed attempts at one leader before it is passed over, and for how long. */
    private val strikes: Int = 3,
    private val passOverMs: Long = 120_000,
) {
    private var notBefore = 0L
    private var failures = 0
    private var reopenNotBefore = 0L
    private var lastMemberAt: Long? = null
    private var unwantedSince: Long? = null
    private val strikesAgainst = HashMap<String, Int>()
    private val passedOver = HashMap<String, Long>()
    private var tryNext = false
    /** Times this phone's group closed with wanted phones around and nobody in it. */
    private var emptyCloses = 0

    /** A create or join that failed or was given up; [leader] is whose group it was. */
    fun failed(now: Long, attempt: Attempt, leader: String?) {
        failures++
        notBefore = now + minOf(maxBackoffMs, backoffMs shl minOf(failures - 1, 10))
        val who = (if (attempt == Attempt.CREATE) selfId else leader) ?: return
        val n = (strikesAgainst[who] ?: 0) + 1
        if (n >= strikes) {
            strikesAgainst.remove(who)
            passedOver[who] = now + passOverMs
        } else {
            strikesAgainst[who] = n
        }
    }

    /** A group came up: attempts start afresh. */
    fun succeeded() {
        failures = 0
        notBefore = 0
        strikesAgainst.clear()
    }

    /** Someone joined this phone's group: it was reachable after all. */
    private fun joined() {
        emptyCloses = 0
        strikesAgainst.remove(selfId)
    }

    private fun passedOver(id: String, now: Long): Boolean = (passedOver[id] ?: 0L) > now

    fun decide(now: Long, link: LinkState, peers: Collection<DirectPeer>, wanted: (String) -> Boolean, busy: Boolean = false): DirectAction {
        val fresh = peers.filter { now - it.seenAtMs <= freshMs && it.deviceId != selfId && wanted(it.deviceId) }
        return when (link.phase) {
            LinkPhase.IDLE -> idle(now, fresh)
            LinkPhase.CREATING -> if (now - link.sinceMs > createTimeoutMs) DirectAction.Leave else DirectAction.Wait
            LinkPhase.JOINING -> if (now - link.sinceMs > joinTimeoutMs) DirectAction.Leave else DirectAction.Wait
            LinkPhase.CLIENT -> client(now, link, wanted, busy)
            LinkPhase.OWNER -> owner(now, link, fresh, busy)
        }
    }

    private fun idle(now: Long, fresh: List<DirectPeer>): DirectAction {
        lastMemberAt = null
        unwantedSince = null
        if (fresh.isEmpty() || now < notBefore) return DirectAction.Wait
        // A group heard of, from its owner or any member: joined first, whoever owns it.
        val group = fresh.mapNotNull { it.groupOf }.filter { it != selfId && !passedOver(it, now) }.minOrNull()
        if (group != null) return DirectAction.Join(group, DirectCredentials.forOwner(group))
        val candidates = (fresh.map { it.deviceId } + selfId).filter { !passedOver(it, now) }.sorted()
        val leader = candidates.firstOrNull()
            ?: return DirectAction.Wait  // everyone passed over, this phone included: wait it out
        if (leader != selfId) return DirectAction.Join(leader, DirectCredentials.forOwner(leader))
        if (now < reopenNotBefore) return DirectAction.Wait
        // This phone leads but its group has failed before (an open that failed, or a group nobody
        // joined): every other turn it tries the next phone's group instead, in case that one opened
        // and cannot be heard.
        val next = candidates.getOrNull(1)
        if (next != null && emptyCloses > 0) {
            tryNext = !tryNext
            if (tryNext) return DirectAction.Join(next, DirectCredentials.forOwner(next))
        }
        return DirectAction.Create(DirectCredentials.forOwner(selfId))
    }

    private fun client(now: Long, link: LinkState, wanted: (String) -> Boolean, busy: Boolean): DirectAction {
        val owner = link.ownerId
        if (owner == null || wanted(owner)) {
            unwantedSince = null
            return DirectAction.Wait
        }
        val since = unwantedSince ?: now.also { unwantedSince = it }
        return if (now - since >= leaveGraceMs && !busy) DirectAction.Leave else DirectAction.Wait
    }

    private fun owner(now: Long, link: LinkState, fresh: List<DirectPeer>, busy: Boolean): DirectAction {
        if (link.clients > 0) {
            if (lastMemberAt == null) joined()
            lastMemberAt = now
            return DirectAction.Wait
        }
        if (busy) return DirectAction.Wait
        // Two groups opened at once: the empty one of the larger id gives way.
        if (fresh.any { val g = it.groupOf; g != null && g < selfId && !passedOver(g, now) }) return DirectAction.Leave
        val idleSince = maxOf(link.sinceMs, lastMemberAt ?: link.sinceMs)
        if (now - idleSince < idleMs) return DirectAction.Wait
        reopenNotBefore = now + reopenMs
        // Wanted phones were around and none joined: this group may be out of their reach (a band one
        // of them lacks, say). A strike against leading, so after a few the next phone leads instead.
        if (fresh.isNotEmpty()) {
            emptyCloses++
            failed(now, Attempt.CREATE, null)
        }
        return DirectAction.Leave
    }
}
