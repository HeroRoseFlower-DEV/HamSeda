package com.hamseda.walkie.data.msg

/**
 * Retention policy for the received-history tables (`inbox` dedup rows
 * and `received_seqs` tombstones), which otherwise grow by one row per
 * message ever received, forever.
 *
 * Safety argument — what may NEVER be pruned:
 * - Any seq above the peer's contiguous HELLO watermark. A gap below it
 *   means the sender still holds unacked messages and may redeliver
 *   anything above the gap; those rows are the dedup/watermark record
 *   for exactly that redelivery.
 * - Inbox rows with unknown origin (peerId/senderSeq null, written by
 *   pre-v6 builds whose message row is gone). Their seq cannot be
 *   proven covered by the watermark, so they are kept; the set is
 *   finite (only pre-v6 receipts) and cannot grow.
 * - The outbox is never touched here at all: undelivered/unacked
 *   outgoing messages keep their delivery obligation regardless of age.
 *
 * What may be pruned, and why it is safe:
 * - Tombstones at or below `watermark - [RETAIN_BEHIND_WATERMARK]`,
 *   after the watermark itself has been persisted as a floor
 *   ([ReceivedWatermarkEntity]) in the same transaction. The HELLO
 *   watermark is then floor + contiguous extension above it, so
 *   deleting the covered prefix cannot regress it. The retain margin
 *   keeps thousands of covered tombstones as belt-and-braces.
 * - Inbox rows in the same covered range that are ALSO either older
 *   than [MIN_INBOX_AGE_MS] or beyond the newest
 *   [KEEP_NEWEST_INBOX_ROWS] inbox rows. By then the sender has long
 *   been told a HELLO watermark thousands of seqs past this message
 *   and ack-drops it from its outbox instead of resending; a redelivery
 *   would require a sender that ignored HELLO across that whole
 *   margin. If one somehow arrives anyway: a surviving message row
 *   still dedups it (see MessageDao.insertIncomingDedup), and only a
 *   locally-deleted message could reappear — the documented residual
 *   risk of any bounded dedup store, pushed out by both margins.
 *
 * Each prune pass deletes at most [BATCH_LIMIT] rows per table per
 * peer, so a huge backlog is reclaimed over successive engine starts
 * instead of one long write transaction.
 */
object ReceivedHistoryPruning {

    /** Covered seqs kept behind the watermark before pruning is allowed. */
    const val RETAIN_BEHIND_WATERMARK = 5_000L

    /** Inbox rows younger than this are kept regardless of coverage. */
    const val MIN_INBOX_AGE_MS = 180L * 24 * 60 * 60 * 1000

    /**
     * The newest this many inbox rows (by receipt time) are kept
     * regardless of age; only rows beyond the cap become eligible via
     * the count rule before the age rule fires.
     */
    const val KEEP_NEWEST_INBOX_ROWS = 50_000

    /** Max rows deleted per table per peer per prune pass. */
    const val BATCH_LIMIT = 1_000

    /**
     * Highest seq that may be pruned for a peer whose contiguous
     * watermark is [watermark]. Values below 1 mean "prune nothing"
     * (seqs start at 1).
     */
    fun maxPrunableSeq(
        watermark: Long,
        retainBehindWatermark: Long = RETAIN_BEHIND_WATERMARK,
    ): Long {
        require(retainBehindWatermark >= 0L) { "retain margin must not be negative" }
        return watermark - retainBehindWatermark
    }

    /** Inbox rows seen at or before this instant satisfy the age rule. */
    fun inboxAgeCutoffMs(
        nowMs: Long,
        minAgeMs: Long = MIN_INBOX_AGE_MS,
    ): Long {
        require(minAgeMs >= 0L) { "minimum inbox age must not be negative" }
        return nowMs - minAgeMs
    }
}

/** Outcome of one bounded prune pass (see MessageDao.pruneReceivedHistory). */
data class ReceivedHistoryPruneResult(
    val peersConsidered: Int,
    val watermarkFloorsAdvanced: Int,
    val tombstonesDeleted: Int,
    val inboxRowsDeleted: Int,
)
