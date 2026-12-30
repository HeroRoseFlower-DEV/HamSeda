package com.hamseda.walkie.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Double-tap / race guards for one-shot UI actions: file-offer accept,
 * SAS confirmation, session-start cancellation, the notification
 * permission policy, and transport-switch locking.
 */
class UiActionGuardsTest {

    @Test
    fun `second claim for same offer is rejected`() {
        val claim = OneShotClaim()
        assertTrue(claim.tryClaim("offer-1"))
        // Double-tap Accept: must not invoke the engine again (it used to
        // surface a false "offer expired" toast).
        assertFalse(claim.tryClaim("offer-1"))
        assertTrue(claim.isClaimed("offer-1"))
    }

    @Test
    fun `release after genuine failure allows retry`() {
        val claim = OneShotClaim()
        assertTrue(claim.tryClaim("offer-1"))
        claim.release("offer-1")
        assertFalse(claim.isClaimed("offer-1"))
        assertTrue(claim.tryClaim("offer-1"))
    }

    @Test
    fun `release of another key does not free the claim`() {
        val claim = OneShotClaim()
        assertTrue(claim.tryClaim("offer-1"))
        claim.release("offer-2")
        assertFalse(claim.tryClaim("offer-1"))
    }

    @Test
    fun `new offer replaces the claim, resetUnless clears stale claim`() {
        val claim = OneShotClaim()
        assertTrue(claim.tryClaim("offer-1"))
        // A different offer showing means the old one resolved.
        claim.resetUnless("offer-2")
        assertFalse(claim.isClaimed("offer-1"))
        assertTrue(claim.tryClaim("offer-2"))
        // Same offer still showing: claim survives recomposition.
        claim.resetUnless("offer-2")
        assertFalse(claim.tryClaim("offer-2"))
        // Offer gone entirely.
        claim.resetUnless(null)
        assertTrue(claim.tryClaim("offer-2"))
    }

    @Test
    fun `picker gate admits one launch until released`() {
        val gate = SingleFlightGate()
        assertTrue(gate.tryAcquire())
        // Double-tap before the picker window appears: second launch refused.
        assertFalse(gate.tryAcquire())
        assertTrue(gate.isHeld())
        // Picker callback (picked or cancelled) frees the next launch.
        gate.release()
        assertFalse(gate.isHeld())
        assertTrue(gate.tryAcquire())
    }

    @Test
    fun `picker gate release without acquire is harmless`() {
        val gate = SingleFlightGate()
        gate.release()
        assertTrue(gate.tryAcquire())
    }

    @Test
    fun `settings spinner times out only while still loading`() {
        assertFalse(settingsLoadTimedOut(elapsedMs = 4_999, loaded = false))
        assertTrue(settingsLoadTimedOut(elapsedMs = 5_000, loaded = false))
        assertTrue(settingsLoadTimedOut(elapsedMs = 60_000, loaded = false))
        // Loaded settings never show the retry state, however long the
        // screen has been open.
        assertFalse(settingsLoadTimedOut(elapsedMs = 60_000, loaded = true))
        // Degenerate timeouts never fire.
        assertFalse(settingsLoadTimedOut(elapsedMs = 60_000, loaded = false, timeoutMs = 0))
    }

    @Test
    fun `startup spinner times out only while still loading`() {
        // Service bind / profile read: same bound as the settings spinner.
        assertFalse(loadTimedOut(elapsedMs = 0, loaded = false))
        assertFalse(loadTimedOut(elapsedMs = 4_999, loaded = false))
        assertTrue(loadTimedOut(elapsedMs = 5_000, loaded = false))
        assertTrue(loadTimedOut(elapsedMs = 60_000, loaded = false))
        // A late arrival never shows the retry state.
        assertFalse(loadTimedOut(elapsedMs = 60_000, loaded = true))
        // Degenerate inputs never fire.
        assertFalse(loadTimedOut(elapsedMs = 60_000, loaded = false, timeoutMs = 0))
        assertFalse(loadTimedOut(elapsedMs = 60_000, loaded = false, timeoutMs = -1))
        assertFalse(loadTimedOut(elapsedMs = -1, loaded = false))
    }

    @Test
    fun `load timeout honours a custom timeout`() {
        assertFalse(loadTimedOut(elapsedMs = 999, loaded = false, timeoutMs = 1_000))
        assertTrue(loadTimedOut(elapsedMs = 1_000, loaded = false, timeoutMs = 1_000))
    }

    @Test
    fun `settings spelling delegates to the general guard`() {
        for (elapsed in listOf(0L, 4_999L, 5_000L, 60_000L)) {
            for (loaded in listOf(false, true)) {
                assertEquals(
                    loadTimedOut(elapsedMs = elapsed, loaded = loaded),
                    settingsLoadTimedOut(elapsedMs = elapsed, loaded = loaded),
                )
            }
        }
    }

    @Test
    fun `file requests wait out blocked navigation`() {
        assertTrue(shouldOpenFileRequests(requested = true, navigationBlocked = false))
        // Profile gate / SAS pairing: stay put, request remains pending.
        assertFalse(shouldOpenFileRequests(requested = true, navigationBlocked = true))
        assertFalse(shouldOpenFileRequests(requested = false, navigationBlocked = false))
        assertFalse(shouldOpenFileRequests(requested = false, navigationBlocked = true))
    }

    @Test
    fun `sas confirm only once per code`() {
        val guard = SasConfirmGuard()
        assertTrue(guard.tryConfirm("123456"))
        // Layout-shift second tap (match or mismatch) is ignored.
        assertFalse(guard.tryConfirm("123456"))
        // A different code is a different pairing.
        assertTrue(guard.tryConfirm("654321"))
    }

    @Test
    fun `sas confirm rejects null code and resets for next pairing`() {
        val guard = SasConfirmGuard()
        assertFalse(guard.tryConfirm(null))
        assertTrue(guard.tryConfirm("123456"))
        guard.reset()
        // Same code value in a later pairing must be confirmable again.
        assertTrue(guard.tryConfirm("123456"))
    }

    @Test
    fun `cancel invalidates the in-flight start generation`() {
        val generation = StartGeneration()
        val attempt = generation.begin()
        assertTrue(generation.isCurrent(attempt))
        generation.invalidate()
        assertFalse(generation.isCurrent(attempt))
    }

    @Test
    fun `new start supersedes the cancelled attempt`() {
        val generation = StartGeneration()
        val first = generation.begin()
        generation.invalidate()
        val second = generation.begin()
        assertFalse(generation.isCurrent(first))
        assertTrue(generation.isCurrent(second))
        assertEquals(first + 2, second)
    }

    @Test
    fun `notification permission asked once before first session`() {
        assertTrue(
            shouldAutoRequestNotificationPermission(
                sdkInt = 33, granted = false, rationale = false,
                askedThisProcess = false,
            ),
        )
        assertTrue(
            shouldAutoRequestNotificationPermission(
                sdkInt = 37, granted = false, rationale = false,
                askedThisProcess = false,
            ),
        )
    }

    @Test
    fun `notification permission not nagged`() {
        // Pre-API-33 there is no runtime permission to ask for.
        assertFalse(
            shouldAutoRequestNotificationPermission(32, false, false, false),
        )
        // Already granted.
        assertFalse(
            shouldAutoRequestNotificationPermission(33, true, false, false),
        )
        // Denied once (rationale): Files card is the explicit opt-in.
        assertFalse(
            shouldAutoRequestNotificationPermission(33, false, true, false),
        )
        // Already asked in this process.
        assertFalse(
            shouldAutoRequestNotificationPermission(33, false, false, true),
        )
    }

    @Test
    fun `transport switch locked while session exists or is starting`() {
        assertTrue(transportSwitchEnabled(phaseIsIdle = true, sessionStarting = false))
        // Starting: phase is still IDLE but switching must lock.
        assertFalse(transportSwitchEnabled(phaseIsIdle = true, sessionStarting = true))
        assertFalse(transportSwitchEnabled(phaseIsIdle = false, sessionStarting = false))
        assertFalse(transportSwitchEnabled(phaseIsIdle = false, sessionStarting = true))
    }

    @Test
    fun `full message window pages older history in`() {
        assertEquals(2_000, nextMessageWindow(1_000, loadedCount = 1_000, pageSize = 1_000))
        assertEquals(3_000, nextMessageWindow(2_000, loadedCount = 2_000, pageSize = 1_000))
    }

    @Test
    fun `short message window means history is exhausted`() {
        assertNull(nextMessageWindow(1_000, loadedCount = 999, pageSize = 1_000))
        assertNull(nextMessageWindow(1_000, loadedCount = 0, pageSize = 1_000))
        // A page still in flight: loaded count belongs to the previous,
        // smaller window, so a second request must not page again.
        assertNull(nextMessageWindow(2_000, loadedCount = 1_000, pageSize = 1_000))
    }

    @Test
    fun `message window paging rejects degenerate inputs`() {
        assertNull(nextMessageWindow(0, loadedCount = 0, pageSize = 1_000))
        assertNull(nextMessageWindow(1_000, loadedCount = 1_000, pageSize = 0))
        assertNull(nextMessageWindow(Int.MAX_VALUE, loadedCount = Int.MAX_VALUE, pageSize = 1_000))
    }

    @Test
    fun `scrolling near oldest end loads older messages`() {
        // Reversed list: last index is the oldest (visual top).
        assertTrue(
            shouldLoadOlderMessages(
                lastVisibleIndex = 999,
                totalItems = 1_000,
                canLoadOlder = true,
                searching = false,
            ),
        )
        assertTrue(
            shouldLoadOlderMessages(
                lastVisibleIndex = 995,
                totalItems = 1_000,
                canLoadOlder = true,
                searching = false,
            ),
        )
        assertFalse(
            shouldLoadOlderMessages(
                lastVisibleIndex = 100,
                totalItems = 1_000,
                canLoadOlder = true,
                searching = false,
            ),
        )
    }

    @Test
    fun `older messages never auto-load while searching or exhausted`() {
        assertFalse(
            shouldLoadOlderMessages(
                lastVisibleIndex = 9,
                totalItems = 10,
                canLoadOlder = true,
                searching = true,
            ),
        )
        assertFalse(
            shouldLoadOlderMessages(
                lastVisibleIndex = 999,
                totalItems = 1_000,
                canLoadOlder = false,
                searching = false,
            ),
        )
        assertFalse(
            shouldLoadOlderMessages(
                lastVisibleIndex = null,
                totalItems = 0,
                canLoadOlder = true,
                searching = false,
            ),
        )
    }
}
