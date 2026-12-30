package com.hamseda.walkie.transport

import android.content.Context
import kotlinx.coroutines.CancellationException
import com.hamseda.walkie.util.AppLog
import com.hamseda.walkie.proto.Protocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/**
 * User-facing, one-to-one Bluetooth transport selector.
 *
 * A phone that supports LE Coded PHY + Extended Advertising exposes both
 * endpoints. When the peer is found on LE Coded PHY we prefer secure L2CAP
 * CoC; Classic-only peers continue to use the existing secure RFCOMM path.
 * This keeps Android 8/9 and older Bluetooth chipsets compatible without
 * making the UI or session layer aware of multiple Bluetooth backends.
 */
class HybridBluetoothTransport(context: Context) : Transport {

    private val classic = BluetoothTransport(context.applicationContext)
    private val leLongRange = BluetoothLeLongRangeTransport(context.applicationContext)

    override val type: TransportType = TransportType.BLUETOOTH

    private val _state = MutableStateFlow(TransportState.IDLE)
    override val state: StateFlow<TransportState> = _state.asStateFlow()

    private val _error = MutableStateFlow<TransportError?>(null)
    override val error: StateFlow<TransportError?> = _error.asStateFlow()

    private val _peers = MutableStateFlow<List<PeerDevice>>(emptyList())
    override val peers: StateFlow<List<PeerDevice>> = _peers.asStateFlow()

    private val _discoverable = MutableStateFlow(false)
    override val discoverable: StateFlow<Boolean> = _discoverable.asStateFlow()

    private val incomingMutable = MutableSharedFlow<ByteArray>()
    override val incomingFrames: SharedFlow<ByteArray> = incomingMutable.asSharedFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val selectionLock = Any()
    private val connectionGeneration = AtomicLong(0L)

    @Volatile private var selectedChild: Transport? = null
    @Volatile private var waitingForLeFallback: Boolean = false
    @Volatile private var switchingToClassicFallback: Boolean = false

    /**
     * True while an incoming listen is live (setup or waiting) and no peer
     * has been selected yet. While listening, startDiscovery()/connect()
     * are refused: scanning/connecting would tear down the listener the
     * user is waiting on. Cleared on selection of a CONNECTED child,
     * both-children-dead failure, disconnect, and resetForRelisten.
     */
    @Volatile private var listening: Boolean = false

    /** One frame held from a non-selected connected child; see [forwardFrames]. */
    private class StashedFrame(val bytes: ByteArray, val atMs: Long)

    /**
     * Bounded HELLO stash for the non-selected child, guarded by
     * [selectionLock]. Both children can connect near-simultaneously
     * (attacker on Classic, legitimate peer on LE, or vice versa); the
     * second child's HELLO used to be discarded, so if the selected
     * child then died the legitimate peer waited forever for a handshake
     * whose HELLO we threw away. Stashed frames replay if selection
     * switches to that child while it is still CONNECTED and fresh.
     */
    private val stashedFrames = HashMap<Transport, ArrayDeque<StashedFrame>>()

    init {
        scope.launch { classic.state.collect { refreshChildState(classic) } }
        scope.launch { leLongRange.state.collect { refreshChildState(leLongRange) } }
        scope.launch { classic.error.collect { refreshSelectedError() } }
        scope.launch { leLongRange.error.collect { refreshSelectedError() } }
        scope.launch { classic.peers.collect { mergePeers() } }
        scope.launch { leLongRange.peers.collect { mergePeers() } }
        scope.launch { classic.discoverable.collect { refreshDiscoverable() } }
        scope.launch { leLongRange.discoverable.collect { refreshDiscoverable() } }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            classic.incomingFrames.collect { forwardFrames(classic, it) }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            leLongRange.incomingFrames.collect { forwardFrames(leLongRange, it) }
        }
    }

    override fun availability(): Availability {
        val classicAvailability = classic.availability()
        val leAvailability = leLongRange.availability()
        val supported = classicAvailability.supported || leAvailability.supported
        val enabled = (classicAvailability.supported && classicAvailability.enabled) ||
            (leAvailability.supported && leAvailability.enabled)
        val reason = when {
            !supported -> "bluetooth_unsupported"
            !enabled -> "bluetooth_disabled"
            else -> ""
        }
        return Availability(supported, enabled, reason)
    }

    override fun clearError() {
        classic.clearError()
        leLongRange.clearError()
        _error.value = null
    }

    /**
     * Child transport operations are best-effort so one unavailable radio
     * does not prevent the other from working. Cancellation is different:
     * it belongs to the caller and must never be swallowed by runCatching.
     */
    private suspend fun runChildOperation(label: String, action: suspend () -> Unit): Boolean {
        return try {
            action()
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AppLog.log(TAG, "$label failed: ${failure.javaClass.simpleName}: ${failure.message}")
            false
        }
    }

    override suspend fun startDiscovery() {
        if (listening) {
            AppLog.log(TAG, "discovery ignored: Bluetooth listener is waiting for a peer")
            return
        }
        if (hasActiveConnectionAttempt()) {
            AppLog.log(TAG, "discovery ignored: a Bluetooth connection is active or starting")
            return
        }
        val attempt = connectionGeneration.incrementAndGet()
        synchronized(selectionLock) {
            selectedChild = null
            clearStashLocked()
            _error.value = null
            _state.value = TransportState.IDLE
        }

        val classicSupported = classic.availability().supported
        val leSupported = leLongRange.availability().supported
        if (!classicSupported && !leSupported) {
            _error.value = TransportError.Unsupported("Bluetooth is unavailable")
            _state.value = TransportState.UNAVAILABLE
            return
        }

        val classicStarted = classicSupported &&
            runChildOperation("Classic discovery") { classic.startDiscovery() }
        val leStarted = leSupported &&
            runChildOperation("LE discovery") { leLongRange.startDiscovery() }

        mergePeers()
        val started = (classicStarted && classic.state.value == TransportState.DISCOVERING) ||
            (leStarted && leLongRange.state.value == TransportState.DISCOVERING)
        // Final publish rechecks selection under the lock: a peer that
        // connected while child discovery was starting must not be
        // overwritten with DISCOVERING/FAILED.
        var disconnectOther: Transport? = null
        var replayChild: Transport? = null
        synchronized(selectionLock) {
            if (connectionGeneration.get() != attempt) return
            when (val finalState = hybridDiscoveryFinalState(
                classic.state.value, leLongRange.state.value, started,
            )) {
                TransportState.CONNECTED -> {
                    val child = connectedChild()
                    if (child != null) {
                        disconnectOther = selectChildLocked(child)
                        replayChild = child
                    }
                }
                TransportState.DISCOVERING -> _state.value = TransportState.DISCOVERING
                else -> {
                    _error.value = classic.error.value ?: leLongRange.error.value
                        ?: TransportError.ConnectFailed("Bluetooth discovery could not start")
                    _state.value = finalState
                }
            }
        }
        disconnectOther?.let { launchInactiveDisconnect(it) }
        replayChild?.let { replayStash(it) }
        AppLog.log(
            TAG,
            "Bluetooth discovery started (Classic=$classicSupported, LE-Coded=$leSupported)",
        )
    }

    override suspend fun stopDiscovery() {
        runChildOperation("Classic stop discovery") { classic.stopDiscovery() }
        runChildOperation("LE stop discovery") { leLongRange.stopDiscovery() }
        mergePeers()
        synchronized(selectionLock) {
            if (selectedChild == null && !listening &&
                _state.value == TransportState.DISCOVERING
            ) {
                _state.value = TransportState.IDLE
            }
        }
    }

    override suspend fun prepareForConnect() {
        stopDiscovery()
    }

    override suspend fun prepareForListen() {
        stopDiscovery()
    }

    override suspend fun connect(peer: PeerDevice) {
        if (listening) {
            AppLog.log(TAG, "connect ignored: Bluetooth listener is waiting for a peer")
            return
        }
        if (hasActiveConnectionAttempt()) {
            AppLog.log(TAG, "connect ignored: a Bluetooth connection is active or starting")
            return
        }
        val attempt = connectionGeneration.incrementAndGet()
        synchronized(selectionLock) { clearStashLocked() }
        // Snapshot the RFCOMM discovery result before selectChild() shuts down
        // the unused scanner. It is the automatic compatibility fallback if
        // the remote advertises LE but its CoC endpoint cannot be established.
        val classicFallbackPeer = if (peer.transport == TransportType.BLUETOOTH_LE_LONG_RANGE) {
            classic.peers.value.firstOrNull { it.id.equals(peer.id, ignoreCase = true) }
        } else null

        stopDiscovery()
        val child = when (peer.transport) {
            TransportType.BLUETOOTH_LE_LONG_RANGE -> leLongRange
            TransportType.BLUETOOTH,
            TransportType.WIFI_DIRECT -> classic
        }
        selectChild(child)
        _state.value = TransportState.CONNECTING
        _error.value = null

        if (child === leLongRange) {
            waitingForLeFallback = classicFallbackPeer != null
        }
        try {
            child.connect(peer)
            if (child === leLongRange) {
                // LE GATT + secure CoC setup is asynchronous. Keep the public
                // transport in CONNECTING while it resolves so SessionManager
                // cannot fail the session before the RFCOMM compatibility path
                // has a chance to take over.
                val outcome = withTimeoutOrNull(Protocol.CONNECT_TIMEOUT_MS.toLong() + 1_500L) {
                    leLongRange.state.first {
                        it == TransportState.CONNECTED ||
                            it == TransportState.IDLE ||
                            it == TransportState.FAILED ||
                            it == TransportState.UNAVAILABLE
                    }
                }
                if (connectionGeneration.get() != attempt) return
                if (outcome != TransportState.CONNECTED && classicFallbackPeer != null) {
                    AppLog.log(
                        TAG,
                        "LE long-range setup did not complete; retrying the same peer over Classic RFCOMM",
                    )
                    runChildOperation("LE fallback disconnect") { leLongRange.disconnect() }
                    if (connectionGeneration.get() != attempt) return
                    selectedChild = classic
                    waitingForLeFallback = false
                    switchingToClassicFallback = true
                    _state.value = TransportState.CONNECTING
                    _error.value = null
                    try {
                        classic.connect(classicFallbackPeer)
                    } finally {
                        switchingToClassicFallback = false
                    }
                    return
                }
                waitingForLeFallback = false
                refreshChildState(leLongRange)
                return
            }
            refreshChildState(child)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (connectionGeneration.get() != attempt) return
            waitingForLeFallback = false
            switchingToClassicFallback = false
            _error.value = TransportError.ConnectFailed(
                "Bluetooth connection failed: ${e.message ?: e.javaClass.simpleName}",
            )
            _state.value = TransportState.FAILED
        }
    }

    override suspend fun listen() {
        if (listening) {
            AppLog.log(TAG, "listen ignored: already listening")
            return
        }
        if (hasActiveConnectionAttempt()) {
            AppLog.log(TAG, "listen ignored: a Bluetooth connection is active or starting")
            return
        }
        val attempt = connectionGeneration.incrementAndGet()
        waitingForLeFallback = false
        switchingToClassicFallback = false
        synchronized(selectionLock) {
            selectedChild = null
            clearStashLocked()
            listening = true
            _state.value = TransportState.IDLE
            _error.value = null
        }

        val classicSupported = classic.availability().supported
        val leSupported = leLongRange.availability().supported
        if (!classicSupported && !leSupported) {
            synchronized(selectionLock) {
                if (connectionGeneration.get() == attempt) {
                    listening = false
                    _error.value = TransportError.Unsupported("Bluetooth is unavailable")
                    _state.value = TransportState.UNAVAILABLE
                }
            }
            return
        }

        // Classic starts first and can accept a peer while LE setup
        // (GATT registration + advertising, seconds) is still running.
        val classicStarted = classicSupported &&
            runChildOperation("Classic listen") { classic.listen() }
        val leStarted = leSupported &&
            runChildOperation("LE listen") { leLongRange.listen() }
        // A disconnect/reconnect during child listen setup supersedes this
        // call; do not overwrite the newer state with this attempt's result.
        if (connectionGeneration.get() != attempt) return

        val classicReady = classicSupported && classicStarted &&
            classic.state.value != TransportState.FAILED &&
            classic.state.value != TransportState.UNAVAILABLE
        val leReady = leSupported && leStarted &&
            leLongRange.state.value != TransportState.FAILED &&
            leLongRange.state.value != TransportState.UNAVAILABLE
        // Final publish rechecks selection under the lock: a Classic peer
        // that connected during LE setup is already selected/CONNECTED,
        // and publishing the listening rest state (IDLE) here used to
        // overwrite CONNECTED and fail the live session.
        var disconnectOther: Transport? = null
        var replayChild: Transport? = null
        synchronized(selectionLock) {
            if (connectionGeneration.get() != attempt) return
            when (val finalState = hybridListenFinalState(
                classic.state.value, leLongRange.state.value, classicReady, leReady,
            )) {
                TransportState.CONNECTED -> {
                    val child = connectedChild()
                    if (child != null) {
                        disconnectOther = selectChildLocked(child)
                        replayChild = child
                    }
                }
                TransportState.CONNECTING, TransportState.AUTHENTICATING -> {
                    val child = if (classic.state.value == finalState) classic else leLongRange
                    listening = true
                    selectedChild = child
                    _state.value = finalState
                    _error.value = child.error.value
                }
                TransportState.FAILED, TransportState.UNAVAILABLE -> {
                    listening = false
                    _error.value = preferredChildError()
                        ?: TransportError.ConnectFailed("Bluetooth could not start listening")
                    _state.value = finalState
                }
                else -> {
                    // At least one child is listening (a peer that connected
                    // and died during setup may have cleared the flag).
                    listening = true
                    refreshDiscoverable()
                    _state.value = TransportState.IDLE
                    _error.value = null
                    AppLog.log(
                        TAG,
                        "Bluetooth incoming mode ready (Classic=$classicReady, LE-Coded=$leReady)",
                    )
                }
            }
        }
        disconnectOther?.let { launchInactiveDisconnect(it) }
        replayChild?.let { replayStash(it) }
    }

    override suspend fun sendFrame(frameBytes: ByteArray) {
        val child = selectedChild ?: connectedChild()
            ?: throw IOException("Bluetooth has no active one-to-one socket")
        child.sendFrame(frameBytes)
    }

    override suspend fun sendFrames(frames: List<ByteArray>) {
        if (frames.isEmpty()) return
        val child = selectedChild ?: connectedChild()
            ?: throw IOException("Bluetooth has no active one-to-one socket")
        child.sendFrames(frames)
    }

    override suspend fun disconnect() {
        val attempt = connectionGeneration.incrementAndGet()
        waitingForLeFallback = false
        switchingToClassicFallback = false
        synchronized(selectionLock) {
            listening = false
            selectedChild = null
            clearStashLocked()
        }
        runChildOperation("Classic disconnect") { classic.disconnect() }
        runChildOperation("LE disconnect") { leLongRange.disconnect() }
        synchronized(selectionLock) {
            // A newer listen/connect started during child teardown owns
            // the published state now; do not overwrite it with IDLE.
            if (connectionGeneration.get() != attempt) return
            selectedChild = null
            _state.value = TransportState.IDLE
            _error.value = null
            _discoverable.value = false
            _peers.value = emptyList()
        }
    }

    /** Reset both children before a session-layer re-listen. */
    override suspend fun resetForRelisten() {
        val attempt = connectionGeneration.incrementAndGet()
        waitingForLeFallback = false
        switchingToClassicFallback = false
        synchronized(selectionLock) {
            listening = false
            selectedChild = null
            clearStashLocked()
        }
        runChildOperation("Classic resetForRelisten") { classic.resetForRelisten() }
        runChildOperation("LE resetForRelisten") { leLongRange.resetForRelisten() }
        synchronized(selectionLock) {
            if (connectionGeneration.get() != attempt) return
            selectedChild = null
            _state.value = TransportState.IDLE
            _error.value = null
            _discoverable.value = false
            _peers.value = emptyList()
        }
    }

    override fun noteUnauthenticatedPeerFailure() {
        (selectedChild ?: connectedChild())?.noteUnauthenticatedPeerFailure()
    }

    override fun close() {
        classic.close()
        leLongRange.close()
        scope.cancel()
    }

    private fun connectedChild(): Transport? = when {
        classic.state.value == TransportState.CONNECTED -> classic
        leLongRange.state.value == TransportState.CONNECTED -> leLongRange
        else -> null
    }

    private fun hasActiveConnectionAttempt(): Boolean =
        connectedChild() != null ||
            classic.state.value == TransportState.CONNECTING ||
            leLongRange.state.value == TransportState.CONNECTING

    private fun otherChild(child: Transport): Transport =
        if (child === classic) leLongRange else classic

    /** Error to surface when both children are dead: radio-off wins. */
    private fun preferredChildError(): TransportError? =
        listOfNotNull(classic.error.value, leLongRange.error.value)
            .firstOrNull { it is TransportError.RadioDisabled }
            ?: classic.error.value ?: leLongRange.error.value

    private fun selectChild(child: Transport) {
        val disconnectOther = synchronized(selectionLock) { selectChildLocked(child) }
        disconnectOther?.let { launchInactiveDisconnect(it) }
        replayStash(child)
    }

    /**
     * Select [child] and publish its state. Caller holds [selectionLock].
     * Returns the other child to disconnect asynchronously (only when the
     * selected child is CONNECTED), or null when selection was refused
     * because a different child is already CONNECTED and selected.
     */
    private fun selectChildLocked(child: Transport): Transport? {
        val current = selectedChild
        if (current != null && current !== child &&
            current.state.value == TransportState.CONNECTED
        ) return null
        selectedChild = child
        if (child.state.value == TransportState.CONNECTED) listening = false
        _state.value = child.state.value
        _error.value = child.error.value
        return if (child.state.value == TransportState.CONNECTED) otherChild(child) else null
    }

    private fun launchInactiveDisconnect(other: Transport) {
        // Guard the async disconnect with the connection generation: if the
        // user disconnects and reconnects via the other child before this
        // job runs, it must not tear down the new attempt. Also re-check
        // selection at run time: the "inactive" child may have become the
        // selected one (stash-replay switch) in the meantime.
        val selectionGeneration = connectionGeneration.get()
        scope.launch {
            if (connectionGeneration.get() == selectionGeneration &&
                selectedChild !== other
            ) {
                runChildOperation("inactive Bluetooth transport disconnect") { other.disconnect() }
            }
        }
    }

    private fun refreshChildState(source: Transport?) {
        var disconnectOther: Transport? = null
        var replayChild: Transport? = null
        synchronized(selectionLock) {
            val selected = selectedChild
            if (selected != null) {
                if (source != null && source !== selected) {
                    // Non-selected child changed. Only act when it died
                    // too and that leaves a listening hybrid with both
                    // children dead (handled below via selected death);
                    // a non-selected CONNECTED peer's frames are stashed
                    // by forwardFrames until/unless selection switches.
                    return@synchronized
                }
                val childState = selected.state.value
                if (((selected === leLongRange && waitingForLeFallback) ||
                        (selected === classic && switchingToClassicFallback)) &&
                    (childState == TransportState.IDLE ||
                        childState == TransportState.UNAVAILABLE ||
                        childState == TransportState.FAILED)
                ) {
                    // Hold the user-facing session at CONNECTING until connect()
                    // chooses the already-discovered RFCOMM fallback or publishes
                    // the final LE failure.
                    _state.value = TransportState.CONNECTING
                    _error.value = null
                    return@synchronized
                }
                if (childState == TransportState.IDLE ||
                    childState == TransportState.UNAVAILABLE ||
                    childState == TransportState.FAILED
                ) {
                    val other = otherChild(selected)
                    when {
                        other.state.value == TransportState.CONNECTED -> {
                            // The other child already has a peer (its HELLO
                            // is stashed). Switch instead of publishing a
                            // loss: the session continues with that peer.
                            AppLog.log(
                                TAG,
                                "selected Bluetooth child ended; switching to the " +
                                    "already-connected other child",
                            )
                            selectedChild = other
                            listening = false
                            _state.value = TransportState.CONNECTED
                            _error.value = other.error.value
                            replayChild = other
                        }
                        listening && hybridBothChildrenDead(
                            classic.state.value, leLongRange.state.value,
                        ) -> {
                            // e.g. Bluetooth turned off mid-listen: publish
                            // the failure, never a silent IDLE the session
                            // would wait on forever.
                            selectedChild = null
                            listening = false
                            _error.value = preferredChildError()
                                ?: TransportError.ConnectFailed(
                                    "Bluetooth listening failed on both radios",
                                )
                            _state.value = TransportState.FAILED
                        }
                        listening -> {
                            // One child died but the other is still
                            // listening: keep waiting on it (IDLE rest
                            // state), do not fail the session.
                            selectedChild = null
                            _state.value = TransportState.IDLE
                            _error.value = null
                        }
                        else -> {
                            selectedChild = null
                            _state.value = childState
                            _error.value = selected.error.value
                        }
                    }
                } else {
                    if (childState == TransportState.CONNECTED) listening = false
                    _state.value = childState
                    _error.value = selected.error.value
                }
                return@synchronized
            }

            when {
                classic.state.value == TransportState.CONNECTED -> {
                    disconnectOther = selectChildLocked(classic)
                    replayChild = classic
                }
                leLongRange.state.value == TransportState.CONNECTED -> {
                    disconnectOther = selectChildLocked(leLongRange)
                    replayChild = leLongRange
                }
                classic.state.value == TransportState.CONNECTING -> {
                    selectedChild = classic
                    _state.value = TransportState.CONNECTING
                }
                leLongRange.state.value == TransportState.CONNECTING -> {
                    selectedChild = leLongRange
                    _state.value = TransportState.CONNECTING
                }
                listening && hybridBothChildrenDead(
                    classic.state.value, leLongRange.state.value,
                ) -> {
                    listening = false
                    _error.value = preferredChildError()
                        ?: TransportError.ConnectFailed(
                            "Bluetooth listening failed on both radios",
                        )
                    _state.value = TransportState.FAILED
                }
                !listening && (classic.state.value == TransportState.DISCOVERING ||
                    leLongRange.state.value == TransportState.DISCOVERING) -> {
                    _state.value = TransportState.DISCOVERING
                }
                !classic.availability().supported && !leLongRange.availability().supported -> {
                    _state.value = TransportState.UNAVAILABLE
                }
                else -> {
                    _state.value = TransportState.IDLE
                    _error.value = null
                }
            }
        }
        disconnectOther?.let { launchInactiveDisconnect(it) }
        replayChild?.let { replayStash(it) }
    }

    private suspend fun forwardFrames(source: Transport, frame: ByteArray) {
        var disconnectOther: Transport? = null
        val deliver = synchronized(selectionLock) {
            if (selectedChild == null && source.state.value == TransportState.CONNECTED) {
                disconnectOther = selectChildLocked(source)
            }
            when {
                selectedChild === source -> true
                source.state.value == TransportState.CONNECTED -> {
                    // Non-selected connected child: stash (bounded) for a
                    // possible selection switch instead of discarding the
                    // peer's HELLO outright.
                    stashFrameLocked(source, frame)
                    false
                }
                else -> {
                    discardStaleFrame(frame)
                    false
                }
            }
        }
        disconnectOther?.let { launchInactiveDisconnect(it) }
        if (deliver) {
            // Selection may have switched while we were off-lock; only
            // deliver if this child is still the selected one.
            if (selectedChild === source) {
                incomingMutable.emit(frame)
            } else {
                synchronized(selectionLock) {
                    if (source.state.value == TransportState.CONNECTED) {
                        stashFrameLocked(source, frame)
                    } else {
                        discardStaleFrame(frame)
                    }
                }
            }
        }
    }

    /** Caller holds [selectionLock]. Bounded, expiring, wipes evictions. */
    private fun stashFrameLocked(source: Transport, frame: ByteArray) {
        val nowMs = System.currentTimeMillis()
        val queue = stashedFrames.getOrPut(source) { ArrayDeque() }
        while (queue.isNotEmpty() && nowMs - queue.first().atMs > STASH_TTL_MS) {
            discardStaleFrame(queue.removeFirst().bytes)
        }
        while (queue.size >= MAX_STASHED_FRAMES) {
            discardStaleFrame(queue.removeFirst().bytes)
        }
        queue.addLast(StashedFrame(frame, nowMs))
    }

    /** Caller holds [selectionLock]. Wipes every stashed frame. */
    private fun clearStashLocked() {
        for (queue in stashedFrames.values) {
            while (queue.isNotEmpty()) discardStaleFrame(queue.removeFirst().bytes)
        }
        stashedFrames.clear()
    }

    /**
     * Replay fresh stashed frames for [child] after it becomes selected,
     * in arrival order. Stale frames, or frames whose child is no longer
     * selected/CONNECTED, are wiped instead of delivered.
     */
    private fun replayStash(child: Transport) {
        val frames = synchronized(selectionLock) {
            val queue = stashedFrames.remove(child) ?: return
            val nowMs = System.currentTimeMillis()
            val fresh = ArrayList<ByteArray>()
            while (queue.isNotEmpty()) {
                val stashed = queue.removeFirst()
                if (nowMs - stashed.atMs > STASH_TTL_MS) {
                    discardStaleFrame(stashed.bytes)
                } else {
                    fresh.add(stashed.bytes)
                }
            }
            fresh
        }
        if (frames.isEmpty()) return
        scope.launch {
            for (frame in frames) {
                if (selectedChild === child &&
                    child.state.value == TransportState.CONNECTED
                ) {
                    AppLog.log(TAG, "replaying stashed frame from newly selected Bluetooth child")
                    incomingMutable.emit(frame)
                } else {
                    discardStaleFrame(frame)
                }
            }
        }
    }

    private suspend fun mergePeers() {
        val merged = LinkedHashMap<String, PeerDevice>()
        classic.peers.value.forEach { merged[it.id] = it }
        // Prefer Coded PHY when both discovery paths identify the same phone.
        leLongRange.peers.value.forEach { merged[it.id] = it }
        _peers.value = merged.values.toList()
    }

    private fun refreshSelectedError() {
        selectedChild?.let { _error.value = it.error.value }
    }

    private fun refreshDiscoverable() {
        // Preserve the established system discoverability UX whenever Classic
        // is available; LE advertising is the fallback on LE-only hardware.
        _discoverable.value = if (classic.availability().supported) {
            classic.discoverable.value
        } else {
            leLongRange.discoverable.value
        }
    }

    companion object {
        private const val TAG = "HamSedaBluetoothHybrid"
        /** Non-selected-child stash bound (HELLO + a few handshake frames). */
        private const val MAX_STASHED_FRAMES = 4
        /** Stashed frames older than the handshake window are wiped. */
        private const val STASH_TTL_MS = 30_000L
    }
}

/** True when both hybrid children are in a terminal dead state. */
internal fun hybridBothChildrenDead(
    classicState: TransportState,
    leState: TransportState,
): Boolean =
    (classicState == TransportState.FAILED || classicState == TransportState.UNAVAILABLE) &&
        (leState == TransportState.FAILED || leState == TransportState.UNAVAILABLE)

/**
 * Final state for hybrid listen(): a child that connected/connecting
 * during the other child's setup always wins over the listening rest
 * state (IDLE) and over a one-child failure. Both children unready is a
 * failure (UNAVAILABLE only when both report it), never silent IDLE.
 */
internal fun hybridListenFinalState(
    classicState: TransportState,
    leState: TransportState,
    classicReady: Boolean,
    leReady: Boolean,
): TransportState = when {
    classicState == TransportState.CONNECTED || leState == TransportState.CONNECTED ->
        TransportState.CONNECTED
    classicState == TransportState.CONNECTING || leState == TransportState.CONNECTING ->
        TransportState.CONNECTING
    classicState == TransportState.AUTHENTICATING || leState == TransportState.AUTHENTICATING ->
        TransportState.AUTHENTICATING
    !classicReady && !leReady ->
        if (classicState == TransportState.UNAVAILABLE &&
            leState == TransportState.UNAVAILABLE
        ) {
            TransportState.UNAVAILABLE
        } else {
            TransportState.FAILED
        }
    else -> TransportState.IDLE
}

/**
 * Final state for hybrid startDiscovery(): a peer that connected while
 * child discovery was starting wins over DISCOVERING/FAILED.
 */
internal fun hybridDiscoveryFinalState(
    classicState: TransportState,
    leState: TransportState,
    started: Boolean,
): TransportState = when {
    classicState == TransportState.CONNECTED || leState == TransportState.CONNECTED ->
        TransportState.CONNECTED
    classicState == TransportState.CONNECTING || leState == TransportState.CONNECTING ->
        TransportState.CONNECTING
    classicState == TransportState.AUTHENTICATING || leState == TransportState.AUTHENTICATING ->
        TransportState.AUTHENTICATING
    started -> TransportState.DISCOVERING
    classicState == TransportState.UNAVAILABLE && leState == TransportState.UNAVAILABLE ->
        TransportState.UNAVAILABLE
    else -> TransportState.FAILED
}
