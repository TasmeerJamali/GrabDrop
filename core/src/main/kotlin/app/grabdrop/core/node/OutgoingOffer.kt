package app.grabdrop.core.node

import app.grabdrop.core.files.FileKind
import app.grabdrop.core.gesture.HandLook
import app.grabdrop.core.gesture.HandPrint
import app.grabdrop.core.protocol.Reasons
import app.grabdrop.core.transfer.OutgoingItem
import kotlinx.coroutines.CompletableDeferred

/**
 * A grabbed set of items waiting to be caught, and the rules for who gets it.
 *
 * The first device to claim wins; every other device is told the offer is gone. When the offer
 * reached several devices, claims arriving within a short window of the first are weighed together
 * and one that clearly saw the hand better can win instead (see [propose], [CatchRanking]). If the
 * winner's transfer breaks, only the winner may claim again, and only until the retry deadline.
 */
internal class OutgoingOffer(
    val offerId: String,
    val items: List<OutgoingItem>,
    val label: String,
    val kinds: List<FileKind>,
    val thumbnail: ByteArray?,
    val createdAtMs: Long,
    val ttlMs: Long,
    private val retryWindowMs: Long,
    /** The print of the hand that grabbed, if measured. */
    val hand: HandPrint? = null,
    /** How the grabbing hand looked past the wrist, if seen. */
    val look: HandLook? = null,
) {
    sealed class Decision {
        object Granted : Decision()
        data class Denied(val reason: String, val by: String?) : Decision()
    }

    /** A claim waiting for the catch window to close; [alive] is false once its connection has closed. */
    class Contender(val peer: PeerInfo, val evidence: CatchEvidence?, val order: Int, val alive: () -> Boolean = { true }) {
        val decision = CompletableDeferred<Decision>()
    }

    sealed class Proposal {
        /** Decided on the spot. */
        class Now(val decision: Decision) : Proposal()

        /** Wait for [Contender.decision]; [opensWindow] when this claim started the window (close it with [resolve]). */
        class Later(val contender: Contender, val opensWindow: Boolean) : Proposal()
    }

    /** Why the offer stopped being available to devices other than the winner. */
    data class Withdrawal(val reason: String, val by: String?)

    val itemCount: Int get() = items.size
    val totalBytes: Long = if (items.any { it.size < 0 }) -1L else items.sumOf { it.size }
    val expiresAtMs: Long get() = createdAtMs + ttlMs

    /** Completes exactly once, when the offer can no longer be claimed by a new device. */
    val withdrawn = CompletableDeferred<Withdrawal>()

    private var state = OutgoingState.BROADCASTING
    private var winner: PeerInfo? = null
    private var retryDeadlineMs: Long? = null
    private var reason: String? = null
    private val targeted = HashMap<String, PeerTarget>()
    private val reached = LinkedHashMap<String, PeerInfo>()
    private val declined = LinkedHashMap<String, Declined>()
    private val contenders = ArrayList<Contender>()
    private var windowOpen = false

    @Synchronized
    fun state(): OutgoingState = state

    @Synchronized
    fun winner(): PeerInfo? = winner

    @Synchronized
    fun isBroadcasting(): Boolean = state == OutgoingState.BROADCASTING

    /**
     * Returns true the first time a device is targeted, so each device gets one delivery at a time.
     * A repeat only records where the device is now (a phone that changed networks has a new address).
     */
    @Synchronized
    fun markTargeted(key: String, target: PeerTarget): Boolean = targeted.put(key, target) == null

    /** Where a targeted device was last known to be. */
    @Synchronized
    fun latestTarget(key: String): PeerTarget? = targeted[key]

    @Synchronized
    fun reached(peer: PeerInfo) {
        reached[peer.deviceId] = peer
        declined.remove(peer.name)
    }

    @Synchronized
    fun declined(name: String, why: String) {
        declined[name] = Declined(name, why)
    }

    @Synchronized
    fun dropped(peer: PeerInfo) {
        reached.remove(peer.deviceId)
    }

    /**
     * A claim from [peer]. While the offer is up and reached more than one device, the first claim
     * opens a window instead of winning at once: every claim in it waits for [resolve], which gives the
     * offer to the best of them. Otherwise (one device reached, or [weigh] false: a resumed transfer)
     * it is decided now, as [tryClaim].
     */
    @Synchronized
    fun propose(peer: PeerInfo, now: Long, evidence: CatchEvidence?, weigh: Boolean, alive: () -> Boolean = { true }): Proposal {
        val open = state == OutgoingState.BROADCASTING && now < expiresAtMs &&
            (windowOpen || (weigh && reached.size > 1))
        if (!open) return Proposal.Now(tryClaim(peer, now))
        if (contenders.any { it.peer.deviceId == peer.deviceId }) return Proposal.Now(Decision.Denied(Reasons.BUSY, null))
        val c = Contender(peer, evidence, contenders.size, alive)
        contenders += c
        val opens = !windowOpen
        windowOpen = true
        return Proposal.Later(c, opens)
    }

    /**
     * Closes the catch window: the best claim in it whose connection is still up wins (see
     * [CatchRanking]) and every other one is told who did. If the offer ended meanwhile (cancelled,
     * replaced, expired) they are all told why. If every claimant's connection has closed, nobody wins
     * and the offer stays up for the next catch. Returns the winner, or null.
     */
    @Synchronized
    fun resolve(now: Long): PeerInfo? {
        if (!windowOpen) return null
        windowOpen = false
        val all = contenders.toList()
        contenders.clear()
        if (all.isEmpty()) return null
        val everyone: Decision? = when {
            state != OutgoingState.BROADCASTING -> Decision.Denied(reason ?: Reasons.CANCELLED, winner?.name)
            now >= expiresAtMs -> {
                expireLocked()
                Decision.Denied(Reasons.EXPIRED, null)
            }
            else -> null
        }
        if (everyone != null) {
            all.forEach { it.decision.complete(everyone) }
            return null
        }
        val live = all.filter { it.alive() }
        if (live.isEmpty()) {
            all.forEach { it.decision.complete(Decision.Denied(Reasons.CONNECTION_LOST, null)) }
            return null
        }
        val pick = CatchRanking.pick(hand, live.map { CatchRanking.Contender(it.peer.deviceId, it.evidence, it.order) }, look)
        val best = live.first { it.order == pick.order }
        state = OutgoingState.CLAIMED
        winner = best.peer
        withdrawn.complete(Withdrawal(Reasons.CLAIMED, best.peer.name))
        for (c in all) c.decision.complete(if (c === best) Decision.Granted else Decision.Denied(Reasons.CLAIMED, best.peer.name))
        return best.peer
    }

    @Synchronized
    fun tryClaim(peer: PeerInfo, now: Long): Decision = when (state) {
        OutgoingState.BROADCASTING ->
            if (now >= expiresAtMs) {
                expireLocked()
                Decision.Denied(Reasons.EXPIRED, null)
            } else {
                state = OutgoingState.CLAIMED
                winner = peer
                withdrawn.complete(Withdrawal(Reasons.CLAIMED, peer.name))
                Decision.Granted
            }
        OutgoingState.CLAIMED, OutgoingState.TRANSFERRING ->
            if (winner?.deviceId == peer.deviceId) Decision.Denied(Reasons.BUSY, null)
            else Decision.Denied(Reasons.CLAIMED, winner?.name)
        OutgoingState.FAILED -> {
            val sameDevice = winner?.deviceId == peer.deviceId
            val deadline = retryDeadlineMs
            if (sameDevice && deadline != null && now <= deadline) {
                state = OutgoingState.CLAIMED
                reason = null
                Decision.Granted
            } else {
                Decision.Denied(if (sameDevice) Reasons.EXPIRED else Reasons.CLAIMED, winner?.name)
            }
        }
        OutgoingState.COMPLETED ->
            Decision.Denied(if (winner?.deviceId == peer.deviceId) Reasons.COMPLETED else Reasons.CLAIMED, winner?.name)
        OutgoingState.EXPIRED -> Decision.Denied(Reasons.EXPIRED, null)
        OutgoingState.CANCELLED -> Decision.Denied(reason ?: Reasons.CANCELLED, null)
    }

    @Synchronized
    fun expire(): Boolean {
        if (state != OutgoingState.BROADCASTING) return false
        expireLocked()
        return true
    }

    private fun expireLocked() {
        state = OutgoingState.EXPIRED
        reason = Reasons.EXPIRED
        withdrawn.complete(Withdrawal(Reasons.EXPIRED, null))
    }

    /** Returns the state before cancelling, or null if the offer had already ended. */
    @Synchronized
    fun cancel(why: String): OutgoingState? {
        val before = state
        if (before == OutgoingState.COMPLETED || before == OutgoingState.EXPIRED || before == OutgoingState.CANCELLED) return null
        state = OutgoingState.CANCELLED
        reason = why
        retryDeadlineMs = null
        withdrawn.complete(Withdrawal(why, null))
        return before
    }

    /** False when the offer was cancelled after it was claimed: then nothing may be sent. */
    @Synchronized
    fun markTransferring(): Boolean {
        if (state == OutgoingState.CLAIMED) state = OutgoingState.TRANSFERRING
        return state == OutgoingState.TRANSFERRING
    }

    /** Why the offer ended, for telling the winner when it was cancelled before its transfer began. */
    @Synchronized
    fun endReason(): String = reason ?: Reasons.CANCELLED

    @Synchronized
    fun markCompleted() {
        if (state == OutgoingState.TRANSFERRING || state == OutgoingState.CLAIMED) {
            state = OutgoingState.COMPLETED
            reason = null
            retryDeadlineMs = null
        }
    }

    @Synchronized
    fun markFailed(now: Long, why: String, retryable: Boolean) {
        if (state == OutgoingState.TRANSFERRING || state == OutgoingState.CLAIMED) {
            state = if (retryable) OutgoingState.FAILED else OutgoingState.CANCELLED
            reason = why
            retryDeadlineMs = if (retryable) now + retryWindowMs else null
        }
    }

    /** Still claimable by its winner (failed, inside the retry window). */
    @Synchronized
    fun isRetryable(now: Long): Boolean = state == OutgoingState.FAILED && (retryDeadlineMs ?: 0L) >= now

    @Synchronized
    fun view(): OutgoingOfferView = OutgoingOfferView(
        offerId = offerId,
        label = label,
        itemCount = itemCount,
        totalBytes = totalBytes,
        kinds = kinds,
        createdAtMs = createdAtMs,
        expiresAtMs = expiresAtMs,
        state = state,
        reached = reached.values.toList(),
        declined = declined.values.toList(),
        claimedBy = winner,
        reason = reason,
        retryDeadlineMs = retryDeadlineMs,
    )
}
