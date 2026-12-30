package com.hamseda.walkie.transport

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure, Android-free guard policies for the transports. Kept separate from
 * the radio code so the decision logic is JVM-unit-testable: Wi-Fi Direct
 * group-adoption identity, LE write-stall detection, and the LE GATT
 * pending-peer slot.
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

// -------------------------------------------------------- LE GATT listen

/**
 * Pending-peer slot for the LE GATT listener.
 *
 * Only one unauthenticated GATT peer may hold the slot while it reads the
 * PSM and opens the CoC. Previously the first peer to connect held the slot
 * forever (and its disconnect killed the whole listener), so any nearby
 * device could deny the legitimate peer indefinitely. The slot now has a
 * deadline: a peer that does not finish setup in time is evicted and the
 * listener keeps running. Reading the PSM (real progress) earns one bounded
 * extension. Repeated stalls/disconnects from the same address earn a
 * cooldown, so a single device cannot churn the slot continuously.
 *
 * All times are caller-supplied monotonic milliseconds.
 */
internal class GattPeerGate(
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
     * Record setup progress (PSM read) for the pending peer. Grants a single
     * extension to `now + progressExtensionMs` when that is later than the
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
