package com.hamseda.walkie.data.msg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Retention-policy math for inbox/tombstone pruning. The SQL that
 * applies it is covered by MessageDaoTest; these pin the margins so a
 * future tweak cannot silently shrink the safety window.
 */
class ReceivedHistoryPruningTest {

    @Test
    fun `nothing is prunable until the watermark passes the retain margin`() {
        // Watermark at or below the margin: max prunable seq < 1, and
        // seqs start at 1, so the prune deletes nothing.
        assertTrue(ReceivedHistoryPruning.maxPrunableSeq(0L) < 1L)
        assertTrue(
            ReceivedHistoryPruning.maxPrunableSeq(
                ReceivedHistoryPruning.RETAIN_BEHIND_WATERMARK,
            ) < 1L,
        )
        assertEquals(
            1L,
            ReceivedHistoryPruning.maxPrunableSeq(
                ReceivedHistoryPruning.RETAIN_BEHIND_WATERMARK + 1L,
            ),
        )
    }

    @Test
    fun `prunable range always ends a full margin behind the watermark`() {
        val watermark = 123_456L
        assertEquals(
            watermark - ReceivedHistoryPruning.RETAIN_BEHIND_WATERMARK,
            ReceivedHistoryPruning.maxPrunableSeq(watermark),
        )
        // The margin itself is the conservative part: thousands of
        // covered seqs are always retained behind the watermark.
        assertTrue(ReceivedHistoryPruning.RETAIN_BEHIND_WATERMARK >= 1_000L)
    }

    @Test
    fun `inbox age cutoff is the full minimum age before now`() {
        val now = 1_800_000_000_000L
        assertEquals(
            now - ReceivedHistoryPruning.MIN_INBOX_AGE_MS,
            ReceivedHistoryPruning.inboxAgeCutoffMs(now),
        )
        // At least ~6 months of dedup retention by age alone.
        assertTrue(
            ReceivedHistoryPruning.MIN_INBOX_AGE_MS >= 180L * 24 * 60 * 60 * 1000,
        )
    }

    @Test
    fun `count cap and batch limit are sane bounds`() {
        assertTrue(ReceivedHistoryPruning.KEEP_NEWEST_INBOX_ROWS >= 10_000)
        assertTrue(ReceivedHistoryPruning.BATCH_LIMIT in 1..10_000)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `negative retain margin is rejected`() {
        ReceivedHistoryPruning.maxPrunableSeq(10L, retainBehindWatermark = -1L)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `negative inbox age is rejected`() {
        ReceivedHistoryPruning.inboxAgeCutoffMs(10L, minAgeMs = -1L)
    }
}
