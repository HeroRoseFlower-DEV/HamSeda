package com.hamseda.walkie.crypto

import java.util.HashSet

/**
 * Sliding-window replay / duplicate detector over uint32 sequence numbers.
 *
 * Accepts a sequence number iff it has not been seen before and is not older
 * than [windowSize] behind the highest accepted number under uint32 serial
 * arithmetic. A forward distance in (0, 2^31) means newer; the other half of
 * the uint32 space is interpreted as older. This supports the ordinary
 * 0xFFFFFFFF -> 0 rollover without treating the first post-rollover frames
 * as stale. Values are stored explicitly rather than in a modulo-indexed bit
 * array, so custom window sizes cannot collide at the uint32 wrap boundary.
 *
 * Not thread-safe — the session layer serializes frame processing.
 */
class ReplayProtection(private val windowSize: Int = 128) {
    private val mask = 0xFFFFFFFFL
    private val halfRange = 0x80000000L
    private var highest: Long = -1L
    private val seen = HashSet<Long>()

    init {
        require(windowSize > 0) { "windowSize must be positive" }
    }

    /** @return true if the frame may be processed, false if it must be dropped. */
    fun accept(seq: Long): Boolean {
        require(seq in 0..0xFFFFFFFFL) { "seq out of uint32 range" }
        if (highest == -1L) {
            highest = seq
            seen.add(seq)
            return true
        }

        val forwardDistance = (seq - highest) and mask
        if (forwardDistance == 0L) return false

        if (forwardDistance < halfRange) {
            val jump = forwardDistance
            if (jump >= windowSize) {
                // A large forward jump makes all previously seen numbers stale.
                seen.clear()
            } else {
                // Evict exactly the values that move behind the replay window.
                var step = 1L
                while (step <= jump) {
                    seen.remove((highest - windowSize + step) and mask)
                    step++
                }
            }
            highest = seq
            seen.add(seq)
            return true
        }

        val backwardDistance = (highest - seq) and mask
        if (backwardDistance >= windowSize) return false // too old or ambiguous serial distance
        return seen.add(seq) // accepts an unseen out-of-order frame once
    }

    fun reset() {
        highest = -1L
        seen.clear()
    }
}

/**
 * Cross-session handshake replay guard (pass-3 audit, priority 1).
 *
 * The per-attempt [ReplayProtection] sequence window necessarily resets
 * when a new handshake begins: the peer's wire sequence space restarts
 * at 0 and fresh ephemeral keys make old sealed frames fail AEAD, so
 * the sequence window alone cannot (and need not) span sessions. What
 * it cannot stop by itself is a replay of the *plaintext* handshake —
 * HELLO / KEY_COMMIT / KEY_EXCHANGE — captured from an earlier session:
 * the commitment, identity signature and TOFU pin all still verify,
 * because they bind the peer's old ephemeral share, not this attempt.
 * The attacker still cannot complete the handshake (KEY_CONFIRM/SAS
 * need the old ephemeral private key), but the replay forces ECDH,
 * surfaces a SAS prompt for a peer who is not present, and — if the
 * old ephemeral private key were ever recovered — would resurrect the
 * old session keys under a reset replay window.
 *
 * This guard remembers hashes of every *verified* reveal (commitment
 * matched, identity signature valid, pin consistent) for the lifetime
 * of the process and rejects a later attempt that re-presents any of:
 * the same commitment, the same ephemeral public key, or the same
 * (identity id, handshake nonce) pair. A legitimate peer generates a
 * fresh ephemeral key pair, nonce and commitment salt on every attempt
 * (see SessionManager.beginHandshake), so a match is never a
 * legitimate reconnect — including reconnects after a failed/rejected
 * attempt, which also use fresh material. No wire change: older peers
 * already send fresh material per attempt and are unaffected.
 *
 * Only verified reveals are recorded, so an attacker cannot poison the
 * cache with a victim's commitment captured before the victim's first
 * use of it... except by relaying the victim's real handshake to us
 * first, which is exactly the replay this guard then blocks for the
 * victim's own later attempt — one failed attempt, after which the
 * victim's next (fresh) attempt succeeds. An on-path attacker could
 * already DoS that attempt by dropping frames.
 *
 * Bounded FIFO ([capacity] entries per hash kind, oldest evicted), so
 * memory is capped and very old material eventually ages out; by then
 * the ephemeral private key is long destroyed. Not persisted: after a
 * process restart the cache is empty, but a replayed handshake still
 * cannot complete without the old ephemeral private key, and fresh
 * local ephemeral keys keep old sealed frames unauthenticatable.
 *
 * Thread-safe; in practice only touched under the session frame lock.
 */
class HandshakeReplayGuard(private val capacity: Int = DEFAULT_CAPACITY) {
    private val lock = Any()
    private val commitments = LinkedHashSet<String>()
    private val ephemeralKeys = LinkedHashSet<String>()
    private val identityNonces = LinkedHashSet<String>()

    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    /** True if this exact commitment was already verified in an earlier attempt. */
    fun isReplayedCommitment(commitment: ByteArray): Boolean = synchronized(lock) {
        hashHex(commitment) in commitments
    }

    /**
     * True if the revealed ephemeral key or (identity, nonce) pair was
     * already verified in an earlier attempt, even under a fresh
     * commitment salt.
     */
    fun isReplayedReveal(
        ephemeralPublicKey: ByteArray,
        identityId: ByteArray,
        nonce: ByteArray,
    ): Boolean = synchronized(lock) {
        hashHex(ephemeralPublicKey) in ephemeralKeys ||
            hashHex(identityId, nonce) in identityNonces
    }

    /** Records a reveal that passed commitment/signature/pin checks. */
    fun recordVerifiedReveal(
        commitment: ByteArray,
        ephemeralPublicKey: ByteArray,
        identityId: ByteArray,
        nonce: ByteArray,
    ): Unit = synchronized(lock) {
        addBounded(commitments, hashHex(commitment))
        addBounded(ephemeralKeys, hashHex(ephemeralPublicKey))
        addBounded(identityNonces, hashHex(identityId, nonce))
    }

    private fun addBounded(set: LinkedHashSet<String>, value: String) {
        set.add(value)
        while (set.size > capacity) {
            val oldest = set.iterator().next()
            set.remove(oldest)
        }
    }

    private fun hashHex(vararg parts: ByteArray): String =
        PeerIdentityEncoding.toHex(Hkdf.sha256(*parts))

    companion object {
        /** 128 past attempts per hash kind; each entry is a 64-char hex hash. */
        const val DEFAULT_CAPACITY = 128
    }
}
