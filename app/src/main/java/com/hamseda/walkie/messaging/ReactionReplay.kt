package com.hamseda.walkie.messaging

/**
 * Bounded, deduplicated planning for the per-session reaction replay.
 *
 * On every session setup the engine replays our local reactions so a
 * peer that missed them (offline clear/change, restored store) converges
 * to the newest state. The replay used to send EVERY local reaction ever
 * made, every reconnect: an unbounded frame flood that grows with the
 * history, delays live traffic behind queue-headroom waits, and makes
 * the peer do a database write per frame.
 *
 * The plan is now bounded three ways:
 * - candidates are capped by the caller ([MAX_CANDIDATES] newest rows
 *   fetched from the DAO), so planning memory is bounded too;
 * - at most [MAX_PER_SESSION] frames go out per session, newest first —
 *   the reactions most likely to matter converge first;
 * - a rotating [Plan.startOffset] window advances across sessions of
 *   this process, so a history larger than one session's budget still
 *   fully converges over successive reconnects instead of the same
 *   newest slice being resent forever while older reactions starve.
 *
 * Dedupe: duplicate candidates for one message collapse to the newest
 * [Candidate.updatedAt], and anything already sent in this session
 * (keyed by messageId + updatedAt, so a mid-session change is a new
 * key) is skipped. Ordering on the wire does not matter for correctness:
 * the peer applies a reaction only if its updatedAt is newer than the
 * stored one, so a stale frame racing a live change is rejected there.
 *
 * Pure — unit tested.
 */
object ReactionReplay {

    /** Max reaction frames replayed per session. */
    const val MAX_PER_SESSION = 500

    /**
     * Max candidate rows considered for replay (newest first). Local
     * reactions older than this many newer ones are not replayed; they
     * remain visible locally and were delivered in earlier sessions
     * with overwhelming probability. This bounds the DAO read and the
     * planning list no matter how long the history grows.
     */
    const val MAX_CANDIDATES = 5_000

    data class Candidate(
        val messageId: String,
        val updatedAt: Long,
        /** Empty string is a clear tombstone; replayed like any reaction. */
        val emoji: String,
    ) {
        /** Dedupe identity: a changed reaction is a different key. */
        val sentKey: Pair<String, Long> get() = messageId to updatedAt
    }

    data class Plan(
        /** Frames to send this session, newest first within the window. */
        val toSend: List<Candidate>,
        /** Offset into the deduped newest-first list this plan started at. */
        val startOffset: Int,
        /** Size of the deduped, not-yet-sent candidate list. */
        val candidateCount: Int,
    ) {
        /**
         * Offset the NEXT session should start from, given how many of
         * [toSend] were actually processed (sent or permanently
         * unencodable). An interrupted replay resumes where it stopped
         * instead of restarting the window; a completed one wraps.
         */
        fun nextOffset(processed: Int): Int {
            if (candidateCount == 0) return 0
            return (startOffset + processed.coerceIn(0, toSend.size)) % candidateCount
        }
    }

    fun plan(
        candidates: List<Candidate>,
        alreadySent: Set<Pair<String, Long>>,
        offset: Int,
        cap: Int = MAX_PER_SESSION,
    ): Plan {
        require(cap >= 0) { "replay cap must not be negative" }
        // One entry per message: the newest update wins. Ties keep the
        // first occurrence (identical updatedAt cannot be ordered; the
        // peer would reject either as not-newer than the other).
        val newestByMessage = LinkedHashMap<String, Candidate>()
        for (candidate in candidates) {
            val previous = newestByMessage[candidate.messageId]
            if (previous == null || candidate.updatedAt > previous.updatedAt) {
                newestByMessage[candidate.messageId] = candidate
            }
        }
        val ordered = newestByMessage.values
            .filter { it.sentKey !in alreadySent }
            .sortedWith(
                compareByDescending<Candidate> { it.updatedAt }
                    .thenBy { it.messageId },
            )
        if (ordered.isEmpty() || cap == 0) {
            return Plan(toSend = emptyList(), startOffset = 0, candidateCount = ordered.size)
        }
        val start = ((offset % ordered.size) + ordered.size) % ordered.size
        val windowSize = minOf(cap, ordered.size)
        val toSend = List(windowSize) { index -> ordered[(start + index) % ordered.size] }
        return Plan(toSend = toSend, startOffset = start, candidateCount = ordered.size)
    }
}
