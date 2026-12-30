package com.hamseda.walkie.transport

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

class GattPeerGateTest {
    private fun gate() = GattPeerGate(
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
        assertTrue(gate.tryClaim(attacker, nowMs = 0) is GattPeerGate.Claim.Accepted)
        assertEquals(GattPeerGate.Claim.RejectedOccupied, gate.tryClaim(legit, nowMs = 1_000))
        // Before the deadline nothing is evicted; at the deadline the
        // stalling peer is evicted and the legitimate peer can claim.
        assertNull(gate.expireIfDue(nowMs = 19_999))
        assertEquals(attacker.lowercase(), gate.expireIfDue(nowMs = 20_000))
        assertTrue(gate.tryClaim(legit, nowMs = 20_001) is GattPeerGate.Claim.Accepted)
    }

    @Test
    fun samePeerReconnectDoesNotExtendDeadline() {
        val gate = gate()
        val first = gate.tryClaim(attacker, nowMs = 0) as GattPeerGate.Claim.Accepted
        val again = gate.tryClaim(attacker, nowMs = 15_000) as GattPeerGate.Claim.Accepted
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
        assertTrue(gate.tryClaim(legit, nowMs = 2_001) is GattPeerGate.Claim.Accepted)
        // Releasing a peer that does not hold the slot is a no-op.
        assertFalse(gate.release(attacker, nowMs = 3_000, countAsStall = true))
        assertEquals(legit.lowercase(), gate.pendingAddress())
    }

    @Test
    fun repeatedStallsEarnCooldownButOthersAreUnaffected() {
        val gate = gate()
        repeat(3) { i ->
            val t = i * 30_000L
            assertTrue(gate.tryClaim(attacker, nowMs = t) is GattPeerGate.Claim.Accepted)
            assertEquals(attacker.lowercase(), gate.expireIfDue(nowMs = t + 20_000))
        }
        assertEquals(
            GattPeerGate.Claim.RejectedCooldown,
            gate.tryClaim(attacker, nowMs = 100_000),
        )
        assertTrue(gate.tryClaim(legit, nowMs = 100_000) is GattPeerGate.Claim.Accepted)
        gate.clear()
        // Cooldown is bounded: after it lapses the address may try again.
        assertTrue(gate.tryClaim(attacker, nowMs = 200_000) is GattPeerGate.Claim.Accepted)
    }

    @Test
    fun clearReleasesWithoutPenalty() {
        val gate = gate()
        repeat(2) { i ->
            gate.tryClaim(legit, nowMs = i * 10_000L)
            gate.clear()
        }
        assertNull(gate.pendingAddress())
        assertTrue(gate.tryClaim(legit, nowMs = 30_000) is GattPeerGate.Claim.Accepted)
    }
}
