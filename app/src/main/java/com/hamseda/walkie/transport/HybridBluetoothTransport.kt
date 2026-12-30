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
        if (hasActiveConnectionAttempt()) {
            AppLog.log(TAG, "discovery ignored: a Bluetooth connection is active or starting")
            return
        }
        selectedChild = null
        _error.value = null
        _state.value = TransportState.IDLE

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
        refreshChildState(null)
        val started = (classicStarted && classic.state.value == TransportState.DISCOVERING) ||
            (leStarted && leLongRange.state.value == TransportState.DISCOVERING)
        if (started) {
            _state.value = TransportState.DISCOVERING
        } else {
            _error.value = classic.error.value ?: leLongRange.error.value
                ?: TransportError.ConnectFailed("Bluetooth discovery could not start")
            _state.value = TransportState.FAILED
        }
        AppLog.log(
            TAG,
            "Bluetooth discovery started (Classic=$classicSupported, LE-Coded=$leSupported)",
        )
    }

    override suspend fun stopDiscovery() {
        runChildOperation("Classic stop discovery") { classic.stopDiscovery() }
        runChildOperation("LE stop discovery") { leLongRange.stopDiscovery() }
        mergePeers()
        if (selectedChild == null && _state.value == TransportState.DISCOVERING) {
            _state.value = TransportState.IDLE
        }
    }

    override suspend fun prepareForConnect() {
        stopDiscovery()
    }

    override suspend fun prepareForListen() {
        stopDiscovery()
    }

    override suspend fun connect(peer: PeerDevice) {
        if (hasActiveConnectionAttempt()) {
            AppLog.log(TAG, "connect ignored: a Bluetooth connection is active or starting")
            return
        }
        val attempt = connectionGeneration.incrementAndGet()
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
        if (hasActiveConnectionAttempt()) {
            AppLog.log(TAG, "listen ignored: a Bluetooth connection is active or starting")
            return
        }
        val attempt = connectionGeneration.incrementAndGet()
        waitingForLeFallback = false
        switchingToClassicFallback = false
        selectedChild = null
        _state.value = TransportState.IDLE
        _error.value = null

        val classicSupported = classic.availability().supported
        val leSupported = leLongRange.availability().supported
        if (!classicSupported && !leSupported) {
            _error.value = TransportError.Unsupported("Bluetooth is unavailable")
            _state.value = TransportState.UNAVAILABLE
            return
        }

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
        if (!classicReady && !leReady) {
            _error.value = classic.error.value ?: leLongRange.error.value
                ?: TransportError.ConnectFailed("Bluetooth could not start listening")
            _state.value = TransportState.FAILED
        } else {
            refreshDiscoverable()
            _state.value = TransportState.IDLE
            AppLog.log(TAG, "Bluetooth incoming mode ready (Classic=$classicReady, LE-Coded=$leReady)")
        }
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
        connectionGeneration.incrementAndGet()
        waitingForLeFallback = false
        switchingToClassicFallback = false
        runChildOperation("Classic disconnect") { classic.disconnect() }
        runChildOperation("LE disconnect") { leLongRange.disconnect() }
        selectedChild = null
        _state.value = TransportState.IDLE
        _error.value = null
        _discoverable.value = false
        _peers.value = emptyList()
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

    private fun selectChild(child: Transport) {
        val other = if (child === classic) leLongRange else classic
        synchronized(selectionLock) {
            val current = selectedChild
            if (current != null && current !== child &&
                current.state.value == TransportState.CONNECTED
            ) return
            selectedChild = child
        }
        // Guard the async disconnect with the connection generation: if the
        // user disconnects and reconnects via the other child before this
        // job runs, it must not tear down the new attempt.
        val selectionGeneration = connectionGeneration.get()
        scope.launch {
            if (connectionGeneration.get() == selectionGeneration) {
                runChildOperation("inactive Bluetooth transport disconnect") { other.disconnect() }
            }
        }
        _state.value = child.state.value
        _error.value = child.error.value
    }

    private fun refreshChildState(source: Transport?) {
        val selected = selectedChild
        if (selected != null) {
            if (source != null && source !== selected) return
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
                return
            }
            if (childState == TransportState.IDLE ||
                childState == TransportState.UNAVAILABLE ||
                childState == TransportState.FAILED
            ) {
                selectedChild = null
                _state.value = childState
                _error.value = selected.error.value
            } else {
                _state.value = childState
                _error.value = selected.error.value
            }
            return
        }

        when {
            classic.state.value == TransportState.CONNECTED -> selectChild(classic)
            leLongRange.state.value == TransportState.CONNECTED -> selectChild(leLongRange)
            classic.state.value == TransportState.CONNECTING -> {
                selectedChild = classic
                _state.value = TransportState.CONNECTING
            }
            leLongRange.state.value == TransportState.CONNECTING -> {
                selectedChild = leLongRange
                _state.value = TransportState.CONNECTING
            }
            classic.state.value == TransportState.DISCOVERING ||
                leLongRange.state.value == TransportState.DISCOVERING -> {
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

    private suspend fun forwardFrames(source: Transport, frame: ByteArray) {
        if (selectedChild == null && source.state.value == TransportState.CONNECTED) {
            selectChild(source)
        }
        if (selectedChild === source) {
            incomingMutable.emit(frame)
        } else {
            discardStaleFrame(frame)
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
    }
}
