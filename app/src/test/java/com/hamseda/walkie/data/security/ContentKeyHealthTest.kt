package com.hamseda.walkie.data.security

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The key-health state drives the quarantine recovery prompt: only a
 * missing/mismatched key may trigger it — never UNKNOWN (not probed
 * yet) or HEALTHY — and a quarantine reset returns to UNKNOWN with a
 * cleared corrupt-value count.
 */
class ContentKeyHealthTest {

    @Before
    fun resetBefore() {
        ContentKeyHealth.reset()
    }

    @After
    fun resetAfter() {
        ContentKeyHealth.reset()
    }

    @Test
    fun `only missing or mismatched key is key loss`() {
        assertTrue(ContentKeyHealth.isKeyLoss(ContentKeyHealth.State.KEY_MISSING))
        assertTrue(ContentKeyHealth.isKeyLoss(ContentKeyHealth.State.KEY_MISMATCH))
        assertFalse(ContentKeyHealth.isKeyLoss(ContentKeyHealth.State.HEALTHY))
        assertFalse(ContentKeyHealth.isKeyLoss(ContentKeyHealth.State.UNKNOWN))
    }

    @Test
    fun `report publishes the state`() {
        assertEquals(ContentKeyHealth.State.UNKNOWN, ContentKeyHealth.state.value)
        ContentKeyHealth.report(ContentKeyHealth.State.KEY_MISSING)
        assertEquals(ContentKeyHealth.State.KEY_MISSING, ContentKeyHealth.state.value)
        ContentKeyHealth.report(ContentKeyHealth.State.HEALTHY)
        assertEquals(ContentKeyHealth.State.HEALTHY, ContentKeyHealth.state.value)
    }

    @Test
    fun `corrupt values accumulate and reset clears everything`() {
        ContentKeyHealth.report(ContentKeyHealth.State.KEY_MISMATCH)
        ContentKeyHealth.reportCorruptValue()
        ContentKeyHealth.reportCorruptValue()
        assertEquals(2, ContentKeyHealth.corruptValueCount.value)

        // After a quarantine reset the fresh store starts unprobed,
        // with no stale damage count carried over.
        ContentKeyHealth.reset()
        assertEquals(ContentKeyHealth.State.UNKNOWN, ContentKeyHealth.state.value)
        assertEquals(0, ContentKeyHealth.corruptValueCount.value)
    }
}
