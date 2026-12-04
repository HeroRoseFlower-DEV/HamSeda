package com.hamseda.walkie.audio

import java.util.TreeMap

/**
 * Adaptive jitter buffer for 20 ms voice frames.
 *
 * - Buffers [targetFrames] (default ~60 ms) before first playout to improve
 *   resilience to short wireless scheduling jitter.
 * - Drops stale frames and caps the queue; old speech is discarded rather
 *   than replayed long after it was spoken.
 * - When a packet is missing, waits only [maxWaitMs] before concealment so
 *   one gap cannot stall playout for a long interval.
 *
 * [nowMs] is injectable for deterministic unit tests.
 */
class JitterBuffer(
    targetFrames: Int = 3,
    private val maxFrames: Int = 8,
    private val maxLateMs: Long = 180,
    maxWaitMs: Long = 40,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    @Volatile private var targetFrames: Int = targetFrames.coerceIn(1, maxFrames.coerceAtLeast(1))
    @Volatile private var maxWaitMs: Long = maxWaitMs.coerceIn(MIN_ADAPTIVE_WAIT_MS, MAX_ADAPTIVE_WAIT_MS)
    data class Packet(val seq: Long, val receivedAt: Long, val payload: ByteArray)

    sealed interface TakeResult {
        data class Frame(val packet: Packet) : TakeResult
        /**
         * Expected seq missing; waited [maxWaitMs] — advance the playhead.
         * [nextPacketForFec] is a wiped-by-caller copy of the next payload only
         * when exactly one frame is missing and Opus may recover it via LBRR.
         */
        data class Lost(
            val skippedSeq: Long,
            val nextPacketForFec: ByteArray? = null,
        ) : TakeResult
        /** Nothing to play yet (initial buffering or empty). */
        data object NotReady : TakeResult
    }

    private val queue = TreeMap<Long, Packet>()
    private var nextSeq: Long = -1 // -1 = not started
    private var waitStartedAt: Long = 0
    private var primed = false

    /**
     * Change the buffering trade-off without replacing the live queue or
     * resetting decoder/playout sequence state. The values are intentionally
     * bounded so a bad metric can never create unbounded voice latency.
     */
    fun updateNetworkTuning(targetFrames: Int, maxWaitMs: Long) {
        val safeTarget = targetFrames.coerceIn(1, maxFrames.coerceAtLeast(1))
        val safeWait = maxWaitMs.coerceIn(MIN_ADAPTIVE_WAIT_MS, MAX_ADAPTIVE_WAIT_MS)
        // The receive thread may report quality at 50 frames/s. Avoid taking
        // the playout queue monitor on every frame when the profile is stable.
        if (this.targetFrames == safeTarget && this.maxWaitMs == safeWait) return
        synchronized(this) {
            this.targetFrames = safeTarget
            this.maxWaitMs = safeWait
        }
    }

    var received: Long = 0; private set
    var played: Long = 0; private set
    var droppedStale: Long = 0; private set
    var lost: Long = 0; private set

    @Synchronized
    fun push(seq: Long, payload: ByteArray) {
        received++
        val now = nowMs()
        // HS-10: validate the frame BEFORE making room. A stale or duplicate
        // frame must not evict a useful queued frame. Eviction policy: when
        // full, drop the OLDEST queued frame (lowest seq) to make room for a
        // validated newer frame — this bounds memory and latency.
        if (nextSeq != -1L && seq < nextSeq) {
            droppedStale++ // too late to play; drop without evicting
            return
        }
        if (queue.containsKey(seq)) {
            droppedStale++ // duplicate; drop without evicting
            return
        }
        if (queue.size >= maxFrames) {
            // Runaway protection: drop the oldest queued frame. If it was the
            // expected frame, advance the playhead now; otherwise one evicted
            // packet can make playback wait one maxWaitMs interval per stale seq.
            val evicted = queue.pollFirstEntry()
            if (evicted != null) {
                if (nextSeq != -1L && evicted.key >= nextSeq) {
                    nextSeq = evicted.key + 1
                    waitStartedAt = now
                }
                evicted.value.payload.fill(0)
                droppedStale++
            }
        }
        // The caller can clear its decrypted input after this queue-owned copy is made.
        queue[seq] = Packet(seq, now, payload.copyOf())
    }

    @Synchronized
    fun takeNext(): TakeResult {
        val now = nowMs()
        // Expire stale head frames.
        while (true) {
            val head = queue.firstEntry() ?: break
            if (now - head.value.receivedAt > maxLateMs) {
                queue.pollFirstEntry()
                head.value.payload.fill(0)
                droppedStale++
                if (nextSeq != -1L && head.key >= nextSeq) nextSeq = head.key + 1
            } else break
        }
        if (!primed) {
            if (queue.size < targetFrames) return TakeResult.NotReady
            primed = true
            nextSeq = queue.firstKey()
            waitStartedAt = now
        }
        val head = queue.firstEntry() ?: run {
            // Queue drained mid-stream: wait briefly, then re-prime.
            if (now - waitStartedAt > maxWaitMs * 3) {
                primed = false
                nextSeq = -1
            }
            return TakeResult.NotReady
        }
        if (head.key == nextSeq) {
            queue.pollFirstEntry()
            nextSeq++
            played++
            waitStartedAt = now
            return TakeResult.Frame(head.value)
        }
        if (head.key > nextSeq) {
            // Gap: expected frame missing.
            if (now - waitStartedAt >= maxWaitMs) {
                val skipped = nextSeq
                // Opus in-band FEC can reconstruct only the immediately
                // preceding frame. Never hand a farther-future packet to FEC.
                val fecPacket = if (head.key == nextSeq + 1L) {
                    head.value.payload.copyOf()
                } else {
                    null
                }
                nextSeq++
                lost++
                waitStartedAt = now
                return TakeResult.Lost(skipped, fecPacket)
            }
            return TakeResult.NotReady
        }
        // head.key < nextSeq: stale duplicate, drop.
        queue.pollFirstEntry()
        head.value.payload.fill(0)
        droppedStale++
        return takeNext()
    }

    @Synchronized
    fun reset() {
        queue.values.forEach { it.payload.fill(0) }
        queue.clear()
        nextSeq = -1
        primed = false
        received = 0; played = 0; droppedStale = 0; lost = 0
    }

    @Synchronized
    fun bufferedFrames(): Int = queue.size

    private companion object {
        const val MIN_ADAPTIVE_WAIT_MS = 20L
        const val MAX_ADAPTIVE_WAIT_MS = 120L
    }
}
