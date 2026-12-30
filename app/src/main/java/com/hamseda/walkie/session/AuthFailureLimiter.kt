package com.hamseda.walkie.session

import java.util.ArrayDeque

/**
 * Sliding-window cap on inbound authentication failures for ONE session
 * attempt (pass-3 audit, priority 2).
 *
 * Before this, a flood of fake frames (bad AEAD tag, wrong session id,
 * replayed sequence, malformed envelope, duplicate handshake frame) was
 * only counted in a diagnostic StateFlow: every frame still cost a frame
 * decode plus, for plausible session ids, an AES-GCM open, for as long as
 * the attacker cared to send — up to the 120 s SAS deadline pre-session,
 * or indefinitely in-session (liveness only tracks *authenticated*
 * frames, so a pure fake-frame flood never refreshed it, but the reader
 * thread and battery still burned).
 *
 * Policy: at most [maxFailures] failures inside any [windowMs] window;
 * the failure that crosses the cap tells the caller to tear the attempt
 * down. Disconnecting (rather than silently dropping for a cooldown) is
 * deliberate:
 * - a cooldown that drops *all* inbound frames would also drop the one
 *   legitimate, never-retransmitted SAS_CONFIRM/KEY_CONFIRM that may
 *   arrive during it, hanging the handshake until its deadline;
 * - failing fast surfaces an error and lets the user reconnect at once.
 *
 * The limiter is reset at the start of every handshake attempt and holds
 * no cross-attempt state: there is deliberately NO peer-keyed ban or
 * backoff, so an attacker spoofing frames cannot lock the legitimate
 * peer out of reconnecting, and a reconnect after genuine link
 * corruption starts with a clean slate.
 *
 * Threshold sizing: every transport is a reliable, CRC/checksum-protected
 * stream (TCP, RFCOMM, GATT), so a legitimate peer produces essentially
 * zero AEAD/replay failures; 512 inside 10 s is orders of magnitude
 * above any plausible corruption burst, yet bounds a flood to ~512
 * decodes/opens (a few ms of CPU) before teardown. A sustained
 * just-under-threshold trickle (~51 failures/s) costs negligible CPU
 * and cannot starve the reader. If the peer's keys are genuinely
 * mismatched, every real frame fails and the session is torn down in
 * seconds instead of lingering broken.
 *
 * Pure logic with an injected monotonic clock — fully unit-tested.
 * Thread-safe: failures are normally recorded under SessionManager's
 * handshake frame lock, but the internal lock keeps that from being a
 * load-bearing assumption.
 */
internal class AuthFailureLimiter(
    private val maxFailures: Int = MAX_FAILURES,
    private val windowMs: Long = WINDOW_MS,
) {
    private val lock = Any()
    private val failureTimesMs = ArrayDeque<Long>()

    init {
        require(maxFailures > 0) { "maxFailures must be positive" }
        require(windowMs > 0) { "windowMs must be positive" }
    }

    /**
     * Records one authentication failure at monotonic time [nowMs].
     * @return true when this failure crosses the cap and the caller must
     * tear the session attempt down.
     */
    fun recordFailure(nowMs: Long): Boolean = synchronized(lock) {
        pruneLocked(nowMs)
        failureTimesMs.addLast(nowMs)
        failureTimesMs.size > maxFailures
    }

    /** Failures currently inside the window (diagnostics/tests). */
    fun failuresInWindow(nowMs: Long): Int = synchronized(lock) {
        pruneLocked(nowMs)
        failureTimesMs.size
    }

    /** Clears all state. Called when a new handshake attempt begins. */
    fun reset(): Unit = synchronized(lock) { failureTimesMs.clear() }

    private fun pruneLocked(nowMs: Long) {
        // A monotonic clock never moves backward; if a caller passes a
        // stale timestamp anyway, entries "in the future" are kept rather
        // than pruned, so the cap can only trip earlier, never later.
        val cutoff = nowMs - windowMs
        while (true) {
            val oldest = failureTimesMs.peekFirst() ?: return
            if (oldest > cutoff) return
            failureTimesMs.removeFirst()
        }
    }

    companion object {
        const val MAX_FAILURES = 512
        const val WINDOW_MS = 10_000L
    }
}
