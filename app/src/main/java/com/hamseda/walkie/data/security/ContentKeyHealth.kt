package com.hamseda.walkie.data.security

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Observable health of the at-rest content key, so key loss degrades to a
 * surfaced recovery state instead of a crash-loop / silently empty chats.
 *
 * Set by the database open callback (probe of stored ciphertext) and by
 * the decrypt cache (first-seen per-row failures). The UI is expected to
 * observe [state]: anything other than [State.HEALTHY]/[State.UNKNOWN]
 * means stored messages cannot be read and the user should be offered
 * the quarantine-and-reset recovery
 * (MessageDatabase.quarantineEncryptedStore) — never an automatic wipe.
 */
object ContentKeyHealth {

    enum class State {
        /** Database not opened yet in this process. */
        UNKNOWN,

        /** Key present and stored ciphertext authenticates. */
        HEALTHY,

        /**
         * Ciphertext exists but the Keystore alias is gone (key
         * invalidation, restore onto a new device, …). Old rows are
         * unreadable; new writes are refused rather than encrypted
         * under a replacement key.
         */
        KEY_MISSING,

        /**
         * A key exists but does not authenticate stored ciphertext
         * (e.g. database restored from another device/install). Same
         * recovery as [KEY_MISSING].
         */
        KEY_MISMATCH,
    }

    private val _state = MutableStateFlow(State.UNKNOWN)
    val state: StateFlow<State> = _state.asStateFlow()

    /**
     * Distinct ciphertext values that failed to decrypt in this process.
     * One corrupt row increments this once (failures are cached), so a
     * small non-zero value with [State.HEALTHY] means isolated row
     * damage, not key loss.
     */
    private val _corruptValueCount = MutableStateFlow(0)
    val corruptValueCount: StateFlow<Int> = _corruptValueCount.asStateFlow()

    /**
     * True only for states where stored ciphertext is unreadable and
     * quarantine-and-reset is the recovery. UNKNOWN (not probed yet)
     * and HEALTHY must never trigger it.
     */
    fun isKeyLoss(state: State): Boolean =
        state == State.KEY_MISSING || state == State.KEY_MISMATCH

    fun report(state: State) {
        _state.value = state
    }

    fun reportCorruptValue() {
        _corruptValueCount.value += 1
    }

    /** After a quarantine reset, before the fresh database is opened. */
    fun reset() {
        _state.value = State.UNKNOWN
        _corruptValueCount.value = 0
    }
}
