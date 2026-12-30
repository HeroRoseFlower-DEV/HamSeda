package com.hamseda.walkie.session

import com.hamseda.walkie.proto.Frame
import com.hamseda.walkie.proto.MessageType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pass-4: a forged KEY_CONFIRM/SAS_CONFIRM must not be able to
 * occupy a single-slot stash and block the legitimate confirm.
 * These tests pin the bounded multi-stash policy SessionManager
 * relies on (arrival-order drain, evict-oldest, seq dedupe,
 * expiry, payload wiping).
 */
class HandshakeConfirmStashTest {

    private fun confirm(seq: Long, fill: Byte = 0x5A): Frame = Frame(
        type = MessageType.KEY_CONFIRM,
        sessionId = ByteArray(8),
        seq = seq,
        timestamp = 0L,
        codecId = 0xFF.toByte(),
        payload = ByteArray(61) { fill },
    )

    @Test
    fun `forged frames ahead of the legitimate one do not block it`() {
        val stash = HandshakeConfirmStash()
        // Attacker races forged confirms in before derivation...
        repeat(5) { i ->
            assertEquals(
                HandshakeConfirmStash.OfferResult.STASHED,
                stash.offer(confirm(seq = 100L + i), nowMs = i.toLong()),
            )
        }
        // ...the legitimate confirm still gets a slot...
        assertEquals(
            HandshakeConfirmStash.OfferResult.STASHED,
            stash.offer(confirm(seq = 7L), nowMs = 10L),
        )
        // ...and drain hands every candidate to the verifier in
        // arrival order, legitimate one included.
        val drained = stash.drain(nowMs = 20L)
        assertEquals(listOf(100L, 101L, 102L, 103L, 104L, 7L), drained.map { it.seq })
        assertEquals(0, stash.size)
    }

    @Test
    fun `when full the oldest is evicted so the legitimate frame gets in`() {
        val stash = HandshakeConfirmStash(maxEntries = 3, ttlMs = 60_000)
        val forged = (0L..2L).map { confirm(seq = it) }
        forged.forEachIndexed { i, frame -> stash.offer(frame, nowMs = i.toLong()) }
        // Pre-filled by the attacker: the real confirm must not be
        // the one refused.
        assertEquals(
            HandshakeConfirmStash.OfferResult.STASHED_EVICTING_OLDEST,
            stash.offer(confirm(seq = 99L), nowMs = 10L),
        )
        assertEquals(listOf(1L, 2L, 99L), stash.drain(nowMs = 11L).map { it.seq })
        // The evicted payload was wiped, not just dropped.
        assertTrue(forged[0].payload.all { it == 0.toByte() })
    }

    @Test
    fun `duplicate sequence numbers are refused a second slot`() {
        val stash = HandshakeConfirmStash(maxEntries = 2, ttlMs = 60_000)
        assertEquals(
            HandshakeConfirmStash.OfferResult.STASHED,
            stash.offer(confirm(seq = 5L), nowMs = 0L),
        )
        // Re-sending the same forged frame must not evict other
        // entries by churn.
        repeat(10) { i ->
            assertEquals(
                HandshakeConfirmStash.OfferResult.DUPLICATE,
                stash.offer(confirm(seq = 5L), nowMs = 1L + i),
            )
        }
        assertEquals(1, stash.size)
        assertEquals(
            HandshakeConfirmStash.OfferResult.STASHED,
            stash.offer(confirm(seq = 6L), nowMs = 20L),
        )
        assertEquals(listOf(5L, 6L), stash.drain(nowMs = 21L).map { it.seq })
    }

    @Test
    fun `expired entries are wiped and never drained`() {
        val stash = HandshakeConfirmStash(maxEntries = 4, ttlMs = 1_000)
        val stale = confirm(seq = 1L)
        stash.offer(stale, nowMs = 0L)
        stash.offer(confirm(seq = 2L), nowMs = 900L)
        val drained = stash.drain(nowMs = 1_001L)
        assertEquals(listOf(2L), drained.map { it.seq })
        assertTrue(stale.payload.all { it == 0.toByte() })
    }

    @Test
    fun `entry exactly at the ttl edge is still drained`() {
        val stash = HandshakeConfirmStash(maxEntries = 4, ttlMs = 1_000)
        stash.offer(confirm(seq = 1L), nowMs = 0L)
        assertEquals(listOf(1L), stash.drain(nowMs = 1_000L).map { it.seq })
    }

    @Test
    fun `offer prunes expired entries instead of evicting live ones`() {
        val stash = HandshakeConfirmStash(maxEntries = 2, ttlMs = 1_000)
        stash.offer(confirm(seq = 1L), nowMs = 0L)
        stash.offer(confirm(seq = 2L), nowMs = 900L)
        // At t=1001 the first entry is expired, so this offer fits
        // without an eviction (and without an auth-failure count).
        assertEquals(
            HandshakeConfirmStash.OfferResult.STASHED,
            stash.offer(confirm(seq = 3L), nowMs = 1_001L),
        )
        assertEquals(listOf(2L, 3L), stash.drain(nowMs = 1_002L).map { it.seq })
    }

    @Test
    fun `clear wipes every held payload`() {
        val stash = HandshakeConfirmStash()
        val frames = (0L..2L).map { confirm(seq = it) }
        frames.forEachIndexed { i, frame -> stash.offer(frame, nowMs = i.toLong()) }
        stash.clear()
        assertEquals(0, stash.size)
        assertTrue(frames.all { frame -> frame.payload.all { it == 0.toByte() } })
        assertTrue(stash.drain(nowMs = 10L).isEmpty())
    }

    @Test
    fun `production bounds hold a full stash of distinct forged frames plus the real one`() {
        val stash = HandshakeConfirmStash()
        repeat(HandshakeConfirmStash.MAX_ENTRIES) { i ->
            stash.offer(confirm(seq = 1_000L + i), nowMs = i.toLong())
        }
        assertEquals(HandshakeConfirmStash.MAX_ENTRIES, stash.size)
        // One more (the legitimate confirm) evicts the oldest
        // forged entry rather than being locked out.
        assertEquals(
            HandshakeConfirmStash.OfferResult.STASHED_EVICTING_OLDEST,
            stash.offer(confirm(seq = 7L), nowMs = 100L),
        )
        val seqs = stash.drain(nowMs = 101L).map { it.seq }
        assertEquals(HandshakeConfirmStash.MAX_ENTRIES, seqs.size)
        assertEquals(7L, seqs.last())
    }
}
