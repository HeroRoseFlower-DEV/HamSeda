package com.hamseda.walkie.audio

import java.util.TreeMap
import java.util.TreeSet

/**
 * Adaptive jitter buffer for 20 ms voice frames.
 *
 * - Buffers [targetFrames] (default ~60 ms) before first playout to improve
 *   resilience to short wireless scheduling jitter.
 * - Drops stale frames and caps the queue; old speech is discarded rather
 *   than replayed long after it was spoken.
 * - When a packet is missing, waits only [maxWaitMs] before concealment so
 *   one gap cannot stall playout for a long interval. The default wait is
 *   one frame period (20 ms): by the time a gap is visible the following
 *   frame is already buffered, so a longer wait only inserts an output
 *   underrun ahead of the concealment frame instead of improving recovery.
 * - A frame that is evicted for capacity or expires as stale *after*
 *   playout has primed is never skipped silently: its sequence number is
 *   recorded as declared-lost and [takeNext] emits [TakeResult.Lost] for
 *   it in sequence order (with the next packet's FEC payload when exactly
 *   that one frame is missing), so the decoder/concealment cadence stays
 *   one output frame per missing input frame. Concealment debt from a
 *   huge sequence jump is collapsed to at most [maxFrames] Lost results;
 *   older missing sequence numbers in such a jump are ancient speech and
 *   are skipped to keep playback fresh.
 *
 * [nowMs] is injectable for deterministic unit tests.
 *
 * Sequence numbers come from the session layer. Giving audio frames
 * their own explicit sequence prefix on the wire would decouple this
 * buffer from session sequence allocation, but that is an incompatible
 * protocol change and is deliberately future work, not done here.
 */
class JitterBuffer(
    private val targetFrames: Int = 3,
    private val maxFrames: Int = 8,
    private val maxLateMs: Long = 180,
    private val maxWaitMs: Long = 20,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    init {
        require(targetFrames >= 1) { "targetFrames must be >= 1, was $targetFrames" }
        require(maxFrames >= targetFrames) {
            "maxFrames ($maxFrames) must be >= targetFrames ($targetFrames)"
        }
        require(maxLateMs >= 0) { "maxLateMs must be >= 0, was $maxLateMs" }
        require(maxWaitMs >= 0) { "maxWaitMs must be >= 0, was $maxWaitMs" }
    }

    data class Packet(val seq: Long, val receivedAt: Long, val payload: ByteArray)

    sealed interface TakeResult {
        data class Frame(val packet: Packet) : TakeResult
        /**
         * Expected seq missing; waited [maxWaitMs] (or the frame was
         * evicted/expired after priming) — advance the playhead.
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
    /**
     * Sequence numbers known to be unplayable (evicted/expired after
     * priming) that [takeNext] still owes a [TakeResult.Lost] for, in
     * order. Bounded by the collapse rule in [declareLostThrough].
     */
    private val declaredLost = TreeSet<Long>()
    private var nextSeq: Long = -1 // -1 = not started
    private var waitStartedAt: Long = 0
    private var primed = false

    // Written under the buffer lock, read from diagnostics threads.
    @Volatile var received: Long = 0; private set
    @Volatile var played: Long = 0; private set
    @Volatile var droppedStale: Long = 0; private set
    @Volatile var lost: Long = 0; private set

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
        var evictedSeq: Long? = null
        if (queue.size >= maxFrames) {
            val evicted = queue.pollFirstEntry()
            if (evicted != null) {
                evictedSeq = evicted.key
                evicted.value.payload.fill(0)
                droppedStale++
            }
        }
        // The caller can clear its decrypted input after this queue-owned copy is made.
        queue[seq] = Packet(seq, now, payload.copyOf())
        // A frame that arrived after all is playable again, even if an
        // earlier eviction/expiry had declared its seq lost.
        declaredLost.remove(seq)
        val evicted = evictedSeq
        if (evicted != null && primed && nextSeq != -1L && evicted >= nextSeq) {
            // The evicted frame (and any gap before it) is owed a Lost
            // result in sequence order instead of a silent playhead jump.
            // Sequence numbers still queued (e.g. the just-inserted frame
            // filled part of the gap) are not lost.
            declareLostThrough(evicted)
            declaredLost.removeAll(queue.keys)
        }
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
                if (primed && nextSeq != -1L && head.key >= nextSeq) {
                    // The expected frame expired: owe Lost result(s) for it
                    // (and any gap before it) instead of silently advancing.
                    declareLostThrough(head.key)
                    declaredLost.removeAll(queue.keys)
                }
            } else break
        }
        if (!primed) {
            if (queue.size < targetFrames) return TakeResult.NotReady
            primed = true
            nextSeq = queue.firstKey()
            waitStartedAt = now
        }
        // Declared-lost sequence numbers are emitted in order, before any
        // later frame, one per call; the playback worker paces each
        // concealment frame to one 20 ms output slot.
        if (declaredLost.contains(nextSeq)) {
            declaredLost.remove(nextSeq)
            return lostResult(now)
        }
        val head = queue.firstEntry() ?: run {
            // Queue drained mid-stream: wait briefly, then re-prime.
            if (now - waitStartedAt > maxWaitMs * 3) {
                primed = false
                nextSeq = -1
                declaredLost.clear()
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
            // Gap: expected frame missing. Collapse an enormous jump so a
            // sequence discontinuity cannot queue unbounded concealment;
            // at most maxFrames Lost results are owed for one gap.
            if (head.key - nextSeq > maxFrames) {
                nextSeq = head.key - maxFrames
                declaredLost.removeAll { it < nextSeq }
            }
            if (now - waitStartedAt >= maxWaitMs) {
                return lostResult(now)
            }
            return TakeResult.NotReady
        }
        // head.key < nextSeq: stale duplicate, drop.
        queue.pollFirstEntry()
        head.value.payload.fill(0)
        droppedStale++
        return takeNext()
    }

    /**
     * Records every sequence number from [nextSeq] through [throughSeq]
     * as declared-lost, collapsing the range to the newest [maxFrames]
     * entries (and advancing [nextSeq] past the collapsed prefix) so a
     * huge discontinuity cannot create unbounded concealment debt.
     */
    private fun declareLostThrough(throughSeq: Long) {
        val firstOwed = maxOf(nextSeq, throughSeq - maxFrames + 1)
        if (firstOwed > nextSeq) {
            nextSeq = firstOwed
            declaredLost.removeAll { it < nextSeq }
        }
        for (seq in firstOwed..throughSeq) declaredLost.add(seq)
    }

    /** Emits [TakeResult.Lost] for [nextSeq] and advances the playhead. */
    private fun lostResult(now: Long): TakeResult.Lost {
        val skipped = nextSeq
        val head = queue.firstEntry()
        // Opus in-band FEC can reconstruct only the immediately
        // preceding frame. Never hand a farther-future packet to FEC.
        val fecPacket = if (head != null && head.key == nextSeq + 1L) {
            head.value.payload.copyOf()
        } else {
            null
        }
        nextSeq++
        lost++
        waitStartedAt = now
        return TakeResult.Lost(skipped, fecPacket)
    }

    @Synchronized
    fun reset() {
        queue.values.forEach { it.payload.fill(0) }
        queue.clear()
        declaredLost.clear()
        nextSeq = -1
        primed = false
        waitStartedAt = 0
        received = 0; played = 0; droppedStale = 0; lost = 0
    }

    @Synchronized
    fun bufferedFrames(): Int = queue.size
}
