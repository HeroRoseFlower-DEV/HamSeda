package com.hamseda.walkie.ui.components

import com.hamseda.walkie.data.security.ContentKeyHealth
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The content-key recovery prompt shows only for a missing/mismatched
 * key, and "Later" suppresses it for that exact state for the rest of
 * the process (a fresh process prompts again).
 */
class ContentKeyHealthPromptTest {

    @Test
    fun `missing or mismatched key prompts`() {
        assertTrue(
            contentKeyPromptVisible(ContentKeyHealth.State.KEY_MISSING, dismissedFor = null),
        )
        assertTrue(
            contentKeyPromptVisible(ContentKeyHealth.State.KEY_MISMATCH, dismissedFor = null),
        )
    }

    @Test
    fun `healthy or unknown key never prompts`() {
        assertFalse(
            contentKeyPromptVisible(ContentKeyHealth.State.HEALTHY, dismissedFor = null),
        )
        assertFalse(
            contentKeyPromptVisible(ContentKeyHealth.State.UNKNOWN, dismissedFor = null),
        )
    }

    @Test
    fun `later suppresses the same state but not a changed one`() {
        assertFalse(
            contentKeyPromptVisible(
                ContentKeyHealth.State.KEY_MISSING,
                dismissedFor = ContentKeyHealth.State.KEY_MISSING,
            ),
        )
        assertTrue(
            contentKeyPromptVisible(
                ContentKeyHealth.State.KEY_MISMATCH,
                dismissedFor = ContentKeyHealth.State.KEY_MISSING,
            ),
        )
    }
}
