package com.hamseda.walkie.transport

import com.hamseda.walkie.proto.Frame
import com.hamseda.walkie.proto.MessageType
import com.hamseda.walkie.proto.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class P2pGroupAdoptionPolicyTest {
    private val peer = "AA:BB:CC:DD:EE:01"
    private val other = "AA:BB:CC:DD:EE:02"
    private val us = "AA:BB:CC:DD:EE:03"

    @Test
    fun ownerGroupWithExactlyTheSelectedClientMatches() {
        assertEquals(
            P2pGroupMatch.MATCH,
            P2pGroupAdoptionPolicy.evaluate(peer, isGroupOwner = true, ownerAddress = us, clientAddresses = listOf(peer.lowercase())),
        )
    }

    @Test
    fun ownerGroupWithADifferentClientMismatches() {
        assertEquals(
            P2pGroupMatch.MISMATCH,
            P2pGroupAdoptionPolicy.evaluate(peer, isGroupOwner = true, ownerAddress = us, clientAddresses = listOf(other)),
        )
    }

    @Test
    fun ownerGroupWithAnExtraClientMismatches() {
        assertEquals(
            P2pGroupMatch.MISMATCH,
            P2pGroupAdoptionPolicy.evaluate(peer, isGroupOwner = true, ownerAddress = us, clientAddresses = listOf(peer, other)),
        )
    }

    @Test
    fun ownerGroupWithNoPublishedClientsIsUnknown() {
        assertEquals(
            P2pGroupMatch.UNKNOWN,
            P2pGroupAdoptionPolicy.evaluate(peer, isGroupOwner = true, ownerAddress = us, clientAddresses = emptyList()),
        )
    }

    @Test
    fun clientGroupOwnedBySelectedPeerWithOnlyUsMatches() {
        assertEquals(
            P2pGroupMatch.MATCH,
            P2pGroupAdoptionPolicy.evaluate(peer, isGroupOwner = false, ownerAddress = peer, clientAddresses = listOf(us)),
        )
    }

    @Test
    fun clientGroupOwnedBySomeoneElseMismatches() {
        assertEquals(
            P2pGroupMatch.MISMATCH,
            P2pGroupAdoptionPolicy.evaluate(peer, isGroupOwner = false, ownerAddress = other, clientAddresses = listOf(us)),
        )
    }

    @Test
    fun clientGroupWithExtraClientMismatches() {
        assertEquals(
            P2pGroupMatch.MISMATCH,
            P2pGroupAdoptionPolicy.evaluate(peer, isGroupOwner = false, ownerAddress = peer, clientAddresses = listOf(us, other)),
        )
    }

    @Test
    fun maskedOrMissingAddressesAreUnknownNeverMatch() {
        assertEquals(
            P2pGroupMatch.UNKNOWN,
            P2pGroupAdoptionPolicy.evaluate(peer, isGroupOwner = false, ownerAddress = "02:00:00:00:00:00", clientAddresses = listOf(us)),
        )
        assertEquals(
            P2pGroupMatch.UNKNOWN,
            P2pGroupAdoptionPolicy.evaluate(peer, isGroupOwner = false, ownerAddress = null, clientAddresses = listOf(us)),
        )
        assertEquals(
            P2pGroupMatch.UNKNOWN,
            P2pGroupAdoptionPolicy.evaluate(peer, isGroupOwner = false, ownerAddress = peer, clientAddresses = emptyList()),
        )
        assertEquals(
            P2pGroupMatch.UNKNOWN,
            P2pGroupAdoptionPolicy.evaluate(null, isGroupOwner = true, ownerAddress = us, clientAddresses = listOf(peer)),
        )
    }
}

class WriteStallGuardTest {
    private val start = 1_000_000_000L
    private fun at(ms: Long) = start + ms * 1_000_000L

    @Test
    fun completedWriteCannotBeFiredOnLater() {
        val guard = WriteStallGuard(start)
        assertTrue(guard.tryFinish())
        assertFalse(
            guard.tryFire(at(60_000), stallTimeoutMs = 8_000, generationMatches = true, socketMatches = true),
        )
    }

    @Test
    fun progressKeepsAHealthyLongWriteAlive() {
        val guard = WriteStallGuard(start)
        // Frames keep completing every 3s on the slow link; at t=20s the
        // write is far past the 8s window from its start but never stalled.
        guard.recordProgress(at(3_000))
        guard.recordProgress(at(6_000))
        guard.recordProgress(at(9_000))
        guard.recordProgress(at(15_000))
        assertFalse(
            guard.tryFire(at(20_000), stallTimeoutMs = 8_000, generationMatches = true, socketMatches = true),
        )
        assertTrue(guard.tryFinish())
    }

    @Test
    fun realStallFiresAndRejectsLateCompletion() {
        val guard = WriteStallGuard(start)
        guard.recordProgress(at(1_000))
        assertFalse(
            guard.tryFire(at(8_999), stallTimeoutMs = 8_000, generationMatches = true, socketMatches = true),
        )
        assertTrue(
            guard.tryFire(at(9_000), stallTimeoutMs = 8_000, generationMatches = true, socketMatches = true),
        )
        assertFalse(guard.tryFinish())
    }

    @Test
    fun staleGenerationOrSocketNeverFires() {
        val guard = WriteStallGuard(start)
        assertFalse(
            guard.tryFire(at(60_000), stallTimeoutMs = 8_000, generationMatches = false, socketMatches = true),
        )
        assertFalse(
            guard.tryFire(at(60_000), stallTimeoutMs = 8_000, generationMatches = true, socketMatches = false),
        )
        // The guard is still usable for the real stall decision afterwards.
        assertTrue(
            guard.tryFire(at(60_000), stallTimeoutMs = 8_000, generationMatches = true, socketMatches = true),
        )
    }

    @Test
    fun sharedProgressProtectsAQueuedSender() {
        val guard = WriteStallGuard(start)
        // Another sender is actively completing frames on the same socket.
        assertFalse(
            guard.tryFire(
                at(30_000),
                stallTimeoutMs = 8_000,
                generationMatches = true,
                socketMatches = true,
                externalLastProgressNanos = at(29_000),
            ),
        )
        assertEquals(7_000L, guard.msUntilStallDeadline(at(30_000), 8_000, at(29_000)))
    }
}

class PendingPeerGateTest {
    private fun gate() = PendingPeerGate(
        pendingTimeoutMs = 20_000,
        progressExtensionMs = 10_000,
        maxStalls = 3,
        stallWindowMs = 300_000,
        cooldownMs = 60_000,
    )

    private val attacker = "AA:BB:CC:DD:EE:0A"
    private val legit = "AA:BB:CC:DD:EE:0B"

    @Test
    fun firstPeerHoldsSlotAndSecondIsRejectedUntilExpiry() {
        val gate = gate()
        assertTrue(gate.tryClaim(attacker, nowMs = 0) is PendingPeerGate.Claim.Accepted)
        assertEquals(PendingPeerGate.Claim.RejectedOccupied, gate.tryClaim(legit, nowMs = 1_000))
        // Before the deadline nothing is evicted; at the deadline the
        // stalling peer is evicted and the legitimate peer can claim.
        assertNull(gate.expireIfDue(nowMs = 19_999))
        assertEquals(attacker.lowercase(), gate.expireIfDue(nowMs = 20_000))
        assertTrue(gate.tryClaim(legit, nowMs = 20_001) is PendingPeerGate.Claim.Accepted)
    }

    @Test
    fun samePeerReconnectDoesNotExtendDeadline() {
        val gate = gate()
        val first = gate.tryClaim(attacker, nowMs = 0) as PendingPeerGate.Claim.Accepted
        val again = gate.tryClaim(attacker, nowMs = 15_000) as PendingPeerGate.Claim.Accepted
        assertEquals(first.deadlineMs, again.deadlineMs)
    }

    @Test
    fun progressExtendsOnce() {
        val gate = gate()
        gate.tryClaim(legit, nowMs = 0)
        // PSM read at t=15s extends the deadline to t=25s, once.
        assertEquals(25_000L, gate.recordProgress(legit, nowMs = 15_000))
        assertNull(gate.recordProgress(legit, nowMs = 20_000))
        assertNull(gate.expireIfDue(nowMs = 24_999))
        assertEquals(legit.lowercase(), gate.expireIfDue(nowMs = 25_000))
    }

    @Test
    fun disconnectFreesSlotImmediately() {
        val gate = gate()
        gate.tryClaim(attacker, nowMs = 0)
        assertTrue(gate.release(attacker, nowMs = 2_000, countAsStall = true))
        assertTrue(gate.tryClaim(legit, nowMs = 2_001) is PendingPeerGate.Claim.Accepted)
        // Releasing a peer that does not hold the slot is a no-op.
        assertFalse(gate.release(attacker, nowMs = 3_000, countAsStall = true))
        assertEquals(legit.lowercase(), gate.pendingAddress())
    }

    @Test
    fun repeatedStallsEarnCooldownButOthersAreUnaffected() {
        val gate = gate()
        repeat(3) { i ->
            val t = i * 30_000L
            assertTrue(gate.tryClaim(attacker, nowMs = t) is PendingPeerGate.Claim.Accepted)
            assertEquals(attacker.lowercase(), gate.expireIfDue(nowMs = t + 20_000))
        }
        assertEquals(
            PendingPeerGate.Claim.RejectedCooldown,
            gate.tryClaim(attacker, nowMs = 100_000),
        )
        assertTrue(gate.tryClaim(legit, nowMs = 100_000) is PendingPeerGate.Claim.Accepted)
        gate.clear()
        // Cooldown is bounded: after it lapses the address may try again.
        assertTrue(gate.tryClaim(attacker, nowMs = 200_000) is PendingPeerGate.Claim.Accepted)
    }

    @Test
    fun recordStallForInstalledPeerEarnsCooldown() {
        // Peer passed the HELLO gate (slot cleared on install) but failed
        // session authentication: recordStallFor feeds the same cooldown.
        val gate = gate()
        repeat(3) { i ->
            gate.recordStallFor(attacker, nowMs = i * 10_000L)
        }
        assertEquals(
            PendingPeerGate.Claim.RejectedCooldown,
            gate.tryClaim(attacker, nowMs = 30_000),
        )
        assertTrue(gate.tryClaim(legit, nowMs = 30_000) is PendingPeerGate.Claim.Accepted)
    }

    @Test
    fun clearReleasesWithoutPenalty() {
        val gate = gate()
        repeat(2) { i ->
            gate.tryClaim(legit, nowMs = i * 10_000L)
            gate.clear()
        }
        assertNull(gate.pendingAddress())
        assertTrue(gate.tryClaim(legit, nowMs = 30_000) is PendingPeerGate.Claim.Accepted)
    }
}

class HelloPreambleTest {
    private fun frameBytes(type: Byte, payload: ByteArray): ByteArray = Frame(
        type = type,
        sessionId = ByteArray(8),
        seq = 0L,
        timestamp = 0L,
        codecId = 0xFF.toByte(),
        payload = payload,
    ).encode()

    private fun helloBytes(): ByteArray =
        frameBytes(MessageType.HELLO, byteArrayOf(Protocol.VERSION, 1))

    @Test
    fun legitimateHelloPreamblePasses() {
        assertTrue(isHelloPreambleFrame(helloBytes()))
    }

    @Test
    fun nonHelloFirstFrameIsRejected() {
        // A peer that skips the preamble (or speaks another protocol with
        // the same magic) must not win the pending slot.
        assertFalse(
            isHelloPreambleFrame(frameBytes(MessageType.KEY_COMMIT, ByteArray(32))),
        )
        assertFalse(
            isHelloPreambleFrame(frameBytes(MessageType.PING, byteArrayOf(1, 2))),
        )
    }

    @Test
    fun malformedHelloShapesAreRejected() {
        assertFalse(isHelloPreambleFrame(ByteArray(0)))
        assertFalse(isHelloPreambleFrame(helloBytes().copyOf(Protocol.HEADER_SIZE)))
        // HELLO with a payload other than version+codec is not a preamble.
        assertFalse(
            isHelloPreambleFrame(frameBytes(MessageType.HELLO, byteArrayOf(Protocol.VERSION))),
        )
        assertFalse(
            isHelloPreambleFrame(
                frameBytes(MessageType.HELLO, byteArrayOf(Protocol.VERSION, 1, 2)),
            ),
        )
        val badMagic = helloBytes().also { it[0] = 0 }
        assertFalse(isHelloPreambleFrame(badMagic))
        // Declared payload length inconsistent with the frame size.
        val badLength = helloBytes().also { it[28] = 3 }
        assertFalse(isHelloPreambleFrame(badLength))
    }

    @Test
    fun versionMismatchStillPassesGateSoSessionCanReportIt() {
        // The gate is a shape check only: a real but incompatible HamSeda
        // peer must reach the session layer, which fails visibly, instead
        // of being silently evicted (and cooled down) here.
        val oldVersion = helloBytes().also {
            it[2] = (Protocol.VERSION - 1).toByte()
            it[Protocol.HEADER_SIZE] = (Protocol.VERSION - 1).toByte()
        }
        assertTrue(isHelloPreambleFrame(oldVersion))
    }
}

class StreamPendingGateScenarioTest {
    // Mirrors how the RFCOMM / owner-TCP accept loops drive the gate: a
    // peer whose first frame is not a HELLO preamble is released as a
    // stall and the next peer may claim immediately.
    private fun gate() = PendingPeerGate(
        pendingTimeoutMs = 20_000,
        progressExtensionMs = 0,
        maxStalls = 4,
        stallWindowMs = 300_000,
        cooldownMs = 60_000,
    )

    private val attacker = "192.168.49.10"
    private val legit = "192.168.49.11"

    @Test
    fun garbageFirstFrameEvictsAndLegitPeerClaimsImmediately() {
        val gate = gate()
        assertTrue(gate.tryClaim(attacker, nowMs = 0) is PendingPeerGate.Claim.Accepted)
        // Garbage first frame at t=100ms: evicted as a stall, slot free.
        assertTrue(gate.release(attacker, nowMs = 100, countAsStall = true))
        assertTrue(gate.tryClaim(legit, nowMs = 101) is PendingPeerGate.Claim.Accepted)
        gate.clear()
    }

    @Test
    fun repeatedGarbageEarnsCooldownButLegitPeerIsUnaffected() {
        val gate = gate()
        repeat(4) { i ->
            val t = i * 1_000L
            assertTrue(gate.tryClaim(attacker, nowMs = t) is PendingPeerGate.Claim.Accepted)
            assertTrue(gate.release(attacker, nowMs = t + 50, countAsStall = true))
        }
        assertEquals(
            PendingPeerGate.Claim.RejectedCooldown,
            gate.tryClaim(attacker, nowMs = 5_000),
        )
        assertTrue(gate.tryClaim(legit, nowMs = 5_000) is PendingPeerGate.Claim.Accepted)
    }
}

class AcceptLoopBudgetTest {
    private fun budget() = AcceptLoopBudget(
        startMs = 0,
        initialWaitMs = 12_000,
        extensionMs = 12_000,
        maxTotalMs = 90_000,
    )

    @Test
    fun nobodyConnectingExpiresAtInitialWait() {
        val budget = budget()
        assertFalse(budget.isExpired(nowMs = 11_999))
        assertTrue(budget.isExpired(nowMs = 12_000))
        assertEquals(1L, budget.remainingMs(nowMs = 11_999))
        assertEquals(0L, budget.remainingMs(nowMs = 20_000))
    }

    @Test
    fun evictionExtendsWaitForTheNextPeer() {
        val budget = budget()
        // Attacker connects at t=1s, holds the full 20s pending slot, and
        // is evicted at t=21s: the legitimate peer gets until t=33s.
        budget.onEviction(nowMs = 21_000)
        assertEquals(33_000L, budget.deadlineMs)
        assertFalse(budget.isExpired(nowMs = 32_999))
        assertTrue(budget.isExpired(nowMs = 33_000))
    }

    @Test
    fun evictionNeverShortensTheWait() {
        val budget = AcceptLoopBudget(
            startMs = 0,
            initialWaitMs = 12_000,
            extensionMs = 1_000,
            maxTotalMs = 90_000,
        )
        budget.onEviction(nowMs = 100)
        assertEquals(12_000L, budget.deadlineMs)
    }

    @Test
    fun repeatedEvictionsAreCapped() {
        val budget = budget()
        var t = 0L
        repeat(20) {
            t += 20_000
            budget.onEviction(nowMs = t)
        }
        assertEquals(90_000L, budget.deadlineMs)
        assertTrue(budget.isExpired(nowMs = 90_000))
    }
}

class PeerExpiryTest {
    @Test
    fun exactTtlIsStillFreshAndOlderExpires() {
        val seen = mapOf("a" to 1_000L, "b" to 2_000L)
        assertEquals(emptySet<String>(), stalePeerIds(seen, nowMs = 121_000, ttlMs = 120_000))
        assertEquals(setOf("a"), stalePeerIds(seen, nowMs = 121_001, ttlMs = 120_000))
        assertEquals(setOf("a", "b"), stalePeerIds(seen, nowMs = 122_001, ttlMs = 120_000))
    }

    @Test
    fun futureTimestampNeverExpires() {
        // Monotonic clock values from before a reboot must not mass-expire.
        val seen = mapOf("a" to 500_000L)
        assertEquals(emptySet<String>(), stalePeerIds(seen, nowMs = 1_000, ttlMs = 120_000))
    }

    @Test
    fun pruneRemovesEntriesAndTimestampsTogether() {
        val entries = linkedMapOf("a" to "peer-a", "b" to "peer-b", "c" to "peer-c")
        val seen = linkedMapOf("a" to 0L, "b" to 100_000L, "c" to 121_000L)
        val pruned = pruneStalePeers(entries, seen, nowMs = 121_000, ttlMs = 120_000)
        assertEquals(1, pruned)
        assertEquals(setOf("b", "c"), entries.keys)
        assertEquals(setOf("b", "c"), seen.keys)
        // Nothing stale: no change, no spurious republication signal.
        assertEquals(0, pruneStalePeers(entries, seen, nowMs = 121_000, ttlMs = 120_000))
    }
}
