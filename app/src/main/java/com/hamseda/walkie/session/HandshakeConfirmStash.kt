package com.hamseda.walkie.session

import com.hamseda.walkie.proto.Frame
import java.util.ArrayDeque

/**
 * Bounded holding pen for handshake confirmation frames
 * (KEY_CONFIRM / SAS_CONFIRM) that arrive before the local state
 * machine can process them — KEY_CONFIRM before key derivation,
 * SAS_CONFIRM before the peer KEY_CONFIRM has been verified.
 *
 * Why not a single slot (pass-4 audit): the pre-derivation
 * KEY_CONFIRM cannot be authenticated yet (no session keys), so a
 * single first-wins slot let ONE forged frame occupy the stash;
 * the legitimate confirm that followed was dropped as a
 * "duplicate", and at derivation time the forged frame failed
 * authentication and killed the handshake. One unauthenticated
 * frame was a complete handshake DoS.
 *
 * Policy:
 * - Up to [maxEntries] frames are held, in arrival order. The
 *   caller drains them when processing becomes possible and tries
 *   each in turn: forged entries fail AEAD and are discarded, the
 *   legitimate one authenticates. Forged frames therefore cannot
 *   block the real one unless they also evict it (below).
 * - When full, the OLDEST entry is evicted (and its payload
 *   wiped) to make room for the newest. Rejecting the newest
 *   instead would let an attacker pre-fill the stash before the
 *   legitimate frame arrives and lock it out; evict-oldest means
 *   the legitimate frame always gets in, and evicting it again
 *   requires a sustained flood of [maxEntries] further frames
 *   inside the short pre-derivation window. The caller counts
 *   evictions toward the auth-failure cap, so such a flood trips
 *   the same 512-in-10 s teardown as any other fake-frame flood
 *   instead of silently churning forever.
 * - Exact sequence-number duplicates are refused: a legitimate
 *   peer sends each confirm once with a fresh sequence number, so
 *   a repeated seq is a replay/copy and must not consume slots
 *   (or evict distinct entries) by being re-sent.
 * - Entries expire after [ttlMs]. The legitimate confirm is sent
 *   as soon as the peer derives keys, so it is processed within
 *   moments; anything older is stale (or forged long before the
 *   peer could have derived) and is wiped instead of tried.
 *
 * Payload ownership: [offer] takes ownership of the frame on
 * [OfferResult.STASHED]/[OfferResult.STASHED_EVICTING_OLDEST];
 * on [OfferResult.DUPLICATE] the caller still owns (and must
 * wipe) the frame. [drain] hands ownership of the returned
 * frames to the caller; expired/evicted/cleared payloads are
 * wiped here.
 *
 * Not thread-safe by design: SessionManager only touches the
 * stashes under its handshake frame lock (teardown/close clear
 * them after the frame collector is detached).
 */
internal class HandshakeConfirmStash(
    private val maxEntries: Int = MAX_ENTRIES,
    private val ttlMs: Long = TTL_MS,
) {
    enum class OfferResult {
        /** Frame held; stash was not full. */
        STASHED,

        /** Frame held; the oldest entry was evicted (and wiped) to make room. */
        STASHED_EVICTING_OLDEST,

        /** Same sequence number already held; frame refused, caller wipes it. */
        DUPLICATE,
    }

    private class Entry(val frame: Frame, val arrivedAtMs: Long)

    private val entries = ArrayDeque<Entry>()

    val size: Int get() = entries.size

    fun offer(frame: Frame, nowMs: Long): OfferResult {
        pruneExpired(nowMs)
        if (entries.any { it.frame.seq == frame.seq }) return OfferResult.DUPLICATE
        var evicted = false
        while (entries.size >= maxEntries) {
            entries.removeFirst().frame.payload.fill(0)
            evicted = true
        }
        entries.addLast(Entry(frame, nowMs))
        return if (evicted) OfferResult.STASHED_EVICTING_OLDEST else OfferResult.STASHED
    }

    /**
     * Removes and returns all unexpired frames in arrival order.
     * Expired entries are wiped and dropped. The stash is empty
     * afterwards either way.
     */
    fun drain(nowMs: Long): List<Frame> {
        pruneExpired(nowMs)
        val out = entries.map { it.frame }
        entries.clear()
        return out
    }

    /** Wipes and drops every held frame (teardown / new attempt). */
    fun clear() {
        while (entries.isNotEmpty()) entries.removeFirst().frame.payload.fill(0)
    }

    private fun pruneExpired(nowMs: Long) {
        // Entries are in arrival order; a monotonic clock means the
        // expired ones are always a prefix. A stale (backwards)
        // timestamp keeps everything rather than expiring the
        // legitimate frame early.
        while (true) {
            val oldest = entries.peekFirst() ?: return
            if (nowMs - oldest.arrivedAtMs <= ttlMs) return
            entries.removeFirst().frame.payload.fill(0)
        }
    }

    companion object {
        /**
         * 16 slots: a legitimate peer sends exactly one confirm, so
         * this is purely attacker headroom — enough that forged
         * frames cannot crowd out the real one without a flood
         * that the auth-failure cap then bounds. Memory is trivial
         * (confirm frames are ~61 sealed bytes; the caller rejects
         * any other size before offering).
         */
        const val MAX_ENTRIES = 16

        /**
         * A confirm that cannot be processed within 15 s of
         * arrival belongs to a handshake that is already dead or
         * dying (the whole handshake deadline is 30 s); trying it
         * later could only resurrect stale state.
         */
        const val TTL_MS = 15_000L
    }
}
