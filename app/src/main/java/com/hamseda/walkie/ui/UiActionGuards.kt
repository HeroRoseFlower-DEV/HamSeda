package com.hamseda.walkie.ui

/**
 * Pure, Android-free guards for one-shot UI actions. Kept separate from the
 * composables/ViewModels so the double-tap and race behaviour is unit
 * testable without a device.
 */

/**
 * Claims a one-shot action for a single key (e.g. an incoming file offer
 * id). The first [tryClaim] for a key wins; further claims for the same key
 * fail until [release] (the action genuinely failed and may be retried) or
 * [resetUnless] (a different item is now showing). This stops a double-tap
 * on Accept from invoking the engine twice — the second call used to report
 * the offer as "expired" even though the first tap had accepted it.
 */
class OneShotClaim {
    private var claimedKey: String? = null

    @Synchronized
    fun tryClaim(key: String): Boolean {
        if (claimedKey == key) return false
        claimedKey = key
        return true
    }

    /** Frees [key] after a genuine failure so the user can try again. */
    @Synchronized
    fun release(key: String) {
        if (claimedKey == key) claimedKey = null
    }

    /** Drops the claim when the showing item is no longer [key]. */
    @Synchronized
    fun resetUnless(key: String?) {
        if (claimedKey != key) claimedKey = null
    }

    @Synchronized
    fun isClaimed(key: String): Boolean = claimedKey == key
}

/**
 * Single-flight gate for actions that must not overlap themselves: an
 * activity-result picker launch (a double-tap before the picker window
 * appears used to launch it twice), a one-shot recovery, and similar.
 * [tryAcquire] wins exactly once until [release] — the picker callback,
 * a launch failure, or the action finishing. Thread-safe because
 * callbacks and taps can arrive on different threads.
 */
class SingleFlightGate {
    private var held = false

    @Synchronized
    fun tryAcquire(): Boolean {
        if (held) return false
        held = true
        return true
    }

    @Synchronized
    fun release() {
        held = false
    }

    @Synchronized
    fun isHeld(): Boolean = held
}

/**
 * Whether a loading spinner has run long enough to be replaced by a
 * retry affordance: the awaited value (settings, the service binder,
 * the profile name) normally arrives within a frame or two, so still
 * not [loaded] after [timeoutMs] means the read/bind is stuck (hung
 * DataStore, dead collector, service that never connects) and
 * spinning forever would strand the user on a dead screen.
 */
fun loadTimedOut(
    elapsedMs: Long,
    loaded: Boolean,
    timeoutMs: Long = 5_000L,
): Boolean = !loaded && timeoutMs > 0 && elapsedMs >= timeoutMs

/** Settings-screen spelling of [loadTimedOut]; kept for its callers. */
fun settingsLoadTimedOut(
    elapsedMs: Long,
    loaded: Boolean,
    timeoutMs: Long = 5_000L,
): Boolean = loadTimedOut(elapsedMs = elapsedMs, loaded = loaded, timeoutMs = timeoutMs)

/**
 * Whether a file-requests deep link (notification tap) may navigate to
 * the Files screen now. It must not yank the user out of the profile
 * gate or SAS pairing; the request stays pending until navigation is
 * unblocked instead of being dropped or forcing the jump.
 */
fun shouldOpenFileRequests(requested: Boolean, navigationBlocked: Boolean): Boolean =
    requested && !navigationBlocked

/**
 * SAS confirmation may be sent at most once per code. After tapping
 * "codes match" the waiting row appears and shifts the buttons, so the
 * second half of a double-tap could otherwise land on "codes don't match"
 * and abort a session the user just approved. [reset] when the code clears
 * so the next pairing (even with a coincidentally equal code) starts fresh.
 */
class SasConfirmGuard {
    private var confirmedCode: String? = null

    @Synchronized
    fun tryConfirm(code: String?): Boolean {
        if (code == null) return false
        if (confirmedCode == code) return false
        confirmedCode = code
        return true
    }

    @Synchronized
    fun reset() {
        confirmedCode = null
    }
}

/**
 * Generation counter for session-start attempts. Cancelling while a start
 * is still winding down the previous session (restartIdle can wait seconds)
 * must stop that attempt from starting a session the user just cancelled,
 * and must not let its cleanup clear a newer attempt's "starting" flag.
 */
class StartGeneration {
    private var generation = 0

    @Synchronized
    fun begin(): Int = ++generation

    @Synchronized
    fun invalidate() {
        generation++
    }

    @Synchronized
    fun isCurrent(candidate: Int): Boolean = candidate == generation
}

/**
 * Whether to proactively ask for POST_NOTIFICATIONS when the user reaches
 * the discovery screen (about to start a session, whose foreground-service
 * notification needs it). Ask at most once per process, and never again
 * after a denial the system still lets us explain ([rationale] true means
 * the user already said no once) — the Files screen card stays as the
 * explicit opt-in. A permanently-denied permission has rationale=false, but
 * launching then is a silent no-op, and [askedThisProcess] bounds it.
 */
fun shouldAutoRequestNotificationPermission(
    sdkInt: Int,
    granted: Boolean,
    rationale: Boolean,
    askedThisProcess: Boolean,
): Boolean = sdkInt >= 33 && !granted && !rationale && !askedThisProcess

/**
 * The transport may only be switched while no session exists AND none is
 * starting: during start the phase is still IDLE (previous session winding
 * down / service starting), and switching then would move the pending
 * session to a radio the user did not pick for it.
 */
fun transportSwitchEnabled(phaseIsIdle: Boolean, sessionStarting: Boolean): Boolean =
    phaseIsIdle && !sessionStarting

/**
 * Next chat-history window size when paging older messages in, or null
 * when there is nothing (more) to page. The engine serves the newest
 * [currentWindow] messages, so a full window ([loadedCount] reaching it)
 * means older history may exist; a short window means the whole history
 * is already loaded. Returning null for a short window also stops a
 * second page request while the first is still in flight (the loaded
 * count is still the old, smaller window's), so scroll triggers cannot
 * run the window away.
 */
fun nextMessageWindow(currentWindow: Int, loadedCount: Int, pageSize: Int): Int? {
    if (currentWindow <= 0 || pageSize <= 0) return null
    if (loadedCount < currentWindow) return null
    if (currentWindow > Int.MAX_VALUE - pageSize) return null
    return currentWindow + pageSize
}

/**
 * Whether scrolling the (reversed) chat list should page older messages
 * in: the last visible index is the OLDEST end of the reversed list, so
 * approaching [totalItems] means the user reached the top of the loaded
 * history. Never while searching — a short filtered list always has its
 * last item visible, which would page the entire history in unasked.
 */
fun shouldLoadOlderMessages(
    lastVisibleIndex: Int?,
    totalItems: Int,
    canLoadOlder: Boolean,
    searching: Boolean,
    threshold: Int = 5,
): Boolean {
    if (!canLoadOlder || searching) return false
    if (lastVisibleIndex == null || totalItems <= 0) return false
    return lastVisibleIndex >= totalItems - threshold
}
