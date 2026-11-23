package app.grabdrop.net.direct

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DirectPlanTest {
    private val small = "0a0a0a0a0a0a0a0a"
    private val big = "f0f0f0f0f0f0f0f0"
    private val third = "7777777777777777"
    private val everyone: (String) -> Boolean = { true }

    // ------------------------------------------------------------------ credentials and records

    @Test
    fun groupNamesAndPassphrasesAreValidForWifiDirect() {
        for (id in listOf(small, big, "0123456789abcdef")) {
            val c = DirectCredentials.forOwner(id)
            assertTrue(c.networkName.startsWith("DIRECT-") && c.networkName.length in 9..32, c.networkName)
            assertTrue(c.networkName[7].isLetterOrDigit() && c.networkName[8].isLetterOrDigit(), "two letters or digits after DIRECT-")
            assertTrue(c.passphrase.length in 8..63 && c.passphrase.all { it.code in 32..126 }, c.passphrase)
            assertEquals(c, DirectCredentials.forOwner(id), "anyone can work them out again")
        }
        assertNotEquals(DirectCredentials.forOwner(small).networkName, DirectCredentials.forOwner(big).networkName)
        for (bad in listOf("", "0A0A0A0A0A0A0A0A", "0a0a", "0a0a0a0a0a0a0a0a0", "zzzzzzzzzzzzzzzz")) {
            assertFailsWith<IllegalArgumentException>(bad) { DirectCredentials.forOwner(bad) }
        }
    }

    @Test
    fun aServiceRecordSaysWhoAndWhetherItsGroupIsOpen() {
        for (ad in listOf(DirectAd(small, small), DirectAd(big, null), DirectAd(big, small))) assertEquals(ad, DirectAd.fromTxt(ad.toTxt()))
        assertTrue(DirectAd(small, small).groupOpen && !DirectAd(big, small).groupOpen && !DirectAd(big, null).groupOpen)
        assertTrue(DirectAd(big, small).toTxt().entries.sumOf { it.key.length + it.value.length + 2 } < 80, "small enough for any phone's record")
        assertNull(DirectAd.fromTxt(mapOf("v" to "1", "id" to small, "g" to "1", "o" to big)), "owning a group and in another's")
        assertNull(DirectAd.fromTxt(mapOf("v" to "1", "id" to small, "g" to "0", "o" to "nope")))
        assertEquals(DirectAd(small, small), DirectAd.fromTxt(mapOf("v" to "1", "id" to small, "g" to "1")), "an owner need not repeat itself")
        assertEquals(DirectAd(small, null), DirectAd.fromTxt(mapOf("v" to "1", "id" to small, "g" to "0", "o" to small)), "in its own group but not open: none")
        assertNull(DirectAd.fromTxt(null))
        assertNull(DirectAd.fromTxt(emptyMap()))
        assertNull(DirectAd.fromTxt(mapOf("v" to "2", "id" to small, "g" to "1")), "a newer format")
        assertNull(DirectAd.fromTxt(mapOf("v" to "1", "id" to "ABCDEF0123456789", "g" to "1")))
        assertNull(DirectAd.fromTxt(mapOf("v" to "1", "id" to small)))
        assertNull(DirectAd.fromTxt(mapOf("v" to "1", "id" to small, "g" to "yes")))
        assertNull(DirectAd.fromTxt(mapOf("model" to "printer")), "another app's record")
    }

    // ------------------------------------------------------------------ deciding

    private fun peer(id: String, open: Boolean = false, seen: Long = 0, inGroupOf: String? = null) = DirectPeer(id, if (open) id else inGroupOf, seen)
    private val idle = LinkState(LinkPhase.IDLE)
    private fun join(id: String) = DirectAction.Join(id, DirectCredentials.forOwner(id))
    private fun create(id: String) = DirectAction.Create(DirectCredentials.forOwner(id))

    @Test
    fun nobodyWantedMeansNothingToDo() {
        val p = DirectPolicy(small)
        assertEquals(DirectAction.Wait, p.decide(0, idle, emptyList(), everyone))
        assertEquals(DirectAction.Wait, p.decide(0, idle, listOf(peer(big)), wanted = { false }), "not paired")
        assertEquals(DirectAction.Wait, p.decide(100_000, idle, listOf(peer(big, seen = 0)), everyone), "not heard for 100 s")
        assertEquals(DirectAction.Wait, p.decide(0, idle, listOf(peer(small)), everyone), "itself")
    }

    @Test
    fun theSmallestIdLeadsAndTheOtherJoinsItsGroupWithoutHearingItOpen() {
        assertEquals(create(small), DirectPolicy(small).decide(0, idle, listOf(peer(big)), everyone))
        // The group's name and passphrase follow from the leader's id: no need to wait for its record.
        assertEquals(join(small), DirectPolicy(big).decide(0, idle, listOf(peer(small)), everyone))
        assertEquals(join(small), DirectPolicy(third).decide(0, idle, listOf(peer(big), peer(small)), everyone), "of three, the smallest leads")
    }

    @Test
    fun aGroupHeardOpenIsJoinedFirstWhoeverOwnsIt() {
        assertEquals(join(big), DirectPolicy(small).decide(0, idle, listOf(peer(big, open = true)), everyone))
        assertEquals(join(third), DirectPolicy(small).decide(0, idle, listOf(peer(big, open = true), peer(third, open = true)), everyone))
        // Heard of through a member only: its owner may be out of earshot.
        assertEquals(join(third), DirectPolicy(small).decide(0, idle, listOf(peer(big, inGroupOf = third)), everyone))
    }

    @Test
    fun aLeaderWhoseGroupCannotBeJoinedIsPassedOver() {
        val b = DirectPolicy(big, backoffMs = 1_000, maxBackoffMs = 1_000, strikes = 3, passOverMs = 120_000)
        val heard = { t: Long -> listOf(peer(small, seen = t)) }
        for (i in 0 until 2) {
            assertEquals(join(small), b.decide(i * 10_000L, idle, heard(i * 10_000L), everyone))
            b.failed(i * 10_000L, Attempt.JOIN, small)
        }
        assertEquals(join(small), b.decide(20_000, idle, heard(20_000), everyone), "two strikes: still tried")
        b.failed(20_000, Attempt.JOIN, small)
        assertEquals(create(big), b.decide(30_000, idle, heard(30_000), everyone), "three: this phone leads instead")
        assertEquals(join(small), b.decide(141_000, idle, heard(141_000), everyone), "for two minutes")
    }

    @Test
    fun aPhoneThatCannotOpenLetsTheNextLead() {
        val a = DirectPolicy(small, backoffMs = 1_000, maxBackoffMs = 1_000)
        val heard = { t: Long -> listOf(peer(big, seen = t)) }
        repeat(3) { i ->
            assertEquals(create(small), a.decide(i * 10_000L, idle, heard(i * 10_000L), everyone))
            a.failed(i * 10_000L, Attempt.CREATE, null)
        }
        assertEquals(join(big), a.decide(30_000, idle, heard(30_000), everyone))
    }

    @Test
    fun anEmptyGroupClosesAfterItsIdleTimeAndIsNotReopenedAtOnce() {
        val a = DirectPolicy(small, idleMs = 90_000, reopenMs = 60_000, backoffMs = 1_000, maxBackoffMs = 1_000)
        val owner = LinkState(LinkPhase.OWNER, small, sinceMs = 0)
        assertEquals(DirectAction.Wait, a.decide(89_000, owner, listOf(peer(big, seen = 89_000)), everyone), "wanted all along, still only 89 s")
        // Nobody around at the close (so it is not held against this phone's group): the reopening wait alone.
        assertEquals(DirectAction.Leave, a.decide(90_000, owner, emptyList(), everyone))
        assertEquals(DirectAction.Wait, a.decide(100_000, idle, listOf(peer(big, seen = 100_000)), everyone), "no reopening for a minute")
        assertEquals(create(small), a.decide(150_000, idle, listOf(peer(big, seen = 150_000)), everyone))
    }

    @Test
    fun anUnjoinedGroupCountsAgainstLeadingSoTheOtherPhonesGroupIsTriedToo() {
        // The leader's group is up but the other phone cannot join it (a band it lacks). After an empty
        // close with that phone around, every other turn tries the other phone's group; after three,
        // only that.
        val a = DirectPolicy(small, idleMs = 90_000, reopenMs = 1_000, backoffMs = 1_000, maxBackoffMs = 1_000)
        var t = 0L
        val actions = ArrayList<DirectAction>()
        repeat(8) {
            val action = a.decide(t, idle, listOf(peer(big, seen = t)), everyone)
            actions += action
            when (action) {
                is DirectAction.Create -> {
                    val owner = LinkState(LinkPhase.OWNER, small, sinceMs = t)
                    t += 90_000
                    assertEquals(DirectAction.Leave, a.decide(t, owner, listOf(peer(big, seen = t)), everyone))
                }
                is DirectAction.Join -> t += 31_000  // the other group was not there either: given up
                else -> t += 2_000
            }
            t += 5_000
        }
        assertEquals(create(small), actions.first(), "it leads at first")
        assertTrue(actions.drop(1).contains(join(big)), "then tries the other's group: $actions")
        assertEquals(join(big), actions.last(), "and in the end only that: $actions")
    }

    @Test
    fun aGroupWithMembersOrATransferNeverCloses() {
        val a = DirectPolicy(small, idleMs = 90_000)
        val owner = LinkState(LinkPhase.OWNER, small, sinceMs = 0)
        assertEquals(DirectAction.Wait, a.decide(500_000, owner.copy(clients = 1), emptyList(), everyone))
        assertEquals(DirectAction.Wait, a.decide(500_000, owner, emptyList(), everyone, busy = true), "a transfer is running")
        // Idle time counts from the last member leaving, not from opening.
        assertEquals(DirectAction.Wait, a.decide(589_000, owner, emptyList(), everyone))
        assertEquals(DirectAction.Leave, a.decide(590_000, owner, emptyList(), everyone))
    }

    @Test
    fun ofTwoOpenGroupsTheEmptyOneWithTheLargerIdGivesWay() {
        val b = DirectPolicy(big)
        val owner = LinkState(LinkPhase.OWNER, big, sinceMs = 0)
        assertEquals(DirectAction.Leave, b.decide(1_000, owner, listOf(peer(small, open = true, seen = 1_000)), everyone))
        assertEquals(DirectAction.Wait, b.decide(1_000, owner.copy(clients = 1), listOf(peer(small, open = true, seen = 1_000)), everyone))
        assertEquals(DirectAction.Wait, b.decide(1_000, owner, listOf(peer(small, open = false, seen = 1_000)), everyone), "a smaller id not open yet will join this one")
        val a = DirectPolicy(small)
        assertEquals(DirectAction.Wait, a.decide(1_000, LinkState(LinkPhase.OWNER, small), listOf(peer(big, open = true, seen = 1_000)), everyone), "the smaller id stays open")
    }

    @Test
    fun aMemberLeavesOnceTheOwnerIsNoLongerWantedButNotMidTransfer() {
        val b = DirectPolicy(big, leaveGraceMs = 30_000)
        val member = LinkState(LinkPhase.CLIENT, small, sinceMs = 0)
        assertEquals(DirectAction.Wait, b.decide(10_000, member, emptyList(), everyone))
        assertEquals(DirectAction.Wait, b.decide(20_000, member, emptyList(), wanted = { false }), "unwanted since 20 s")
        assertEquals(DirectAction.Wait, b.decide(49_000, member, emptyList(), wanted = { false }))
        assertEquals(DirectAction.Wait, b.decide(50_000, member, emptyList(), wanted = { false }, busy = true))
        assertEquals(DirectAction.Leave, b.decide(51_000, member, emptyList(), wanted = { false }))
    }

    @Test
    fun attemptsThatTakeTooLongAreGivenUp() {
        val p = DirectPolicy(small, createTimeoutMs = 20_000, joinTimeoutMs = 30_000)
        assertEquals(DirectAction.Wait, p.decide(19_000, LinkState(LinkPhase.CREATING, small, sinceMs = 0), emptyList(), everyone))
        assertEquals(DirectAction.Leave, p.decide(21_000, LinkState(LinkPhase.CREATING, small, sinceMs = 0), emptyList(), everyone))
        assertEquals(DirectAction.Wait, p.decide(29_000, LinkState(LinkPhase.JOINING, big, sinceMs = 0), emptyList(), everyone))
        assertEquals(DirectAction.Leave, p.decide(31_000, LinkState(LinkPhase.JOINING, big, sinceMs = 0), emptyList(), everyone))
    }

    @Test
    fun failuresBackOffDoublingAndASuccessResetsThem() {
        val p = DirectPolicy(small, backoffMs = 4_000, maxBackoffMs = 30_000, strikes = 100)
        val peers = { t: Long -> listOf(peer(big, seen = t)) }
        p.failed(0, Attempt.CREATE, null)
        assertEquals(DirectAction.Wait, p.decide(3_999, idle, peers(3_999), everyone))
        assertIs<DirectAction.Create>(p.decide(4_000, idle, peers(4_000), everyone))
        p.failed(4_000, Attempt.CREATE, null)
        assertEquals(DirectAction.Wait, p.decide(11_999, idle, peers(11_999), everyone), "8 s now")
        assertIs<DirectAction.Create>(p.decide(12_000, idle, peers(12_000), everyone))
        repeat(10) { p.failed(12_000, Attempt.CREATE, null) }
        assertEquals(DirectAction.Wait, p.decide(41_999, idle, peers(41_999), everyone), "capped at 30 s")
        assertIs<DirectAction.Create>(p.decide(42_000, idle, peers(42_000), everyone))
        p.failed(42_000, Attempt.CREATE, null)
        p.succeeded()
        assertIs<DirectAction.Create>(p.decide(42_001, idle, peers(42_001), everyone))
    }

    // ------------------------------------------------------------------ rooms, simulated

    /**
     * Phones in a room, simulated on a 2-second tick: each hears the others' records (unless
     * [ownersUnheard] hides a phone while it owns a group, as a group owner busy on its own channel
     * may), acts on what its policy decides, and the attempts take time: a create answers in 3 s
     * (failing for the phones in [cannotOpen]); a join succeeds as soon as its group is up and
     * [joinable], otherwise it hangs until the policy gives it up. Returns each phone's state once all
     * are in one group, or null if they never get there within [limitMs].
     */
    private fun room(
        ids: List<String>,
        startsAt: Map<String, Long> = emptyMap(),
        ownersUnheard: Boolean = false,
        cannotOpen: Set<String> = emptySet(),
        joinable: (joiner: String, owner: String) -> Boolean = { _, _ -> true },
        limitMs: Long = 20 * 60_000,
    ): Map<String, LinkState>? {
        val policy = ids.associateWith { DirectPolicy(it) }
        val link = ids.associateWith { idle }.toMutableMap()
        // What each phone remembers hearing, as DirectLink does: a phone unheard for a while stays known.
        val memory = ids.associateWith { HashMap<String, DirectPeer>() }
        val createdAt = HashMap<String, Long>()
        var t = 0L
        fun up(id: String) = t >= (startsAt[id] ?: 0L)
        while (t <= limitMs) {
            for (id in ids.filter(::up)) {
                val s = link.getValue(id)
                if (s.phase == LinkPhase.CREATING && t - createdAt.getValue(id) >= 3_000) {
                    if (id in cannotOpen) {
                        link[id] = idle
                        policy.getValue(id).failed(t, Attempt.CREATE, null)
                    } else {
                        link[id] = LinkState(LinkPhase.OWNER, id, t)
                        policy.getValue(id).succeeded()
                    }
                    continue
                }
                if (s.phase == LinkPhase.JOINING) {
                    val owner = s.ownerId!!
                    if (link.getValue(owner).phase == LinkPhase.OWNER && joinable(id, owner)) {
                        link[id] = LinkState(LinkPhase.CLIENT, owner, t)
                        link[owner] = link.getValue(owner).let { it.copy(clients = it.clients + 1) }
                        policy.getValue(id).succeeded()
                        continue
                    }
                }
                for (other in ids.filter { it != id && up(it) && !(ownersUnheard && link.getValue(it).phase == LinkPhase.OWNER) }) {
                    val o = link.getValue(other)
                    val of = when (o.phase) {
                        LinkPhase.OWNER -> other
                        LinkPhase.CLIENT -> o.ownerId
                        else -> null
                    }
                    memory.getValue(id)[other] = DirectPeer(other, of, t)
                }
                when (val a = policy.getValue(id).decide(t, link.getValue(id), memory.getValue(id).values, everyone)) {
                    is DirectAction.Create -> {
                        link[id] = LinkState(LinkPhase.CREATING, id, t)
                        createdAt[id] = t
                    }
                    is DirectAction.Join -> link[id] = LinkState(LinkPhase.JOINING, a.ownerId, t)
                    DirectAction.Leave -> {
                        val was = link.getValue(id)
                        link[id] = idle
                        when (was.phase) {
                            LinkPhase.OWNER -> for (m in ids) {
                                if (link.getValue(m).phase == LinkPhase.CLIENT && link.getValue(m).ownerId == id) link[m] = idle
                            }
                            LinkPhase.CLIENT -> {
                                val o = was.ownerId!!
                                link[o] = link.getValue(o).let { it.copy(clients = maxOf(0, it.clients - 1)) }
                            }
                            LinkPhase.JOINING -> policy.getValue(id).failed(t, Attempt.JOIN, was.ownerId)
                            LinkPhase.CREATING -> policy.getValue(id).failed(t, Attempt.CREATE, null)
                            LinkPhase.IDLE -> Unit
                        }
                    }
                    DirectAction.Wait -> Unit
                }
            }
            val owners = ids.filter { link.getValue(it).phase == LinkPhase.OWNER }
            val together = owners.size == 1 && ids.all { it == owners[0] || (link.getValue(it).phase == LinkPhase.CLIENT && link.getValue(it).ownerId == owners[0]) }
            if (together) return link
            t += 2_000
        }
        return null
    }

    @Test
    fun twoPhonesEndUpInOneGroupWhoeverStartsFirst() {
        for (bAt in listOf(0L, 1_000L, 7_000L, 15_000L, 61_000L)) for (aAt in listOf(0L, 9_000L)) {
            val r = room(listOf(small, big), startsAt = mapOf(small to aAt, big to bAt))
            assertEquals(LinkPhase.OWNER, r?.get(small)?.phase, "a from $aAt, b from $bAt: $r")
        }
    }

    @Test
    fun theyLinkEvenWhenAGroupOwnerCannotBeHeard() {
        val r = room(listOf(small, big), ownersUnheard = true)
        assertEquals(LinkPhase.OWNER, r?.get(small)?.phase, "$r")
    }

    @Test
    fun whenTheLeaderCannotOpenAGroupTheOtherOpensOne() {
        for (unheard in listOf(false, true)) {
            val r = room(listOf(small, big), cannotOpen = setOf(small), ownersUnheard = unheard)
            assertEquals(LinkPhase.OWNER, r?.get(big)?.phase, "owners unheard $unheard: $r")
        }
    }

    @Test
    fun whenTheLeadersGroupIsOutOfReachTheyEndUpInTheOthers() {
        for (unheard in listOf(false, true)) {
            val r = room(listOf(small, big), joinable = { _, owner -> owner != small }, ownersUnheard = unheard)
            assertEquals(LinkPhase.OWNER, r?.get(big)?.phase, "owners unheard $unheard: $r")
        }
    }

    @Test
    fun threePhonesEndUpInOneGroup() {
        for (unheard in listOf(false, true)) {
            val r = room(listOf(small, third, big), startsAt = mapOf(big to 5_000), ownersUnheard = unheard)
            assertEquals(LinkPhase.OWNER, r?.get(small)?.phase, "owners unheard $unheard: $r")
        }
    }
}
