package com.hamseda.walkie.session

import com.hamseda.walkie.proto.DenyReason

/**
 * Deterministic half-duplex floor control for one-to-one push-to-talk.
 *
 * Exactly one side may hold the floor at a time:
 * - Self presses PTT → [requestFloor]; the peer answers GRANT or DENY.
 * - Peer requests → [onPeerRequest] grants only when the floor is free and
 *   self is not waiting; otherwise denies with [DenyReason.PEER_BUSY].
 * - The grant carries a lease: a crashed peer cannot lock the channel
 *   forever — [checkTimeouts] releases a silent peer, and caps a single
 *   self transmission at [MAX_SELF_TX_MS].
 * - Audio frames from the peer extend its lease (proof of liveness), but
 *   only up to [MAX_PEER_HOLD_MS] of continuous holding: a peer that keeps
 *   streaming past the cap is released locally (further audio is refused)
 *   and cannot immediately re-take the floor during [PEER_CAP_COOLDOWN_MS].
 * - Glare (both sides press PTT at once): the side that loses the
 *   deterministic tie-break yields — it cancels its own request and grants
 *   the peer — so exactly one side transmits instead of both being denied.
 *   The loser re-requests when the peer releases (SessionManager, while PTT
 *   is still held); against an older peer that never yields, SessionManager
 *   retries a DENY with randomized exponential backoff ([retryDelayMs]).
 *   All of this is local behaviour only; the wire protocol is unchanged.
 *
 * Thread safety: every method is synchronized on a private lock, because the
 * controller is driven from the UI thread, the transport reader thread,
 * liveness coroutines, teardown, and the audio executor. Without this, a PTT
 * press racing an inbound FLOOR_REQUEST could grant the floor to both sides
 * at once.
 *
 * Deadlock note: listener callbacks run while holding the controller lock.
 * They only touch lock-free SessionManager paths (StateFlows, codec setup,
 * outbound queue) — never teardownMutex/lifecycleLock and never back into
 * FloorController — so no lock cycle is introduced.
 *
 * Pure logic, no Android dependencies — fully unit-tested.
 */
class FloorController(
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val listener: Listener? = null,
) {
    enum class Holder { NONE, SELF, PEER }

    sealed interface Event {
        /** Peer granted the floor to us — start transmitting. */
        data class GrantedToSelf(val leaseMs: Long) : Event
        /** Self released (or lease expired) — stop transmitting now. */
        data object SelfReleased : Event
        data class Denied(val reason: Byte) : Event
        /** Peer took the floor — expect incoming audio. */
        data object PeerTookFloor : Event
        /** Peer released or timed out — floor is free. */
        data object PeerReleasedFloor : Event
    }

    interface Listener {
        fun onFloorEvent(event: Event)
    }

    /** Guards every field below. */
    private val lock = Any()

    var holder: Holder = Holder.NONE
        get() = synchronized(lock) { field }
        private set
    var selfRequestPending: Boolean = false
        get() = synchronized(lock) { field }
        private set

    private var leaseExpiresAt: Long = 0L
    private var selfTxStartedAt: Long = 0L
    /** When the peer took the floor; bounds continuous holding (see [MAX_PEER_HOLD_MS]). */
    private var peerTxStartedAt: Long = 0L
    /** After a cap release, peer requests are denied until this time. */
    private var peerCooldownUntil: Long = 0L

    /** Self pressed PTT. Returns false if a request is already in flight. */
    fun requestFloor(): Boolean = synchronized(lock) {
        if (selfRequestPending) return false
        if (holder == Holder.SELF) return true // already transmitting
        if (holder == Holder.PEER) {
            listener?.onFloorEvent(Event.Denied(DenyReason.PEER_BUSY))
            return false
        }
        selfRequestPending = true
        return true
    }

    /** Self released PTT (or the UI cancelled). */
    fun cancelRequest(): Unit = synchronized(lock) {
        selfRequestPending = false
    }

    /**
     * GRANT arrived from the peer.
     * @return true if accepted. False means a late/duplicate grant (e.g. PTT
     * was already released): the caller should answer FLOOR_RELEASE when the
     * floor is locally free, so the peer does not wait out its full lease.
     */
    fun onGrant(leaseMs: Long): Boolean = synchronized(lock) {
        if (!selfRequestPending || holder != Holder.NONE) return false
        selfRequestPending = false
        holder = Holder.SELF
        val now = clock()
        selfTxStartedAt = now
        leaseExpiresAt = now + leaseMs.coerceAtMost(MAX_SELF_TX_MS)
        listener?.onFloorEvent(Event.GrantedToSelf(leaseMs))
        return true
    }

    /** DENY arrived from the peer. */
    fun onDeny(reason: Byte): Unit = synchronized(lock) {
        if (!selfRequestPending) return
        selfRequestPending = false
        listener?.onFloorEvent(Event.Denied(reason))
    }

    /**
     * Peer's FLOOR_REQUEST arrived.
     * @param winsGlare deterministic tie-break for simultaneous PTT presses,
     * computed identically on both sides (e.g. identity-ID ordering). When
     * our own request is pending and we lose, we yield: cancel our request
     * and grant the peer, instead of both sides denying each other and
     * nobody transmitting. Defaults to true (legacy deny behaviour) when no
     * tie-break is available.
     * @return true if granted (caller must send GRANT), false if denied.
     */
    fun onPeerRequest(winsGlare: Boolean = true): Boolean = synchronized(lock) {
        val now = clock()
        if (now < peerCooldownUntil) return false
        if (holder != Holder.NONE) return false
        if (selfRequestPending) {
            if (winsGlare) return false
            selfRequestPending = false // yield: peer transmits first
        }
        holder = Holder.PEER
        peerTxStartedAt = now
        leaseExpiresAt = now + PEER_LEASE_MS
        listener?.onFloorEvent(Event.PeerTookFloor)
        return true
    }

    /**
     * Peer's audio frame arrived — proof the peer is alive; extend lease,
     * but never past the continuous-hold cap.
     * @return true if the frame may be played. False when the peer does not
     * hold the floor, or has held it past [MAX_PEER_HOLD_MS] (the floor is
     * released locally and the frame must be dropped).
     */
    fun onPeerAudio(): Boolean = synchronized(lock) {
        if (holder != Holder.PEER) return false
        val now = clock()
        if (now - peerTxStartedAt >= MAX_PEER_HOLD_MS) {
            releasePeerLocked(capped = true, now = now)
            return false
        }
        leaseExpiresAt = minOf(now + PEER_LEASE_MS, peerTxStartedAt + MAX_PEER_HOLD_MS)
        return true
    }

    /** Caller must hold [lock]. Releases the peer, optionally starting the cap cooldown. */
    private fun releasePeerLocked(capped: Boolean, now: Long) {
        holder = Holder.NONE
        peerTxStartedAt = 0L
        if (capped) peerCooldownUntil = now + PEER_CAP_COOLDOWN_MS
        listener?.onFloorEvent(Event.PeerReleasedFloor)
    }

    /** Self released the floor (PTT up / timeout). */
    fun releaseSelf(): Boolean = synchronized(lock) {
        selfRequestPending = false
        if (holder != Holder.SELF) return false
        holder = Holder.NONE
        listener?.onFloorEvent(Event.SelfReleased)
        return true
    }

    /** Peer's FLOOR_RELEASE arrived. */
    fun onPeerRelease(): Unit = synchronized(lock) {
        if (holder != Holder.PEER) return
        releasePeerLocked(capped = false, now = clock())
    }

    /**
     * Enforces leases. Call periodically (e.g. every second) while in
     * session. A silent peer loses the floor; an over-long self
     * transmission is cut.
     */
    fun checkTimeouts(): Unit = synchronized(lock) {
        val now = clock()
        when (holder) {
            Holder.SELF -> if (now >= leaseExpiresAt) {
                holder = Holder.NONE
                selfRequestPending = false
                listener?.onFloorEvent(Event.SelfReleased)
            }
            Holder.PEER -> when {
                // Continuous-hold cap wins over the (audio-extended) lease.
                now - peerTxStartedAt >= MAX_PEER_HOLD_MS ->
                    releasePeerLocked(capped = true, now = now)
                now >= leaseExpiresAt ->
                    releasePeerLocked(capped = false, now = now)
            }
            Holder.NONE -> Unit
        }
    }

    fun reset(): Unit = synchronized(lock) {
        holder = Holder.NONE
        selfRequestPending = false
        leaseExpiresAt = 0L
        selfTxStartedAt = 0L
        peerTxStartedAt = 0L
        peerCooldownUntil = 0L
    }

    companion object {
        /** Lease granted to a peer; extended by each audio frame. */
        const val PEER_LEASE_MS = 15_000L
        /** Lease requested from a peer for our own transmission. */
        const val SELF_LEASE_REQUEST_MS = 30_000L
        /** Hard cap for one continuous self transmission. */
        const val MAX_SELF_TX_MS = 60_000L
        /**
         * Hard cap for one continuous peer transmission, enforced locally
         * even if audio keeps arriving. Slightly above [MAX_SELF_TX_MS] so a
         * well-behaved peer (which caps itself and releases) is never cut
         * off by clock/start offsets; only a peer ignoring its own cap is.
         */
        const val MAX_PEER_HOLD_MS = MAX_SELF_TX_MS + 5_000L
        /** After a cap release, the peer cannot re-take the floor this long. */
        const val PEER_CAP_COOLDOWN_MS = 3_000L
        /** DENY retries while PTT stays held, before giving up. */
        const val MAX_FLOOR_RETRY_ATTEMPTS = 10

        /**
         * Backoff before re-requesting the floor after a DENY while PTT is
         * still held (glare against a peer that does not yield): exponential
         * from 200 ms, capped at 2 s, plus caller-supplied jitter so the two
         * sides do not retry in lockstep and glare forever.
         */
        fun retryDelayMs(attempt: Int, jitterMs: Long): Long {
            val base = minOf(200L shl attempt.coerceIn(0, 10), 2_000L)
            return base + jitterMs.coerceIn(0L, 250L)
        }
    }
}
