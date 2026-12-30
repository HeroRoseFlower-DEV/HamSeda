package com.hamseda.walkie.transport

import com.hamseda.walkie.proto.MessageType
import com.hamseda.walkie.proto.Protocol
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure, Android-free guard policies for the transports. Kept separate from
 * the radio code so the decision logic is JVM-unit-testable: Wi-Fi Direct
 * group-adoption identity, LE write-stall detection, the unauthenticated
 * pending-peer slot shared by the LE GATT, Classic RFCOMM and Wi-Fi-owner
 * TCP listeners, the stream listeners' HELLO-preamble check, the Wi-Fi
 * owner accept-loop budget, and discovered-peer expiry.
 */

// ---------------------------------------------------------- Wi-Fi Direct

/** Whether a formed Wi-Fi P2P group provably contains exactly the selected peer. */
internal enum class P2pGroupMatch {
    /** The group contains the selected peer and nobody else. */
    MATCH,

    /** The group provably contains a different (or additional) device. */
    MISMATCH,

    /**
     * Group membership could not be determined (no group info, empty member
     * list, masked addresses). Callers that did not invite the peer must not
     * adopt on UNKNOWN; callers that did invite the selected peer may treat
     * it as "no positive evidence of a wrong group".
     */
    UNKNOWN,
}

internal object P2pGroupAdoptionPolicy {

    /**
     * Decide whether an already-formed P2P group may be adopted for a
     * connection to [selectedPeerAddress].
     *
     * [isGroupOwner] is this device's role in the group, [ownerAddress] the
     * group owner's P2P device address, and [clientAddresses] the group's
     * client list. In a two-device group the client list holds exactly one
     * entry: the peer when we are the owner, or us when the peer is.
     */
    fun evaluate(
        selectedPeerAddress: String?,
        isGroupOwner: Boolean,
        ownerAddress: String?,
        clientAddresses: List<String?>,
    ): P2pGroupMatch {
        val selected = normalize(selectedPeerAddress) ?: return P2pGroupMatch.UNKNOWN
        val clients = clientAddresses.mapNotNull(::normalize)
        return if (isGroupOwner) {
            when {
                clients.isEmpty() -> P2pGroupMatch.UNKNOWN
                clients == listOf(selected) -> P2pGroupMatch.MATCH
                else -> P2pGroupMatch.MISMATCH
            }
        } else {
            val owner = normalize(ownerAddress) ?: return P2pGroupMatch.UNKNOWN
            when {
                owner != selected -> P2pGroupMatch.MISMATCH
                // Owner is the selected peer; the sole client must be us.
                // An empty list means membership has not been published yet,
                // and the owner appearing as its own client is inconsistent
                // framework data — neither proves the group is ours alone.
                clients.isEmpty() || clients == listOf(selected) -> P2pGroupMatch.UNKNOWN
                clients.size == 1 -> P2pGroupMatch.MATCH
                else -> P2pGroupMatch.MISMATCH
            }
        }
    }

    /** Lower-cased usable MAC, or null for blank/masked placeholder addresses. */
    private fun normalize(address: String?): String? {
        val normalized = address?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        if (normalized == "02:00:00:00:00:00" || normalized == "00:00:00:00:00:00") return null
        return normalized
    }
}

// ------------------------------------------------------------- LE writes

/**
 * Progress-aware stall guard for one blocking stream write.
 *
 * The previous LE watchdog fired purely on elapsed time since the write
 * started: a batch that was still making progress on the slow Coded PHY, or
 * a write that completed in the same instant the deadline expired, could get
 * a healthy connection torn down. This guard fires only when no frame has
 * completed for the whole stall window, the write has not already finished,
 * and the connection generation/socket are still the ones the write started
 * on. Exactly one of [tryFinish] / a firing [tryFire] wins.
 *
 * [externalLastProgressNanos] lets the transport share progress across
 * concurrent senders: a sender queued behind another sender's in-progress
 * write is not stalled while that write keeps completing frames.
 */
internal class WriteStallGuard(startNanos: Long) {
    private val finished = AtomicBoolean(false)

    @Volatile
    private var lastProgressNanos: Long = startNanos

    /** Record that one frame of this write reached the stream. */
    fun recordProgress(nowNanos: Long) {
        if (!finished.get() && nowNanos > lastProgressNanos) {
            lastProgressNanos = nowNanos
        }
    }

    /**
     * Mark the write finished (completed, failed, or aborted by the caller).
     * Returns false when the watchdog already fired — the caller must then
     * treat the write as not delivered even if the stream call returned.
     */
    fun tryFinish(): Boolean = finished.compareAndSet(false, true)

    val didFire: Boolean get() = finished.get()

    /**
     * Attempt to fire the watchdog at [nowNanos]. Fires only on a real stall:
     * still the current generation and socket, and no progress (own or
     * shared) for at least [stallTimeoutMs].
     */
    fun tryFire(
        nowNanos: Long,
        stallTimeoutMs: Long,
        generationMatches: Boolean,
        socketMatches: Boolean,
        externalLastProgressNanos: Long = 0L,
    ): Boolean {
        if (!generationMatches || !socketMatches) return false
        val lastProgress = maxOf(lastProgressNanos, externalLastProgressNanos)
        if (nowNanos - lastProgress < stallTimeoutMs * 1_000_000L) return false
        return finished.compareAndSet(false, true)
    }

    /** Milliseconds until this write could first be declared stalled. */
    fun msUntilStallDeadline(
        nowNanos: Long,
        stallTimeoutMs: Long,
        externalLastProgressNanos: Long = 0L,
    ): Long {
        val lastProgress = maxOf(lastProgressNanos, externalLastProgressNanos)
        val elapsedMs = (nowNanos - lastProgress) / 1_000_000L
        return (stallTimeoutMs - elapsedMs).coerceAtLeast(1L)
    }
}

// ------------------------------------------------------- pending peer slot

/**
 * Pending-peer slot for an incoming listener (LE GATT, Classic RFCOMM,
 * Wi-Fi-owner TCP).
 *
 * Only one unauthenticated peer may hold the slot while it finishes
 * transport setup: reading the PSM and opening the CoC on LE, or sending
 * the HELLO preamble on the stream transports. Previously the first peer
 * to connect held the slot forever (on LE its disconnect also killed the
 * whole listener; on the stream transports it was installed as CONNECTED
 * and burned the listen session), so any nearby device could deny the
 * legitimate peer indefinitely. The slot now has a deadline: a peer that
 * does not finish setup in time is evicted and the listener keeps running.
 * Real setup progress (the LE PSM read) earns one bounded extension.
 * Repeated stalls/disconnects from the same address earn a cooldown, so a
 * single device cannot churn the slot continuously.
 *
 * All times are caller-supplied monotonic milliseconds.
 */
internal class PendingPeerGate(
    private val pendingTimeoutMs: Long,
    private val progressExtensionMs: Long,
    private val maxStalls: Int,
    private val stallWindowMs: Long,
    private val cooldownMs: Long,
) {
    sealed interface Claim {
        /** Slot granted (or already held by this address) until [deadlineMs]. */
        data class Accepted(val deadlineMs: Long) : Claim

        /** Another peer currently holds the slot. */
        data object RejectedOccupied : Claim

        /** This address stalled too often recently; ignore it for now. */
        data object RejectedCooldown : Claim
    }

    private var pendingAddress: String? = null
    private var deadlineMs: Long = 0L
    private var extended: Boolean = false
    private val stallHistory = HashMap<String, MutableList<Long>>()
    private val cooldownUntilMs = HashMap<String, Long>()

    @Synchronized
    fun tryClaim(address: String, nowMs: Long): Claim {
        val normalized = address.lowercase()
        val pending = pendingAddress
        if (pending != null) {
            // The same peer reconnecting does not extend its deadline.
            return if (pending == normalized) {
                Claim.Accepted(deadlineMs)
            } else {
                Claim.RejectedOccupied
            }
        }
        if ((cooldownUntilMs[normalized] ?: 0L) > nowMs) return Claim.RejectedCooldown
        pendingAddress = normalized
        deadlineMs = nowMs + pendingTimeoutMs
        extended = false
        return Claim.Accepted(deadlineMs)
    }

    /**
     * Record setup progress (e.g. the LE PSM read) for the pending peer.
     * Grants a single extension to `now + progressExtensionMs` when that
     * is later than the
     * current deadline; returns the new deadline, or null when no extension
     * applies (not pending, already extended, or deadline already later).
     */
    @Synchronized
    fun recordProgress(address: String, nowMs: Long): Long? {
        if (pendingAddress != address.lowercase() || extended) return null
        extended = true
        val extendedDeadline = nowMs + progressExtensionMs
        if (extendedDeadline <= deadlineMs) return null
        deadlineMs = extendedDeadline
        return deadlineMs
    }

    /**
     * Free the slot when [address] disconnects. [countAsStall] records the
     * incomplete setup toward the cooldown (false once a session was
     * established). Returns true when [address] held the slot.
     */
    @Synchronized
    fun release(address: String, nowMs: Long, countAsStall: Boolean): Boolean {
        val normalized = address.lowercase()
        if (pendingAddress != normalized) return false
        pendingAddress = null
        if (countAsStall) recordStall(normalized, nowMs)
        return true
    }

    /**
     * Evict the pending peer if its deadline has passed. Returns the evicted
     * address, or null when the slot is empty or still within its deadline
     * (e.g. progress extended it after the timer was armed).
     */
    @Synchronized
    fun expireIfDue(nowMs: Long): String? {
        val pending = pendingAddress ?: return null
        if (nowMs < deadlineMs) return null
        pendingAddress = null
        recordStall(pending, nowMs)
        return pending
    }

    /** Clear the slot without penalty (session established, teardown). */
    @Synchronized
    fun clear() {
        pendingAddress = null
        extended = false
    }

    @Synchronized
    fun pendingAddress(): String? = pendingAddress

    /**
     * Record a stall for a peer that already passed the gate (HELLO
     * preamble shape check) but was then rejected by the session layer
     * before authentication. The slot was cleared on install, so this
     * only feeds the stall history/cooldown — the peer's next connection
     * attempt is subject to the same cooldown as a gate stall.
     */
    @Synchronized
    fun recordStallFor(address: String, nowMs: Long) {
        recordStall(address.lowercase(), nowMs)
    }

    private fun recordStall(address: String, nowMs: Long) {
        val history = stallHistory.getOrPut(address) { mutableListOf() }
        history.removeAll { nowMs - it > stallWindowMs }
        history.add(nowMs)
        if (history.size >= maxStalls) {
            cooldownUntilMs[address] = nowMs + cooldownMs
            history.clear()
        }
    }
}

// ------------------------------------------------- stream HELLO preamble

/**
 * Whether [frameBytes] is a HamSeda HELLO preamble frame: the first frame
 * a legitimate peer sends on a stream transport (RFCOMM / Wi-Fi-owner TCP),
 * immediately when its transport reports CONNECTED. The stream listeners
 * require this frame from a pending peer before publishing CONNECTED, so a
 * device that connects and then stalls, disconnects, or speaks garbage is
 * evicted by the [PendingPeerGate] instead of burning the listen session.
 *
 * This is deliberately only a shape check (magic, HELLO type, 2-byte
 * payload, consistent length field). Protocol-version and codec-preference
 * validation stays with the session layer, which fails visibly for a real
 * but incompatible HamSeda peer; silently evicting that peer here would
 * hide the version mismatch from the user. A forged HELLO still passes —
 * exactly as a forged PSM read passes the LE gate — and is then bounded by
 * the session handshake deadline.
 */
internal fun isHelloPreambleFrame(frameBytes: ByteArray): Boolean {
    if (frameBytes.size != Protocol.HEADER_SIZE + HELLO_PAYLOAD_BYTES) return false
    if (frameBytes[0] != Protocol.MAGIC_0 || frameBytes[1] != Protocol.MAGIC_1) return false
    if (frameBytes[3] != MessageType.HELLO) return false
    // payloadLen is the big-endian uint32 at header offset 25 (see Frame).
    val payloadLen = ((frameBytes[25].toInt() and 0xFF) shl 24) or
        ((frameBytes[26].toInt() and 0xFF) shl 16) or
        ((frameBytes[27].toInt() and 0xFF) shl 8) or
        (frameBytes[28].toInt() and 0xFF)
    return payloadLen == HELLO_PAYLOAD_BYTES
}

/** HELLO payload is exactly protocolVersion(1) + codecPreference(1). */
private const val HELLO_PAYLOAD_BYTES = 2

// ---------------------------------------------------- owner accept budget

/**
 * Overall wait budget for the Wi-Fi-owner TCP accept loop.
 *
 * Before the pending-peer gate, the owner accepted exactly one socket
 * inside the 12s socket-setup timeout and a peer that never connected
 * failed visibly at that bound. The gate loop must keep that fail-visible
 * bound when nobody connects, yet give the legitimate peer a fresh chance
 * after a stalling peer is evicted (which can take the whole 20s pending
 * slot). Each eviction therefore extends the deadline to
 * `eviction + extensionMs`, capped at `start + maxTotalMs` so repeated
 * connect/stall churn from changing addresses cannot hold the group in
 * AUTHENTICATING forever.
 *
 * All times are caller-supplied monotonic milliseconds.
 */
internal class AcceptLoopBudget(
    startMs: Long,
    initialWaitMs: Long,
    private val extensionMs: Long,
    maxTotalMs: Long,
) {
    private val hardDeadlineMs: Long = startMs + maxTotalMs

    var deadlineMs: Long = minOf(startMs + initialWaitMs, hardDeadlineMs)
        private set

    /** A pending peer was evicted; give the next peer a bounded chance. */
    fun onEviction(nowMs: Long) {
        deadlineMs = maxOf(deadlineMs, minOf(nowMs + extensionMs, hardDeadlineMs))
    }

    fun isExpired(nowMs: Long): Boolean = nowMs >= deadlineMs

    fun remainingMs(nowMs: Long): Long = (deadlineMs - nowMs).coerceAtLeast(0L)
}

// ----------------------------------------------------- discovered peers

/**
 * Returns discovered peer IDs older than the freshness window. Uses elapsed
 * realtime values supplied by Android so wall-clock changes cannot retain or
 * prematurely evict a peer. Exact TTL equality is still considered fresh.
 */
internal fun stalePeerIds(
    lastSeenMs: Map<String, Long>,
    nowMs: Long,
    ttlMs: Long,
): Set<String> {
    require(ttlMs >= 0L) { "ttlMs must be non-negative" }
    return lastSeenMs.filterValues { lastSeen ->
        nowMs >= lastSeen && nowMs - lastSeen > ttlMs
    }.keys.toSet()
}

/**
 * Remove peers not seen within [ttlMs] from [entries] and [lastSeenMs]
 * together (the two maps are kept in lockstep by the discovery code).
 * Returns how many peers expired.
 */
internal fun <V> pruneStalePeers(
    entries: MutableMap<String, V>,
    lastSeenMs: MutableMap<String, Long>,
    nowMs: Long,
    ttlMs: Long,
): Int {
    val stale = stalePeerIds(lastSeenMs, nowMs, ttlMs)
    stale.forEach { id ->
        entries.remove(id)
        lastSeenMs.remove(id)
    }
    return stale.size
}
