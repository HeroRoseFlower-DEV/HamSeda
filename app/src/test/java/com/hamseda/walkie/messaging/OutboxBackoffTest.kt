package com.hamseda.walkie.messaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class OutboxBackoffTest {

    @Test
    fun `base backoff doubles per attempt and caps at 60s`() {
        assertEquals(1_000L, MessagingEngine.baseBackoffMs(1))
        assertEquals(2_000L, MessagingEngine.baseBackoffMs(2))
        assertEquals(4_000L, MessagingEngine.baseBackoffMs(3))
        assertEquals(32_000L, MessagingEngine.baseBackoffMs(6))
        assertEquals(60_000L, MessagingEngine.baseBackoffMs(7))
        assertEquals(60_000L, MessagingEngine.baseBackoffMs(12))
        assertEquals(60_000L, MessagingEngine.baseBackoffMs(100))
    }

    @Test
    fun `jitter stays within one second above base`() {
        val random = Random(42)
        repeat(50) { attempt ->
            val a = (attempt % 12) + 1
            val d = OutboxBackoff.delayMs(a, random)
            val base = MessagingEngine.baseBackoffMs(a)
            assertTrue("delay $d within [base, base+1000)", d in base until base + 1000)
        }
    }

    @Test
    fun `unacked resend is paced from send completion not drain start`() {
        // An 8 MiB attachment streams for 2 minutes, far past the 15s
        // resend delay. Start-based timing made it due again the instant
        // it finished (immediate full re-transfer before any ACK could
        // arrive); completion-based timing keeps a full delay after the
        // last chunk.
        val drainStart = 1_000_000L
        val completedAt = drainStart + 120_000L
        val nextRetry = OutboxBackoff.nextRetryAtMs(
            completedAtMs = completedAt,
            attempts = 1,
            sent = true,
            resendDelayMs = 15_000L,
        )
        assertEquals(completedAt + 15_000L, nextRetry)
        assertTrue("not due at completion", nextRetry > completedAt)
    }

    @Test
    fun `failed send backs off from failure time`() {
        val completedAt = 5_000_000L
        val random = Random(7)
        val nextRetry = OutboxBackoff.nextRetryAtMs(
            completedAtMs = completedAt,
            attempts = 3,
            sent = false,
            resendDelayMs = 15_000L,
            random = random,
        )
        // Attempt 3 base is 4s plus <1s jitter, all after completion.
        assertTrue(
            "retry $nextRetry within [completed+4s, completed+5s)",
            nextRetry in (completedAt + 4_000L) until (completedAt + 5_000L),
        )
    }

    @Test
    fun `backoff requires attempts of at least 1`() {
        try {
            MessagingEngine.baseBackoffMs(0)
            throw AssertionError("expected rejection")
        } catch (e: IllegalArgumentException) {
        }
    }
}
