package com.hamseda.walkie

import com.hamseda.walkie.audio.JitterBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class JitterBufferTest {

    private class Clock(var now: Long = 0) {
        fun get(): Long = now
    }

    private fun payload(s: Long) = byteArrayOf(s.toByte())

    @Test
    fun `primes before first playout then plays in order`() {
        val clock = Clock()
        val jb = JitterBuffer(targetFrames = 3, nowMs = clock::get)
        jb.push(0, payload(0))
        jb.push(1, payload(1))
        assertTrue(jb.takeNext() is JitterBuffer.TakeResult.NotReady)
        jb.push(2, payload(2))
        val r = jb.takeNext()
        assertTrue(r is JitterBuffer.TakeResult.Frame)
        assertEquals(0L, (r as JitterBuffer.TakeResult.Frame).packet.seq)
        assertEquals(1L, (jb.takeNext() as JitterBuffer.TakeResult.Frame).packet.seq)
    }

    @Test
    fun `default buffer primes at 60ms and abandons a gap promptly`() {
        val clock = Clock()
        val jb = JitterBuffer(nowMs = clock::get)
        jb.push(0, payload(0))
        jb.push(2, payload(2))
        assertTrue(jb.takeNext() is JitterBuffer.TakeResult.NotReady)
        jb.push(3, payload(3))
        assertEquals(0L, (jb.takeNext() as JitterBuffer.TakeResult.Frame).packet.seq)
        assertTrue(jb.takeNext() is JitterBuffer.TakeResult.NotReady)

        // Default gap wait is one 20 ms frame period.
        clock.now += 19
        assertTrue(jb.takeNext() is JitterBuffer.TakeResult.NotReady)
        clock.now += 1
        val lost = jb.takeNext()
        assertTrue(lost is JitterBuffer.TakeResult.Lost)
        val lostResult = lost as JitterBuffer.TakeResult.Lost
        assertEquals(1L, lostResult.skippedSeq)
        assertTrue(lostResult.nextPacketForFec?.contentEquals(payload(2)) == true)
        lostResult.nextPacketForFec?.fill(0) // copy is independent; queued packet remains intact
        assertEquals(2L, (jb.takeNext() as JitterBuffer.TakeResult.Frame).packet.seq)
    }

    @Test
    fun `gap becomes Lost after max wait`() {
        val clock = Clock()
        val jb = JitterBuffer(targetFrames = 2, maxWaitMs = 100, nowMs = clock::get)
        jb.push(0, payload(0))
        jb.push(2, payload(2)) // seq 1 missing
        assertEquals(0L, (jb.takeNext() as JitterBuffer.TakeResult.Frame).packet.seq)
        assertTrue(jb.takeNext() is JitterBuffer.TakeResult.NotReady) // waiting
        clock.now += 150
        val lost = jb.takeNext()
        assertTrue(lost is JitterBuffer.TakeResult.Lost)
        val lostResult = lost as JitterBuffer.TakeResult.Lost
        assertEquals(1L, lostResult.skippedSeq)
        assertTrue(lostResult.nextPacketForFec?.contentEquals(payload(2)) == true)
        lostResult.nextPacketForFec?.fill(0)
        // Stream continues with seq 2 afterwards.
        assertEquals(2L, (jb.takeNext() as JitterBuffer.TakeResult.Frame).packet.seq)
        assertEquals(1L, jb.lost)
    }

    @Test
    fun `late fill of the gap is played if it arrives in time`() {
        val clock = Clock()
        val jb = JitterBuffer(targetFrames = 2, maxWaitMs = 100, nowMs = clock::get)
        jb.push(0, payload(0))
        jb.push(2, payload(2))
        jb.takeNext() // plays 0
        jb.push(1, payload(1)) // gap filled before timeout
        assertEquals(1L, (jb.takeNext() as JitterBuffer.TakeResult.Frame).packet.seq)
        assertEquals(2L, (jb.takeNext() as JitterBuffer.TakeResult.Frame).packet.seq)
    }

    @Test
    fun `stale frames are dropped`() {
        val clock = Clock()
        val jb = JitterBuffer(targetFrames = 1, maxLateMs = 200, nowMs = clock::get)
        jb.push(0, payload(0))
        clock.now += 500 // head goes stale
        jb.push(1, payload(1))
        val r = jb.takeNext()
        // Frame 0 expired; playback starts at 1.
        assertTrue(r is JitterBuffer.TakeResult.Frame)
        assertEquals(1L, (r as JitterBuffer.TakeResult.Frame).packet.seq)
        assertEquals(1L, jb.droppedStale)
    }

    @Test
    fun `queue is capped - no runaway buffering`() {
        val clock = Clock()
        val jb = JitterBuffer(targetFrames = 10, maxFrames = 10, nowMs = clock::get)
        repeat(50) { jb.push(it.toLong(), payload(it.toLong())) }
        assertTrue(jb.bufferedFrames() <= 10)
    }

    @Test
    fun `stats track receive play drop`() {
        val clock = Clock()
        val jb = JitterBuffer(targetFrames = 1, nowMs = clock::get)
        jb.push(0, payload(0))
        jb.takeNext()
        assertEquals(1L, jb.received)
        assertEquals(1L, jb.played)
    }

    @Test
    fun `hs10 stale frame at full buffer does not evict useful frame`() {
        val clock = Clock()
        val jb = JitterBuffer(targetFrames = 2, maxFrames = 4, nowMs = clock::get)
        // Prime: seqs 0,1 → take 0 → nextSeq=1.
        jb.push(0, payload(0))
        jb.push(1, payload(1))
        val first = jb.takeNext()
        assertTrue(first is JitterBuffer.TakeResult.Frame)
        // Fill to maxFrames=4: queue holds 1,2,3,4.
        jb.push(2, payload(2))
        jb.push(3, payload(3))
        jb.push(4, payload(4))
        assertEquals(4, jb.bufferedFrames())
        val droppedBefore = jb.droppedStale
        // Stale frame (seq 0 < nextSeq=1) at a FULL buffer.
        // Old code evicted the useful seq-1 frame first, then dropped stale.
        // New code drops stale without evicting.
        jb.push(0, payload(0))
        assertEquals(droppedBefore + 1, jb.droppedStale)
        assertEquals(4, jb.bufferedFrames())
        // Seq 1 survived (was not evicted).
        val next = jb.takeNext()
        assertTrue(next is JitterBuffer.TakeResult.Frame)
        assertEquals(1L, (next as JitterBuffer.TakeResult.Frame).packet.seq)
    }

    @Test
    fun `hs10 duplicate at full buffer does not evict`() {
        val clock = Clock()
        val jb = JitterBuffer(targetFrames = 2, maxFrames = 4, nowMs = clock::get)
        jb.push(0, payload(0))
        jb.push(1, payload(1))
        jb.takeNext()
        jb.push(2, payload(2))
        jb.push(3, payload(3))
        jb.push(4, payload(4))
        assertEquals(4, jb.bufferedFrames())
        val droppedBefore = jb.droppedStale
        // Duplicate of queued seq 2.
        jb.push(2, payload(2))
        assertEquals(droppedBefore + 1, jb.droppedStale)
        assertEquals(4, jb.bufferedFrames())
    }
    @Test
    fun `hs12 queue overflow emits Lost with FEC for an evicted expected frame`() {
        val clock = Clock()
        val jb = JitterBuffer(targetFrames = 2, maxFrames = 3, maxWaitMs = 100, nowMs = clock::get)
        jb.push(0, payload(0))
        jb.push(1, payload(1))
        jb.push(2, payload(2))
        assertEquals(0L, (jb.takeNext() as JitterBuffer.TakeResult.Frame).packet.seq)
        // Queue is [1,2,3], nextSeq=1. Pushing 4 evicts expected seq 1.
        jb.push(3, payload(3))
        jb.push(4, payload(4))
        // No timeout wait and no silent skip: Lost(1) immediately, with
        // seq 2's payload for FEC since exactly one frame is missing.
        val lost = jb.takeNext()
        assertTrue(lost is JitterBuffer.TakeResult.Lost)
        val lostResult = lost as JitterBuffer.TakeResult.Lost
        assertEquals(1L, lostResult.skippedSeq)
        assertTrue(lostResult.nextPacketForFec?.contentEquals(payload(2)) == true)
        lostResult.nextPacketForFec?.fill(0) // copy; queued seq 2 stays intact
        assertEquals(2L, (jb.takeNext() as JitterBuffer.TakeResult.Frame).packet.seq)
        assertEquals(1L, jb.lost)
    }

    @Test
    fun `stale expiry of expected frame emits Lost with FEC`() {
        val clock = Clock()
        val jb = JitterBuffer(targetFrames = 2, maxLateMs = 180, nowMs = clock::get)
        jb.push(0, payload(0))
        jb.push(1, payload(1))
        assertEquals(0L, (jb.takeNext() as JitterBuffer.TakeResult.Frame).packet.seq)
        clock.now += 100
        jb.push(2, payload(2)) // fresh
        clock.now += 100 // seq 1 is now 200 ms old (stale), seq 2 is 100 ms
        val lost = jb.takeNext()
        assertTrue(lost is JitterBuffer.TakeResult.Lost)
        val lostResult = lost as JitterBuffer.TakeResult.Lost
        assertEquals(1L, lostResult.skippedSeq)
        assertTrue(lostResult.nextPacketForFec?.contentEquals(payload(2)) == true)
        lostResult.nextPacketForFec?.fill(0)
        assertEquals(2L, (jb.takeNext() as JitterBuffer.TakeResult.Frame).packet.seq)
        assertEquals(1L, jb.lost)
        assertEquals(1L, jb.droppedStale)
    }

    @Test
    fun `eviction across a gap emits Lost in order with FEC only for the last missing`() {
        val clock = Clock()
        val jb = JitterBuffer(targetFrames = 2, maxFrames = 3, maxWaitMs = 20, nowMs = clock::get)
        jb.push(0, payload(0))
        jb.push(1, payload(1))
        assertEquals(0L, (jb.takeNext() as JitterBuffer.TakeResult.Frame).packet.seq)
        // nextSeq=1; queue becomes [1,3,4], then pushing 5 evicts seq 1.
        jb.push(3, payload(3))
        jb.push(4, payload(4))
        jb.push(5, payload(5))
        // Lost(1): head is 3, two frames missing, so no FEC payload.
        val lost1 = jb.takeNext() as JitterBuffer.TakeResult.Lost
        assertEquals(1L, lost1.skippedSeq)
        assertNull(lost1.nextPacketForFec)
        // Gap for seq 2 waits one frame period, then Lost(2) with FEC
        // from seq 3 (exactly one missing at that point).
        assertTrue(jb.takeNext() is JitterBuffer.TakeResult.NotReady)
        clock.now += 20
        val lost2 = jb.takeNext() as JitterBuffer.TakeResult.Lost
        assertEquals(2L, lost2.skippedSeq)
        assertTrue(lost2.nextPacketForFec?.contentEquals(payload(3)) == true)
        assertEquals(3L, (jb.takeNext() as JitterBuffer.TakeResult.Frame).packet.seq)
        assertEquals(2L, jb.lost)
    }

    @Test
    fun `huge sequence jump collapses concealment debt`() {
        val clock = Clock()
        val jb = JitterBuffer(targetFrames = 2, maxFrames = 8, maxWaitMs = 20, nowMs = clock::get)
        jb.push(0, payload(0))
        jb.push(100, payload(100))
        assertEquals(0L, (jb.takeNext() as JitterBuffer.TakeResult.Frame).packet.seq)
        // Gap of 99 collapses to at most maxFrames Lost results.
        var lostCount = 0
        var firstSkipped = -1L
        repeat(20) {
            clock.now += 20
            when (val r = jb.takeNext()) {
                is JitterBuffer.TakeResult.Lost -> {
                    if (firstSkipped == -1L) firstSkipped = r.skippedSeq
                    lostCount++
                }
                is JitterBuffer.TakeResult.Frame -> {
                    assertEquals(100L, r.packet.seq)
                    assertEquals(92L, firstSkipped)
                    assertEquals(8, lostCount)
                    return
                }
                JitterBuffer.TakeResult.NotReady -> Unit
            }
        }
        throw AssertionError("frame 100 never played")
    }

    @Test
    fun `invalid constructor parameters throw`() {
        assertThrows(IllegalArgumentException::class.java) { JitterBuffer(targetFrames = 0) }
        assertThrows(IllegalArgumentException::class.java) { JitterBuffer(targetFrames = -1) }
        assertThrows(IllegalArgumentException::class.java) {
            JitterBuffer(targetFrames = 4, maxFrames = 3)
        }
        assertThrows(IllegalArgumentException::class.java) { JitterBuffer(maxFrames = 0) }
        assertThrows(IllegalArgumentException::class.java) { JitterBuffer(maxLateMs = -1) }
        assertThrows(IllegalArgumentException::class.java) { JitterBuffer(maxWaitMs = -1) }
        // Boundary values are valid.
        JitterBuffer(targetFrames = 1, maxFrames = 1, maxLateMs = 0, maxWaitMs = 0)
    }


    @Test
    fun `jitter buffer keeps its own payload copy`() {
        val clock = Clock()
        val jb = JitterBuffer(targetFrames = 1, nowMs = clock::get)
        val callerBuffer = byteArrayOf(7)
        jb.push(0, callerBuffer)
        callerBuffer.fill(0)
        val packet = (jb.takeNext() as JitterBuffer.TakeResult.Frame).packet
        assertEquals(7, packet.payload[0].toInt())
    }

}

