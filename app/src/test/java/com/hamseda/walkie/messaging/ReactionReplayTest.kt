package com.hamseda.walkie.messaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Per-session reaction replay is bounded and deduplicated: a long
 * reaction history must not flood every reconnect, the newest
 * reactions converge first, and the rotating window eventually covers
 * the whole history across sessions.
 */
class ReactionReplayTest {

    private fun candidate(id: String, updatedAt: Long, emoji: String = "👍") =
        ReactionReplay.Candidate(id, updatedAt, emoji)

    private fun history(count: Int): List<ReactionReplay.Candidate> =
        (1..count).map { candidate("m$it", it.toLong()) }

    @Test
    fun `small history replays fully, newest first`() {
        val plan = ReactionReplay.plan(history(3), alreadySent = emptySet(), offset = 0)
        assertEquals(listOf("m3", "m2", "m1"), plan.toSend.map { it.messageId })
        assertEquals(3, plan.candidateCount)
    }

    @Test
    fun `replay is capped per session`() {
        val plan = ReactionReplay.plan(
            history(ReactionReplay.MAX_PER_SESSION + 250),
            alreadySent = emptySet(),
            offset = 0,
        )
        assertEquals(ReactionReplay.MAX_PER_SESSION, plan.toSend.size)
        // Newest first: the most recent reaction leads the window.
        assertEquals(
            "m${ReactionReplay.MAX_PER_SESSION + 250}",
            plan.toSend.first().messageId,
        )
    }

    @Test
    fun `rotating window covers the whole history across sessions`() {
        val all = history(12)
        val seen = mutableListOf<String>()
        var offset = 0
        repeat(3) {
            val plan = ReactionReplay.plan(all, emptySet(), offset, cap = 5)
            seen += plan.toSend.map { it.messageId }
            offset = plan.nextOffset(plan.toSend.size)
        }
        // 5 + 5 + 5(wrapping) covers all 12, with only the wrap overlap.
        assertEquals((1..12).map { "m$it" }.toSet(), seen.toSet())
        assertEquals(15, seen.size)
    }

    @Test
    fun `interrupted replay resumes where it stopped`() {
        val plan = ReactionReplay.plan(history(12), emptySet(), offset = 0, cap = 5)
        // Only 2 of the window were processed before the session died.
        val next = ReactionReplay.plan(
            history(12),
            emptySet(),
            offset = plan.nextOffset(processed = 2),
            cap = 5,
        )
        assertEquals(plan.toSend[2].messageId, next.toSend.first().messageId)
    }

    @Test
    fun `already sent this session is deduped, changed reaction is not`() {
        val sent = setOf("m3" to 3L, "m2" to 1L) // m2 was sent at an older updatedAt
        val plan = ReactionReplay.plan(history(3), alreadySent = sent, offset = 0)
        assertEquals(listOf("m2", "m1"), plan.toSend.map { it.messageId })
    }

    @Test
    fun `duplicate candidates collapse to the newest update`() {
        val plan = ReactionReplay.plan(
            listOf(
                candidate("m1", 10L, "👍"),
                candidate("m1", 20L, ""), // later clear tombstone wins
                candidate("m1", 5L, "❤️"),
                candidate("m2", 15L),
            ),
            alreadySent = emptySet(),
            offset = 0,
        )
        assertEquals(2, plan.candidateCount)
        assertEquals("m1", plan.toSend.first().messageId)
        assertEquals("", plan.toSend.first().emoji)
        assertEquals(20L, plan.toSend.first().updatedAt)
    }

    @Test
    fun `clear tombstones replay like reactions`() {
        val plan = ReactionReplay.plan(
            listOf(candidate("m1", 1L, "")),
            alreadySent = emptySet(),
            offset = 0,
        )
        assertEquals(1, plan.toSend.size)
        assertEquals("", plan.toSend.single().emoji)
    }

    @Test
    fun `empty and fully-sent histories plan nothing`() {
        assertTrue(ReactionReplay.plan(emptyList(), emptySet(), 0).toSend.isEmpty())
        val allSent = history(3).map { it.sentKey }.toSet()
        val plan = ReactionReplay.plan(history(3), allSent, offset = 7)
        assertTrue(plan.toSend.isEmpty())
        assertEquals(0, plan.candidateCount)
        assertEquals(0, plan.nextOffset(0))
    }

    @Test
    fun `out of range offsets wrap instead of crashing`() {
        val plan = ReactionReplay.plan(history(4), emptySet(), offset = 100, cap = 2)
        assertEquals(2, plan.toSend.size)
        val negative = ReactionReplay.plan(history(4), emptySet(), offset = -3, cap = 2)
        assertEquals(2, negative.toSend.size)
        assertTrue(negative.startOffset in 0 until 4)
    }

    @Test
    fun `ordering is deterministic on updatedAt ties`() {
        val plan = ReactionReplay.plan(
            listOf(candidate("b", 5L), candidate("a", 5L), candidate("c", 5L)),
            alreadySent = emptySet(),
            offset = 0,
        )
        assertEquals(listOf("a", "b", "c"), plan.toSend.map { it.messageId })
    }
}
