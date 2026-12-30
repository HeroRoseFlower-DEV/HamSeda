package com.hamseda.walkie.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthFailureLimiterTest {

    @Test
    fun `failures at or below the cap do not trip`() {
        val limiter = AuthFailureLimiter(maxFailures = 4, windowMs = 10_000)
        repeat(4) { i ->
            assertFalse(limiter.recordFailure(nowMs = i * 100L))
        }
        assertEquals(4, limiter.failuresInWindow(nowMs = 400))
    }

    @Test
    fun `the failure crossing the cap trips`() {
        val limiter = AuthFailureLimiter(maxFailures = 4, windowMs = 10_000)
        repeat(4) { limiter.recordFailure(nowMs = it * 100L) }
        assertTrue(limiter.recordFailure(nowMs = 400))
    }

    @Test
    fun `old failures slide out of the window`() {
        val limiter = AuthFailureLimiter(maxFailures = 2, windowMs = 1_000)
        assertFalse(limiter.recordFailure(nowMs = 0))
        assertFalse(limiter.recordFailure(nowMs = 100))
        // Both earlier failures are outside the window by t=1101, so a
        // slow trickle of corruption never accumulates into a teardown.
        assertFalse(limiter.recordFailure(nowMs = 1_101))
        assertEquals(1, limiter.failuresInWindow(nowMs = 1_101))
    }

    @Test
    fun `failure exactly at the window edge is pruned`() {
        val limiter = AuthFailureLimiter(maxFailures = 1, windowMs = 1_000)
        assertFalse(limiter.recordFailure(nowMs = 0))
        assertFalse(limiter.recordFailure(nowMs = 1_000))
        // ...but two inside the window still trip.
        assertTrue(limiter.recordFailure(nowMs = 1_001))
    }

    @Test
    fun `reset clears the window for the next attempt`() {
        val limiter = AuthFailureLimiter(maxFailures = 1, windowMs = 10_000)
        assertFalse(limiter.recordFailure(nowMs = 0))
        limiter.reset()
        // A legitimate reconnect starts clean: no cross-attempt lockout.
        assertFalse(limiter.recordFailure(nowMs = 100))
        assertEquals(1, limiter.failuresInWindow(nowMs = 100))
    }

    @Test
    fun `production defaults tolerate the existing 400-frame hammer test`() {
        // SessionSecurityTest drives 400 concurrent bad-tag frames and
        // expects the session to survive; the production cap must stay
        // above that while still bounding an unbounded flood.
        val limiter = AuthFailureLimiter()
        repeat(400) { i ->
            assertFalse(limiter.recordFailure(nowMs = i.toLong()))
        }
        var tripped = false
        repeat(AuthFailureLimiter.MAX_FAILURES) { i ->
            if (limiter.recordFailure(nowMs = 400L + i)) tripped = true
        }
        assertTrue(tripped)
    }
}
