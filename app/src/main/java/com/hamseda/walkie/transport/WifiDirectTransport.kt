package com.hamseda.walkie.transport

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.location.LocationManager
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.hamseda.walkie.proto.FrameException
import com.hamseda.walkie.proto.FramedSocket
import com.hamseda.walkie.proto.Protocol
import com.hamseda.walkie.util.AppLog
import com.hamseda.walkie.util.PermissionHelper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetSocketAddress
import java.net.BindException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Android reports BUSY when a previous P2P radio transition has not completed.
 * Retry only that transient condition; all other failures remain fail-fast.
 */
internal object P2pListenRetryPolicy {
    const val MAX_ATTEMPTS = 3

    fun delayBeforeRetryMs(reasonCode: Int, failedAttempt: Int): Long? {
        if (reasonCode != WifiP2pManager.BUSY) return null
        return when (failedAttempt) {
            1 -> 250L
            2 -> 500L
            else -> null
        }
    }
}

/**
 * Primary transport: Wi-Fi Direct (Wi-Fi P2P).
 *
 * Flow: [startDiscovery] → peer list via framework discovery → [connect]
 * with WPS-PBC → framework negotiates group owner → the group owner opens
 * a [ServerSocket] on [Protocol.WIFI_DIRECT_PORT], the client opens a TCP
 * socket to the negotiated group-owner address (never hard-coded) →
 * [FramedSocket] carries the session frames.
 *
 * Incoming connections are handled symmetrically: when the framework
 * reports a formed group and this device is the owner, the transport
 * accepts the peer's socket without any prior outgoing [connect] call.
 * An accepted owner-side peer must send its HELLO preamble within the
 * pending-peer gate deadline before CONNECTED is published; stalling or
 * garbage peers are evicted (with a cooldown for repeat offenders) and
 * the owner listener keeps accepting, mirroring the LE GATT gate.
 *
 * No internet, no access point, no router: the group is negotiated directly
 * between the two phones over the Wi-Fi radio.
 */
class WifiDirectTransport(private val context: Context) : AbstractFramedStreamTransport(), Transport {
    override val tag: String = TAG

    override val type = TransportType.WIFI_DIRECT

    private val _state = MutableStateFlow(TransportState.IDLE)
    override val state: StateFlow<TransportState> = _state.asStateFlow()

    private val _error = MutableStateFlow<TransportError?>(null)
    override val error: StateFlow<TransportError?> = _error.asStateFlow()

    private val _peers = MutableStateFlow<List<PeerDevice>>(emptyList())
    override val peers: StateFlow<List<PeerDevice>> = _peers.asStateFlow()

    // Wi-Fi Direct P2P discovery finds nearby devices without an explicit
    // "discoverable" step, so this is always true.
    override val discoverable: StateFlow<Boolean> =
        MutableStateFlow(true).asStateFlow()

    private val _incomingFrames = MutableSharedFlow<ByteArray>()
    override val incomingFrames: SharedFlow<ByteArray> = _incomingFrames.asSharedFlow()

    override val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    // Volatile: read from receiver/framework callbacks and operation
    // coroutines on different threads; replaced on channel loss.
    @Volatile private var manager: WifiP2pManager? = null
    @Volatile private var channel: WifiP2pManager.Channel? = null
    @Volatile private var receiverRegistered = false
    private val receiverLock = Any()

    @Volatile private var p2pEnabled = false
    @Volatile private var p2pListenModeActive = false
    @Volatile private var p2pDiscoveryActive = false
    // Volatile: read lock-free by reader coroutines (onFrame). Every
    // replacement bumps operationGeneration, and guards check the
    // generation first, but the reference itself must also be safely
    // published (mirrors Bluetooth's synchronized readerGate).
    @Volatile private var framed: FramedSocket? = null
    @Volatile private var serverSocket: ServerSocket? = null

    /**
     * Deadline/cooldown gate for the unauthenticated TCP peer holding the
     * group-owner accept slot while it sends its HELLO preamble. Without
     * it the first device to connect to the owner port was installed as
     * CONNECTED and burned the whole listen/connect attempt (mirrors the
     * LE GATT pending-peer gate). Keyed by the peer's group IP address.
     */
    private val pendingPeerGate = PendingPeerGate(
        pendingTimeoutMs = PENDING_PEER_TIMEOUT_MS,
        // No progress stage on a stream socket: the HELLO preamble either
        // arrives within the pending timeout or the peer is evicted.
        progressExtensionMs = 0L,
        maxStalls = PENDING_PEER_MAX_STALLS,
        stallWindowMs = PENDING_PEER_STALL_WINDOW_MS,
        cooldownMs = PENDING_PEER_COOLDOWN_MS,
    )

    /** Accepted owner socket still proving itself to the gate; closed by Stop. */
    @Volatile private var pendingOwnerSocket: Socket? = null
    /** Socket currently inside the blocking client connect loop; closed by Stop/disconnect. */
    @Volatile private var inFlightClientSocket: Socket? = null
    /** Connected TCP socket retained only to expose the Wi-Fi Direct interface address. */
    @Volatile private var connectedSocket: Socket? = null

    override val localAddress: String?
        get() = connectedSocket?.localAddress?.hostAddress
    /**
     * Keeps the Wi-Fi radio at full performance during an active P2P session.
     * Without it, Doze can throttle the radio mid-call and stall voice.
     * Acquired on socket ready, released on disconnect.
     */
    private var wifiLock: WifiManager.WifiLock? = null

    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        try {
            val wm = context.applicationContext.getSystemService(WifiManager::class.java)
            val lock = wm?.createWifiLock(
                WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                "HamSeda:P2pSession",
            )
            lock?.let {
                it.acquire()
                wifiLock = it
                AppLog.log(TAG, "Wi-Fi lock acquired for P2P session")
            }
        } catch (e: Exception) {
            AppLog.log(TAG, "Wi-Fi lock acquire failed: ${e.javaClass.simpleName}")
        }
    }

    private fun releaseWifiLock() {
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
            AppLog.log(TAG, "Wi-Fi lock release failed: ${e.javaClass.simpleName}")
        } finally {
            wifiLock = null
        }
    }
    @Volatile private var socketJob: Job? = null
    @Volatile private var connectWatchdog: Job? = null
    /** Async radio cleanup launched by disconnect(); joined only by close(). */
    @Volatile private var radioCleanupJob: Job? = null
    /**
     * Address of the peer the user selected for the in-flight outgoing
     * connect, or null when listening/idle. A formed group is only adopted
     * for this peer (see P2pGroupAdoptionPolicy); cleared once the socket
     * is established or the attempt ends.
     */
    @Volatile private var pendingConnectPeerAddress: String? = null
    /** Generation currently verifying a formed group, to dedupe broadcasts. */
    private val groupCheckInFlight = java.util.concurrent.atomic.AtomicReference<Long?>()
    // Invalidates framework callbacks/socket jobs that complete after Stop/disconnect.
    private val operationGeneration = AtomicLong(0L)
    private val discoveryGeneration = AtomicLong(0L)
    private val peerSnapshotGeneration = AtomicLong(0L)
    @Volatile private var listeningRequested = false

    private fun ensureInit(force: Boolean = false): Boolean {
        if (!force && manager != null && channel != null) return true
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)) {
            return false
        }
        return try {
            val m = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
                ?: return false
            manager = m
            // ChannelListener: if the framework kills the channel (wifi
            // toggle, service restart…), drop the cached handles so the
            // next operation re-initializes instead of failing silently.
            // Identity-checked: a late channel-lost callback for an old
            // channel must not null out a replacement channel.
            val createdHolder = java.util.concurrent.atomic.AtomicReference<WifiP2pManager.Channel?>()
            val created = m.initialize(context, Looper.getMainLooper()) {
                AppLog.log(TAG, "p2p channel lost; will re-initialize on next use")
                scope.launch {
                    mutex.withLock {
                        if (channel != null && channel === createdHolder.get()) {
                            channel = null
                            manager = null
                        }
                    }
                }
            }
            createdHolder.set(created)
            channel = created
            channel != null
        } catch (e: Exception) {
            Log.w(TAG, "wifi p2p init failed", e)
            false
        }
    }

    override fun availability(): Availability {
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)) {
            return Availability(false, false, "wifi_direct_unsupported")
        }
        if (!ensureInit()) return Availability(false, false, "wifi_direct_init_failed")
        ensureReceiver()
        return Availability(true, p2pEnabled, if (p2pEnabled) "" else "wifi_direct_disabled")
    }

    override fun clearError() {
        _error.value = null
    }

    // ------------------------------------------------------------ discovery

    // Permissions (NEARBY_WIFI_DEVICES / location) are checked explicitly at
    // the top of this function; lint cannot follow the early return.
    @SuppressLint("MissingPermission")
    override suspend fun startDiscovery() {
        // Never let a stale scan request overwrite a live/connecting
        // session state with UNAVAILABLE/FAILED from the preflight below.
        if (_state.value == TransportState.CONNECTED ||
            _state.value == TransportState.CONNECTING ||
            _state.value == TransportState.AUTHENTICATING ||
            listeningRequested
        ) {
            AppLog.log(TAG, "p2p discovery ignored: connection active or listening")
            return
        }
        val scanAttempt = discoveryGeneration.incrementAndGet()
        _peers.value = emptyList()
        _error.value = null

        val missing = PermissionHelper.missingWifiDirectPermissions(context)
        if (missing.isNotEmpty()) {
            AppLog.log(TAG, "p2p discovery blocked: missing runtime permissions=${missing.joinToString()}")
            _error.value = TransportError.PermissionDenied(missing)
            _state.value = TransportState.UNAVAILABLE
            return
        }
        if (!ensureInit()) {
            _state.value = TransportState.UNAVAILABLE
            _error.value = TransportError.Unsupported("wifi_direct_unsupported")
            return
        }

        // Wi-Fi Direct peer discovery requires the device-wide Location switch
        // to be enabled on Android, even when the app uses NEARBY_WIFI_DEVICES
        // with neverForLocation. This is separate from granting app permission.
        val locationEnabled = isSystemLocationEnabled()
        val wifiEnabled = try {
            (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
                ?.isWifiEnabled
        } catch (e: Exception) {
            AppLog.log(TAG, "could not read Wi-Fi radio state: ${e.javaClass.simpleName}")
            null
        }
        AppLog.log(
            TAG,
            "p2p discovery preflight: sdk=${Build.VERSION.SDK_INT}, " +
                "wifiEnabled=$wifiEnabled, locationServicesEnabled=$locationEnabled, " +
                "wifiDiscoveryPermissionGranted=${PermissionHelper.missingWifiDirectPermissions(context).isEmpty()}",
        )
        if (locationEnabled == false) {
            AppLog.log(TAG, "p2p discovery blocked: system Location services are disabled")
            _error.value = TransportError.ConnectFailed("location services disabled")
            _state.value = TransportState.FAILED
            return
        }

        // Seed the current radio state before deciding it is disabled. This
        // also makes startDiscovery() safe when called before availability().
        ensureReceiver()
        if (Build.VERSION.SDK_INT >= 29) {
            // The state-changed broadcast is not guaranteed to replay after
            // a receiver is registered. Query the framework directly and wait
            // briefly, otherwise a fresh launch can misclassify an enabled
            // P2P radio as disabled and never invoke discoverPeers().
            refreshP2pEnabledState()
        }
        if (discoveryGeneration.get() != scanAttempt) {
            AppLog.log(TAG, "p2p discovery preflight superseded by a newer radio operation")
            return
        }
        AppLog.log(TAG, "p2p discovery radio check: p2pEnabled=$p2pEnabled, wifiEnabled=$wifiEnabled")
        if (!p2pEnabled) {
            _state.value = TransportState.UNAVAILABLE
            _error.value = TransportError.RadioDisabled(TransportType.WIFI_DIRECT)
            AppLog.log(TAG, "p2p discovery blocked: Wi-Fi P2P radio is disabled")
            return
        }
        val mgr = manager
        val ch = channel
        if (mgr == null || ch == null) {
            _state.value = TransportState.UNAVAILABLE
            _error.value = TransportError.Unsupported("wifi_direct_init_failed")
            return
        }
        // Exit a previous explicit LISTEN/discovery mode completely before
        // starting a new scan, and wait for Android's callback to avoid mode
        // transition races between old and new requests.
        if (p2pListenModeActive || p2pDiscoveryActive) {
            val stopFailure = stopP2pRadioModeAndAwait()
            if (discoveryGeneration.get() != scanAttempt) {
                AppLog.log(TAG, "p2p mode transition superseded; not starting a stale discovery scan")
                return
            }
            if (stopFailure != null) {
                AppLog.log(TAG, "could not clear previous P2P mode before scan: $stopFailure")
                _error.value = TransportError.ConnectFailed("Wi-Fi Direct could not switch to scan mode: $stopFailure")
                _state.value = TransportState.FAILED
                return
            }
        }
        if (discoveryGeneration.get() != scanAttempt) return
        mutex.withLock {
            // connect() and disconnect() take this mutex too. Re-check the
            // discovery token after waiting for it so an old scan cannot
            // restart the radio after a newer connect/listen request.
            if (discoveryGeneration.get() != scanAttempt ||
                listeningRequested ||
                _state.value == TransportState.CONNECTING ||
                _state.value == TransportState.AUTHENTICATING ||
                _state.value == TransportState.CONNECTED
            ) return@withLock

            p2pDiscoveryActive = true
            try {
                mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        if (discoveryGeneration.get() != scanAttempt) return
                        p2pDiscoveryActive = true
                        p2pListenModeActive = false
                        _state.value = TransportState.DISCOVERING
                        _error.value = null
                        AppLog.log(TAG, "p2p discovery started; waiting for peer-change broadcasts")
                        // Some framework/OEM versions do not send a fresh
                        // PEERS_CHANGED broadcast for an already cached list.
                        // Query it once on success as well as on later broadcasts.
                        requestCurrentPeers(scanAttempt, "discovery-start")
                    }

                    override fun onFailure(reason: Int) {
                        if (discoveryGeneration.get() != scanAttempt) return
                        p2pDiscoveryActive = false
                        val name = reasonName(reason)
                        AppLog.log(TAG, "p2p discovery failed: $name (code=$reason)")
                        _error.value = TransportError.ConnectFailed(
                            "discovery failed: $name (code=$reason)",
                        )
                        _state.value = TransportState.IDLE
                    }
                })
            } catch (e: SecurityException) {
                if (discoveryGeneration.get() != scanAttempt) return@withLock
                p2pDiscoveryActive = false
                AppLog.log(TAG, "p2p discovery denied by Android: ${e.message}")
                val stillMissing = PermissionHelper.missingWifiDirectPermissions(context)
                if (stillMissing.isNotEmpty()) {
                    _error.value = TransportError.PermissionDenied(stillMissing)
                    _state.value = TransportState.UNAVAILABLE
                } else {
                    _error.value = TransportError.ConnectFailed(
                        "Wi-Fi Direct discovery was denied by Android; re-check nearby-device/location permissions",
                    )
                    _state.value = TransportState.FAILED
                }
            } catch (e: IllegalStateException) {
                if (discoveryGeneration.get() != scanAttempt) return@withLock
                p2pDiscoveryActive = false
                AppLog.log(TAG, "p2p discovery rejected by framework: ${e.message}")
                _error.value = TransportError.ConnectFailed("Wi-Fi Direct discovery could not be started")
                _state.value = TransportState.FAILED
            }
        }
    }

    override suspend fun stopDiscovery() {
        discoveryGeneration.incrementAndGet()
        // Never kill an active incoming-listen session when DiscoveryScreen
        // disposes (e.g. on rotation or navigation). Only stop active discovery.
        if (p2pDiscoveryActive && !listeningRequested) {
            val stopFailure = stopP2pRadioModeAndAwait()
            if (stopFailure != null) {
                AppLog.log(TAG, "P2P discovery stop returned: $stopFailure")
            }
        }
        if (_state.value == TransportState.DISCOVERING ||
            _state.value == TransportState.FAILED ||
            _state.value == TransportState.UNAVAILABLE
        ) {
            _state.value = TransportState.IDLE
        }
        _error.value = null
    }

    // ------------------------------------------------------------- connect

    // Permissions (discovery + ACCESS_LOCAL_NETWORK on API 37+) are checked
    // explicitly at the top of this function; lint cannot follow the early
    // return.
    @SuppressLint("MissingPermission")
    override suspend fun connect(peer: PeerDevice) {
        if (_state.value == TransportState.CONNECTED ||
            _state.value == TransportState.CONNECTING ||
            _state.value == TransportState.AUTHENTICATING
        ) {
            AppLog.log(TAG, "p2p connect ignored: state=${_state.value}")
            return
        }
        // Discovery permission AND local-network access (API 37+) — the P2P
        // group socket is a local-network connection and would otherwise be
        // silently blocked on Android 17.
        val missing = PermissionHelper.missingWifiDirectConnectPermissions(context)
        if (missing.isNotEmpty()) {
            _error.value = TransportError.PermissionDenied(missing)
            _state.value = TransportState.FAILED
            return
        }
        // Claim the attempt under the mutex, then run the long framework
        // operations (radio-mode stop, connection-info query, connect
        // callback — up to ~18s combined) WITHOUT holding it. Previously
        // the whole connect held the mutex, so disconnect()/reconnect
        // queued behind it for 10-20s. Every await below is followed by a
        // generation check: disconnect() bumps the generation first, so a
        // superseded attempt aborts without touching state.
        val attempt = mutex.withLock {
            if (_state.value == TransportState.CONNECTED ||
                _state.value == TransportState.CONNECTING ||
                _state.value == TransportState.AUTHENTICATING
            ) return
            discoveryGeneration.incrementAndGet()
            listeningRequested = false
            pendingConnectPeerAddress = peer.id
            val claimed = operationGeneration.incrementAndGet()
            if (!ensureInit() || !p2pEnabled) {
                pendingConnectPeerAddress = null
                _error.value = TransportError.RadioDisabled(TransportType.WIFI_DIRECT)
                _state.value = TransportState.FAILED
                return
            }
            registerReceiver()
            _state.value = TransportState.CONNECTING
            _error.value = null
            claimed
        }
        val wifiEnabled = try {
            (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
                ?.isWifiEnabled
        } catch (_: SecurityException) {
            null
        }
        AppLog.log(
            TAG,
            "p2p connect preflight: sdk=${Build.VERSION.SDK_INT}, wifiEnabled=$wifiEnabled, " +
                "p2pEnabled=$p2pEnabled, channelReady=${channel != null}, " +
                "peerAddressValid=${isUsablePeerAddress(peer.id)}, " +
                "listenModeActive=$p2pListenModeActive, discoveryActive=$p2pDiscoveryActive",
        )
        if (p2pListenModeActive) {
            val stopFailure = stopP2pRadioModeAndAwait()
            if (operationGeneration.get() != attempt) return
            if (stopFailure != null) {
                AppLog.log(TAG, "connect aborted: could not exit P2P listen mode: $stopFailure")
                failConnectAttempt(
                    attempt,
                    TransportError.ConnectFailed(
                        "Wi-Fi Direct could not exit listen mode: $stopFailure",
                    ),
                )
                return
            }
        }
        if (!isUsablePeerAddress(peer.id)) {
            AppLog.log(TAG, "connect aborted: selected P2P peer address is missing or masked")
            failConnectAttempt(attempt, TransportError.PeerNotFound("peer address unavailable"))
            return
        }
        // Do not call stopPeerDiscovery() immediately before connect().
        // The P2P framework ends discovery as part of connection setup;
        // issuing an asynchronous stop right before connect can race on
        // some vendor stacks. First check whether a group already exists,
        // then submit the connect request directly.
        val existing = requestConnectionInfoSync()
        if (operationGeneration.get() != attempt) return
        if (existing != null && existing.groupFormed) {
            // A pre-existing group is adopted ONLY if it provably contains
            // exactly the selected peer. Previously any formed group was
            // adopted, so a leftover group with a different device (or an
            // extra member) silently became the session transport.
            when (verifyGroupMatchesPeer(peer.id, existing)) {
                P2pGroupMatch.MATCH -> {
                    if (operationGeneration.get() != attempt) return
                    AppLog.log(TAG, "reusing existing p2p group with the selected peer; skipping invitation")
                    onConnectionInfo(existing, attempt, groupVerified = true)
                    return
                }
                P2pGroupMatch.MISMATCH, P2pGroupMatch.UNKNOWN -> {
                    if (operationGeneration.get() != attempt) return
                    AppLog.log(
                        TAG,
                        "existing p2p group does not provably contain only the selected peer; " +
                            "removing it before inviting the selected peer",
                    )
                    val removeFailure = removeGroupAndAwait()
                    if (operationGeneration.get() != attempt) return
                    if (removeFailure != null) {
                        failConnectAttempt(
                            attempt,
                            TransportError.ConnectFailed(
                                "an existing Wi-Fi Direct group with another device " +
                                    "could not be removed: $removeFailure",
                            ),
                        )
                        return
                    }
                    // Group removed: fall through and invite the selected peer.
                }
            }
        }

        val config = try {
            buildP2pConfig(peer)
        } catch (e: Exception) {
            AppLog.log(TAG, "could not build P2P connect config: ${e.javaClass.simpleName}: ${e.message}")
            failConnectAttempt(attempt, TransportError.PeerNotFound("peer address unavailable"))
            return
        }
        val connectResult = p2pConnect(config)
        if (operationGeneration.get() != attempt) return
        if (!connectResult.accepted) {
            val afterFailure = requestConnectionInfoSync()
            if (operationGeneration.get() != attempt) return
            if (afterFailure?.groupFormed == true) {
                // The framework rejected the invitation yet a group exists:
                // that is exactly the pre-existing-group case, so require
                // the same strict identity proof before adopting it.
                if (verifyGroupMatchesPeer(peer.id, afterFailure) == P2pGroupMatch.MATCH) {
                    if (operationGeneration.get() != attempt) return
                    AppLog.log(TAG, "connect callback failed but group with selected peer formed; adopting it")
                    onConnectionInfo(afterFailure, attempt, groupVerified = true)
                    return
                }
                if (operationGeneration.get() != attempt) return
                AppLog.log(TAG, "connect callback failed and formed group is not provably the selected peer; removing it")
                removeGroupAndAwait()
                failConnectAttempt(
                    attempt,
                    TransportError.ConnectFailed(
                        "Wi-Fi Direct group was formed with a different device; " +
                            "it was removed, please retry",
                    ),
                )
                return
            }
            val stopFailure = stopP2pRadioModeAndAwait()
            if (operationGeneration.get() != attempt) return
            val detail = connectResult.detail.ifBlank { "unknown framework failure" }
            AppLog.log(
                TAG,
                "p2p connect rejected: $detail; peerAddressValid=${isUsablePeerAddress(peer.id)}" +
                    (stopFailure?.let { "; radioCleanup=$it" } ?: ""),
            )
            failConnectAttempt(
                attempt,
                TransportError.ConnectFailed("wi-fi direct connect rejected by framework: $detail"),
            )
            return
        }
        p2pListenModeActive = false
        AppLog.log(TAG, "p2p connect initiated; waiting for peer to accept the system invitation")
        // Watchdog: the framework reports nothing when the peer ignores
        // the system invitation prompt — fail visibly instead of hanging
        // in CONNECTING forever. Armed under the mutex so a disconnect
        // that already landed cannot leave a live watchdog behind.
        mutex.withLock {
            if (operationGeneration.get() != attempt ||
                _state.value != TransportState.CONNECTING
            ) return@withLock
            connectWatchdog?.cancel()
            connectWatchdog = scope.launch {
                delay(Protocol.P2P_INVITE_TIMEOUT_MS)

                // Some OEM P2P stacks miss/delay the final connection-change
                // broadcast. Re-query the authoritative state before declaring
                // that the peer did not accept the invitation.
                val latestInfo = requestConnectionInfoSync()
                if (operationGeneration.get() != attempt ||
                    _state.value != TransportState.CONNECTING
                ) return@launch
                if (latestInfo?.groupFormed == true) {
                    // The invitation went to the selected peer, so an
                    // unverifiable member list is not fatal here; a group
                    // that provably contains someone else is.
                    if (verifyGroupMatchesPeer(peer.id, latestInfo) == P2pGroupMatch.MISMATCH) {
                        if (operationGeneration.get() != attempt) return@launch
                        AppLog.log(TAG, "invitation watchdog found a group with a different device; removing it")
                        removeGroupAndAwait()
                        failConnectAttempt(
                            attempt,
                            TransportError.ConnectFailed(
                                "Wi-Fi Direct group was formed with a different device; " +
                                    "it was removed, please retry",
                            ),
                        )
                        return@launch
                    }
                    if (operationGeneration.get() != attempt ||
                        _state.value != TransportState.CONNECTING
                    ) return@launch
                    AppLog.log(
                        TAG,
                        "invitation watchdog recovered an already-formed P2P group; adopting it",
                    )
                    onConnectionInfo(latestInfo, attempt, groupVerified = true)
                    return@launch
                }

                mutex.withLock {
                    if (operationGeneration.get() != attempt ||
                        _state.value != TransportState.CONNECTING
                    ) return@withLock
                    AppLog.log(
                        TAG,
                        "p2p invitation timed out with no formed group " +
                            "(groupFormed=${latestInfo?.groupFormed}, peer may need to accept on the other device)",
                    )
                    // Invalidate delayed framework callbacks before publishing
                    // FAILED, so a stale response cannot resurrect this attempt.
                    operationGeneration.incrementAndGet()
                    listeningRequested = false
                    pendingConnectPeerAddress = null
                    p2pDiscoveryActive = false
                    p2pListenModeActive = false
                    try {
                        manager?.cancelConnect(channel, null)
                    } catch (_: Exception) {}
                    _error.value = TransportError.ConnectFailed(
                        "Wi-Fi Direct group was not formed before timeout; verify the other device is listening and accept its system invitation",
                    )
                    _state.value = TransportState.FAILED
                }
            }
        }
    }

    /**
     * Fail the outgoing attempt [attempt] if it is still current. Bumps the
     * generation so delayed framework callbacks cannot resurrect it.
     */
    private suspend fun failConnectAttempt(attempt: Long, error: TransportError) {
        mutex.withLock {
            if (operationGeneration.get() != attempt) return@withLock
            operationGeneration.incrementAndGet()
            listeningRequested = false
            pendingConnectPeerAddress = null
            connectWatchdog?.cancel()
            connectWatchdog = null
            _error.value = error
            _state.value = TransportState.FAILED
        }
    }

    /**
     * Poll the formed group's membership until it provably matches/mismatches
     * the selected peer or the bounded window expires (UNKNOWN). Membership
     * can lag group formation briefly on some stacks, hence the retries;
     * a definitive MATCH/MISMATCH returns immediately.
     */
    @SuppressLint("MissingPermission")
    private suspend fun verifyGroupMatchesPeer(
        selectedPeerAddress: String,
        info: WifiP2pInfo,
    ): P2pGroupMatch {
        repeat(GROUP_VERIFY_ATTEMPTS) { index ->
            val snapshot = requestGroupInfoSync()
            val match = if (snapshot == null) {
                P2pGroupMatch.UNKNOWN
            } else {
                P2pGroupAdoptionPolicy.evaluate(
                    selectedPeerAddress = selectedPeerAddress,
                    isGroupOwner = info.isGroupOwner,
                    ownerAddress = snapshot.first,
                    clientAddresses = snapshot.second,
                )
            }
            if (match != P2pGroupMatch.UNKNOWN) return match
            if (index < GROUP_VERIFY_ATTEMPTS - 1) delay(GROUP_VERIFY_RETRY_DELAY_MS)
        }
        return P2pGroupMatch.UNKNOWN
    }

    /**
     * Snapshot of the current group's owner/client P2P addresses, or null
     * when the framework does not answer. Addresses are compared only
     * against the user-selected peer; they are never logged.
     */
    @SuppressLint("MissingPermission")
    private suspend fun requestGroupInfoSync(
        timeoutMs: Long = 1_500L,
    ): Pair<String?, List<String?>>? {
        val mgr = manager ?: return null
        val ch = channel ?: return null
        if (PermissionHelper.missingWifiDirectPermissions(context).isNotEmpty()) return null
        return try {
            withTimeout(timeoutMs) {
                val deferred = CompletableDeferred<Pair<String?, List<String?>>?>()
                try {
                    mgr.requestGroupInfo(ch) { group ->
                        deferred.complete(
                            if (group == null) {
                                null
                            } else {
                                group.owner?.deviceAddress to
                                    group.clientList.map { it?.deviceAddress }
                            },
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    deferred.complete(null)
                }
                deferred.await()
            }
        } catch (e: TimeoutCancellationException) {
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Modern P2P connect config: WifiP2pConfig.Builder (API 29+); legacy
     * constructor below that.
     */
    private fun isUsablePeerAddress(address: String): Boolean =
        address.matches(Regex("(?i)^(?:[0-9a-f]{2}:){5}[0-9a-f]{2}$")) &&
            !address.equals("02:00:00:00:00:00", ignoreCase = true) &&
            !address.equals("00:00:00:00:00:00", ignoreCase = true)

    @SuppressLint("NewApi")
    private fun buildP2pConfig(peer: PeerDevice): WifiP2pConfig {
        require(isUsablePeerAddress(peer.id)) { "Wi-Fi Direct peer address is unavailable" }
        if (Build.VERSION.SDK_INT >= 29) {
            val builder = WifiP2pConfig.Builder()
                .setDeviceAddress(android.net.MacAddress.fromString(peer.id))
                .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
            if (Build.VERSION.SDK_INT >= 36) {
                val pccSupported = try {
                    manager?.isPccModeSupported() == true
                } catch (e: Exception) {
                    AppLog.log(TAG, "PCC capability query failed: ${e.javaClass.simpleName}")
                    false
                }
                if (pccSupported) {
                    builder.setPccModeConnectionType(
                        WifiP2pConfig.PCC_MODE_CONNECTION_TYPE_LEGACY_OR_R2,
                    )
                }
                AppLog.log(TAG, "P2P R1/R2 compatibility supported=$pccSupported")
            }
            return builder.build().apply {
                @Suppress("DEPRECATION")
                wps.setup = WpsInfo.PBC
                // Keep modern and legacy configurations consistent. Prefer this
                // device as group owner where supported so its TCP listener can
                // be brought up immediately after group formation.
                @Suppress("DEPRECATION")
                groupOwnerIntent = 7
            }
        }
        // Android 8/9 expose the legacy WifiP2pConfig API but do not expose
        // a public group-band selector. Keep Wi-Fi Direct available and let
        // the framework choose a legal channel; the negotiated frequency is
        // recorded after group formation. Do not use hidden APIs or reflection.
        AppLog.log(
            TAG,
            "legacy Wi-Fi Direct config on API ${Build.VERSION.SDK_INT}; " +
                "operating band is selected by Android (2.4 GHz cannot be forced)",
        )
        return WifiP2pConfig().apply {
            deviceAddress = peer.id
            @Suppress("DEPRECATION")
            wps.setup = WpsInfo.PBC
            @Suppress("DEPRECATION")
            groupOwnerIntent = 7
        }
    }

    private data class P2pConnectResult(
        val accepted: Boolean,
        val failureCode: Int? = null,
        val detail: String = "",
    )

    /**
     * Preserve Android's callback result so ERROR(0), BUSY, permission failure,
     * and callback timeout can be distinguished in diagnostics.
     */
    @SuppressLint("MissingPermission")
    private suspend fun p2pConnect(config: WifiP2pConfig): P2pConnectResult {
        val mgr = manager ?: return P2pConnectResult(false, detail = "manager unavailable")
        val ch = channel ?: return P2pConnectResult(false, detail = "channel unavailable")
        return try {
            withTimeout(10_000) {
                val done = CompletableDeferred<P2pConnectResult>()
                mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        Log.i(TAG, "p2p connect accepted by framework")
                        p2pDiscoveryActive = false
                        p2pListenModeActive = false
                        done.complete(P2pConnectResult(true))
                    }

                    override fun onFailure(reason: Int) {
                        val name = reasonName(reason)
                        AppLog.log(TAG, "p2p connect failed: $name (code=$reason)")
                        done.complete(P2pConnectResult(false, reason, "$name (code=$reason)"))
                    }
                })
                done.await()
            }
        } catch (e: TimeoutCancellationException) {
            AppLog.log(TAG, "p2p connect attempt timed out")
            P2pConnectResult(false, detail = "framework callback timed out")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val detail = "${e.javaClass.simpleName}: ${e.message}"
            AppLog.log(TAG, "p2p connect request failed: $detail")
            P2pConnectResult(false, detail = detail)
        }
    }

    override suspend fun listen() {
        // Idempotent: a second listen() while already listening must not
        // bump the generation or restart the radio (would drop an inbound
        // connection racing the redundant call).
        if (listeningRequested) {
            AppLog.log(TAG, "listen() ignored: already listening")
            return
        }
        // A listen() during a live session must not bump the generation:
        // that would make isReaderActive() false forever for the live
        // reader, which then exits silently with the state still CONNECTED
        // (a zombie transport reporting itself healthy). Refuse with a log
        // instead of killing the session invisibly; the state is untouched.
        // These guards run before the permission checks so a redundant
        // listen() cannot overwrite a live session's state with FAILED.
        if (_state.value == TransportState.CONNECTED ||
            _state.value == TransportState.AUTHENTICATING ||
            _state.value == TransportState.CONNECTING
        ) {
            AppLog.log(TAG, "listen() ignored: session already active")
            return
        }
        // Waiting for an incoming peer supersedes every outstanding discovery
        // request, including one still waiting for a framework radio callback.
        discoveryGeneration.incrementAndGet()
        val missing = PermissionHelper.missingWifiDirectConnectPermissions(context)
        if (missing.isNotEmpty()) {
            _error.value = TransportError.PermissionDenied(missing)
            _state.value = TransportState.FAILED
            return
        }
        if (!ensureInit()) {
            _error.value = TransportError.Unsupported("wifi_direct_unsupported")
            _state.value = TransportState.FAILED
            return
        }
        // Claim under the mutex (short); the framework awaits below run
        // outside it so disconnect() never queues behind listen setup.
        val attempt = mutex.withLock {
            if (listeningRequested ||
                _state.value == TransportState.CONNECTED ||
                _state.value == TransportState.AUTHENTICATING ||
                _state.value == TransportState.CONNECTING
            ) return
            val claimed = operationGeneration.incrementAndGet()
            listeningRequested = true
            pendingConnectPeerAddress = null
            registerReceiver()
            claimed
        }

        // First pick up a group that may already have formed while the user
        // moved from Search to Wait. Only initiate radio listening if no group
        // already exists. Listening has no selected peer, so any group peer
        // is acceptable here; identity is established by the session
        // handshake (ECDH + SAS), never by the P2P address.
        val existing = requestConnectionInfoSync()
        if (attempt != operationGeneration.get() || !listeningRequested) return
        if (existing != null && existing.groupFormed) {
            AppLog.log(TAG, "picking up existing p2p group while listening")
            onConnectionInfo(existing, attempt)
            return
        }

        val listenFailure = startP2pListenMode(attempt)
        if (attempt != operationGeneration.get() || !listeningRequested) return
        if (listenFailure != null) {
            mutex.withLock {
                if (attempt != operationGeneration.get()) return@withLock
                listeningRequested = false
                AppLog.log(TAG, "p2p wait/listen mode failed: $listenFailure")
                _error.value = TransportError.ConnectFailed("p2p listen failed: $listenFailure")
                _state.value = TransportState.FAILED
            }
            return
        }
        AppLog.log(
            TAG,
            "Wi-Fi Direct incoming-listen mode active " +
                "(sdk=${Build.VERSION.SDK_INT}, mode=${if (Build.VERSION.SDK_INT >= 33) "startListening" else "discoverPeers-fallback"})",
        )
    }

    /**
     * Stops the explicitly tracked listening/discovery mode and waits for the
     * framework callback before another mode is started. This avoids stale
     * LISTEN state making later scans/connects look like a fresh operation.
     */
    @SuppressLint("MissingPermission")
    /**
     * Remove the P2P group with a bounded await and one retry. The
     * fire-and-forget removeGroup(channel, null) left stale groups behind
     * when the framework was busy; a lingering group blocks the next
     * connect with "group already exists" failures.
     */
    private suspend fun removeGroupAndAwait(): String? {
        val mgr = manager ?: return "manager unavailable"
        val ch = channel ?: return "channel unavailable"
        repeat(2) { attempt ->
            val done = CompletableDeferred<String?>()
            val listener = object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    done.complete(null)
                }

                override fun onFailure(reason: Int) {
                    done.complete("${reasonName(reason)} (code=$reason)")
                }
            }
            val failure = try {
                mgr.removeGroup(ch, listener)
                withTimeout(3_000L) { done.await() }
            } catch (e: TimeoutCancellationException) {
                "removeGroup timed out"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "${e.javaClass.simpleName}: ${e.message}"
            }
            if (failure == null) return null
            AppLog.log(TAG, "removeGroup attempt ${attempt + 1} failed: $failure")
            if (attempt == 0) delay(500L) // brief backoff before retry
        }
        return "removeGroup failed after 2 attempts"
    }

    private suspend fun stopP2pRadioModeAndAwait(): String? {
        val stopListen = Build.VERSION.SDK_INT >= 33 && p2pListenModeActive
        if (!stopListen && !p2pDiscoveryActive) return null
        val mgr = manager ?: return "manager unavailable"
        val ch = channel ?: return "channel unavailable"
        val done = CompletableDeferred<String?>()
        val listener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                p2pListenModeActive = false
                p2pDiscoveryActive = false
                done.complete(null)
            }

            override fun onFailure(reason: Int) {
                done.complete("${reasonName(reason)} (code=$reason)")
            }
        }
        return try {
            if (stopListen) mgr.stopListening(ch, listener)
            else mgr.stopPeerDiscovery(ch, listener)
            withTimeout(3_000L) { done.await() }.also { failure ->
                if (failure != null) AppLog.log(TAG, "P2P radio mode stop rejected: $failure")
            }
        } catch (e: TimeoutCancellationException) {
            "stop operation timed out"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "${e.javaClass.simpleName}: ${e.message}"
        }
    }

    /**
     * API 33+ has an explicit P2P LISTEN state. On older Android versions,
     * keep the radio active using discoverPeers() as the compatible fallback.
     * Neither path changes the UI state to DISCOVERING: the user explicitly
     * selected the wait role, and an incoming group is handled by the receiver.
     *
     * Returns null on success or a diagnostic reason on failure.
     */
    @SuppressLint("MissingPermission")
    private suspend fun startP2pListenMode(expectedGeneration: Long): String? {
        val mgr = manager ?: return "manager unavailable"
        val ch = channel ?: return "channel unavailable"

        for (failedAttempt in 1..P2pListenRetryPolicy.MAX_ATTEMPTS) {
            // A new connect/stop operation invalidates this listener request.
            // Do not retry a stale operation after the radio has been repurposed.
            if (operationGeneration.get() != expectedGeneration || !listeningRequested) {
                return "listen request superseded"
            }

            val result = CompletableDeferred<Int?>()
            val listener = object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (operationGeneration.get() == expectedGeneration && listeningRequested) {
                        if (Build.VERSION.SDK_INT >= 33) {
                            p2pListenModeActive = true
                            p2pDiscoveryActive = false
                        } else {
                            p2pDiscoveryActive = true
                            p2pListenModeActive = false
                        }
                    }
                    result.complete(null)
                }

                override fun onFailure(reason: Int) {
                    if (operationGeneration.get() == expectedGeneration) {
                        p2pListenModeActive = false
                        p2pDiscoveryActive = false
                    }
                    result.complete(reason)
                }
            }

            try {
                if (Build.VERSION.SDK_INT >= 33) {
                    mgr.startListening(ch, listener)
                } else {
                    mgr.discoverPeers(ch, listener)
                }

                val failureCode = withTimeout(5_000L) { result.await() }
                if (failureCode == null) return null

                val retryDelayMs = P2pListenRetryPolicy.delayBeforeRetryMs(
                    reasonCode = failureCode,
                    failedAttempt = failedAttempt,
                )
                if (retryDelayMs != null) {
                    AppLog.log(
                        TAG,
                        "p2p listen framework busy (code=$failureCode); " +
                            "retrying attempt=${failedAttempt + 1}/${P2pListenRetryPolicy.MAX_ATTEMPTS} " +
                            "after ${retryDelayMs}ms",
                    )
                    delay(retryDelayMs)
                    continue
                }
                return "${reasonName(failureCode)} (code=$failureCode)"
            } catch (e: TimeoutCancellationException) {
                return "framework callback timed out"
            } catch (e: CancellationException) {
                throw e
            } catch (e: SecurityException) {
                return "permission denied: ${e.message}"
            } catch (e: Exception) {
                return "${e.javaClass.simpleName}: ${e.message}"
            }
        }
        return "listen mode failed after ${P2pListenRetryPolicy.MAX_ATTEMPTS} attempts"
    }

    /**
     * Prepare Wi-Fi Direct to connect without sending an asynchronous
     * stopPeerDiscovery() request immediately before connect(). The framework
     * ends discovery as connection negotiation begins; stop-then-connect can
     * race and be rejected with WifiP2pManager.ERROR (0).
     */
    override suspend fun prepareForConnect() {
        discoveryGeneration.incrementAndGet()
        if (p2pListenModeActive) {
            val stopFailure = stopP2pRadioModeAndAwait()
            if (stopFailure != null) {
                AppLog.log(TAG, "could not exit stale P2P listen mode before connect: $stopFailure")
            }
        }
        if (_state.value == TransportState.FAILED ||
            _state.value == TransportState.UNAVAILABLE
        ) {
            _state.value = TransportState.IDLE
        }
        _error.value = null
        AppLog.log(
            TAG,
            "prepared Wi-Fi Direct connect without stopping active peer discovery " +
                "(state=${_state.value}, listenModeActive=$p2pListenModeActive, discoveryActive=$p2pDiscoveryActive)",
        )
    }

    /**
     * Prepare to wait for a peer. API 33+ startListening() will transition the
     * radio to listen mode itself, so don't send an asynchronous stop that
     * could overtake and cancel that request. Older releases first stop the
     * previous scan before falling back to discoverPeers() in listen().
     */
    override suspend fun prepareForListen() {
        discoveryGeneration.incrementAndGet()
        val stopFailure = stopP2pRadioModeAndAwait()
        if (stopFailure != null) {
            AppLog.log(TAG, "could not clear previous P2P mode before waiting: $stopFailure")
        }
        if (_state.value == TransportState.DISCOVERING ||
            _state.value == TransportState.FAILED ||
            _state.value == TransportState.UNAVAILABLE
        ) {
            _state.value = TransportState.IDLE
        }
        _error.value = null
        AppLog.log(TAG, "prepared Wi-Fi Direct wait role after clearing previous radio mode")
    }

    /**
     * Queries the negotiated P2P group's actual frequency when the public API
     * exposes it (Android 10+). The config requests 2.4 GHz on those releases,
     * and the live group is checked before any TCP socket or audio session.
     * Android 8/9 do not expose WifiP2pGroup.getFrequency(), so the query
     * returns null there and the legacy OS-selected group is accepted.
     */
    @SuppressLint("MissingPermission", "NewApi")
    private suspend fun requestGroupFrequencySync(timeoutMs: Long = 4_000L): Int? {
        // WifiP2pGroup.getFrequency() was added in API 29. Do not even query
        // group info for a band check on Android 8/9; invoking that getter on
        // those releases would cause a runtime linkage failure.
        if (Build.VERSION.SDK_INT < 29) return null
        val mgr = manager ?: return null
        val ch = channel ?: return null
        return try {
            withTimeout(timeoutMs) {
                val deadline = System.nanoTime() + timeoutMs * 1_000_000L
                while (System.nanoTime() < deadline) {
                    val result = CompletableDeferred<Int?>()
                    try {
                        mgr.requestGroupInfo(ch) { group ->
                            val frequency = try { group?.frequency ?: 0 } catch (_: Exception) { 0 }
                            result.complete(frequency.takeIf { it > 0 })
                        }
                    } catch (e: Exception) {
                        result.complete(null)
                    }
                    val remainingMs = ((deadline - System.nanoTime()) / 1_000_000L)
                        .coerceAtLeast(1L)
                    val frequency = try {
                        withTimeout(minOf(1_000L, remainingMs)) { result.await() }
                    } catch (_: TimeoutCancellationException) {
                        null
                    }
                    if (frequency != null) return@withTimeout frequency
                    delay(200L)
                }
                null
            }
        } catch (e: TimeoutCancellationException) {
            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Synchronously queries the current P2P connection state. Returns null
     * when the query itself fails (missing permission, dead channel…).
     */
    @SuppressLint("MissingPermission")
    private suspend fun requestConnectionInfoSync(timeoutMs: Long = 5_000L): WifiP2pInfo? {
        val mgr = manager
        val ch = channel
        if (mgr == null || ch == null) return null
        if (PermissionHelper.missingWifiDirectPermissions(context).isNotEmpty()) return null
        return try {
            withTimeout(timeoutMs) {
                val deferred = CompletableDeferred<WifiP2pInfo?>()
                try {
                    mgr.requestConnectionInfo(ch) { info ->
                        deferred.complete(info)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    deferred.complete(null)
                }
                deferred.await()
            }
        } catch (e: TimeoutCancellationException) {
            null
        } catch (e: CancellationException) {
            // Do not swallow cancellation of the caller's operation.
            throw e
        } catch (e: Exception) {
            null
        }
    }

    // --------------------------------------------------------------- socket

    /**
     * Waits for Android's P2P framework to publish a usable group-owner address.
     *
     * Some devices broadcast group formation before requestConnectionInfo()
     * contains the negotiated address. Polling is bounded and cancellable; a
     * Stop/disconnect generation change aborts immediately so stale work cannot
     * attach a socket to a later session.
     */
    @SuppressLint("MissingPermission")
    private suspend fun awaitGroupOwnerAddress(expectedGeneration: Long): WifiP2pInfo {
        val deadlineNanos = System.nanoTime() + GROUP_OWNER_ADDRESS_WAIT_MS * 1_000_000L
        var lastGroupFormed = false
        while (true) {
            if (operationGeneration.get() != expectedGeneration) {
                throw CancellationException("Wi-Fi Direct socket attempt superseded")
            }
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) {
                throw IOException(
                    "group owner address unavailable after ${GROUP_OWNER_ADDRESS_WAIT_MS}ms " +
                        "(lastGroupFormed=$lastGroupFormed)",
                )
            }
            val queryTimeoutMs = minOf(500L, (remainingNanos / 1_000_000L).coerceAtLeast(1L))
            val current = requestConnectionInfoSync(queryTimeoutMs)
            if (current != null) {
                lastGroupFormed = current.groupFormed
                val address = current.groupOwnerAddress
                if (current.groupFormed && address != null &&
                    !address.isAnyLocalAddress && !address.isLoopbackAddress
                ) {
                    return current
                }
            }
            val remainingNanosAfterQuery = deadlineNanos - System.nanoTime()
            if (remainingNanosAfterQuery <= 0L) continue
            delay(minOf(
                GROUP_OWNER_ADDRESS_RETRY_DELAY_MS,
                (remainingNanosAfterQuery / 1_000_000L).coerceAtLeast(1L),
            ))
        }
    }

    /**
     * [groupVerified] is set by callers that already proved the group
     * contains exactly the selected peer (or deliberately accepted an
     * unverifiable member list after inviting that peer). Broadcast-driven
     * calls leave it false and are verified here.
     */
    private fun onConnectionInfo(
        info: WifiP2pInfo,
        expectedGeneration: Long,
        groupVerified: Boolean = false,
    ) {
        if (expectedGeneration != operationGeneration.get()) return

        val transportState = _state.value
        val expectsConnection = listeningRequested ||
            transportState == TransportState.CONNECTING ||
            transportState == TransportState.AUTHENTICATING ||
            transportState == TransportState.CONNECTED

        if (!info.groupFormed) {
            // During negotiation Android may publish transient updates before
            // group formation. Ignore unrelated idle/scanning updates, but
            // tear down an established socket if its P2P group really vanished.
            if (!expectsConnection) {
                AppLog.log(
                    TAG,
                    "ignoring unformed P2P connection update " +
                        "(transportState=$transportState, listeningRequested=$listeningRequested)",
                )
                return
            }
            AppLog.log(TAG, "p2p group not formed yet (transportState=$transportState)")
            if (transportState == TransportState.CONNECTED) {
                // A connected socket losing its group is a real transport loss.
                scope.launch { handleGroupLost("p2p group lost", expectedGeneration) }
            } else if (transportState == TransportState.AUTHENTICATING) {
                // AUTHENTICATING means the group was observed and TCP
                // accept/connect is still being established. Some framework
                // builds emit an intermediate unformed snapshot here; don't
                // cancel the socket job on that transient update. The bounded
                // socket deadline below still fails a genuinely lost group.
                AppLog.log(
                    TAG,
                    "transient unformed P2P update during socket setup; keeping bounded socket attempt alive",
                )
            }
            return
        }

        // Do not attach to a system group unless the user explicitly selected
        // Wait for connection or an outgoing connect attempt is active.
        if (!expectsConnection) {
            AppLog.log(
                TAG,
                "ignoring unsolicited formed P2P group " +
                    "(transportState=$transportState, listeningRequested=$listeningRequested)",
            )
            return
        }
        p2pListenModeActive = false
        p2pDiscoveryActive = false
        AppLog.log(TAG, "p2p group formed (owner=${info.isGroupOwner})")
        scope.launch {
            // Dedupe duplicate group-formed broadcasts for this generation
            // while verification runs outside the mutex. A newer generation
            // may take the slot from a stale check.
            while (true) {
                val inFlight = groupCheckInFlight.get()
                if (inFlight != null && inFlight >= expectedGeneration) {
                    AppLog.log(TAG, "duplicate group-formed event ignored; verification already running")
                    return@launch
                }
                if (groupCheckInFlight.compareAndSet(inFlight, expectedGeneration)) break
            }
            try {
                if (expectedGeneration != operationGeneration.get()) return@launch
                if (framed != null) return@launch // already have a socket

                // Outgoing connect: the formed group must not provably
                // contain a different/additional device than the peer the
                // user selected. (Listening has no selected peer; identity
                // there is the session handshake's job.)
                val selectedPeer = pendingConnectPeerAddress
                if (!groupVerified && selectedPeer != null &&
                    _state.value == TransportState.CONNECTING
                ) {
                    val match = verifyGroupMatchesPeer(selectedPeer, info)
                    if (expectedGeneration != operationGeneration.get()) return@launch
                    if (match == P2pGroupMatch.MISMATCH) {
                        AppLog.log(TAG, "formed p2p group contains a different device than selected; removing it")
                        removeGroupAndAwait()
                        failConnectAttempt(
                            expectedGeneration,
                            TransportError.ConnectFailed(
                                "Wi-Fi Direct group was formed with a different device; " +
                                    "it was removed, please retry",
                            ),
                        )
                        return@launch
                    }
                }

                // Frequency verification and any group removal run outside
                // the mutex (up to ~10s combined previously blocked
                // disconnect behind this section).
                val negotiatedFrequencyMhz = requestGroupFrequencySync()
                if (expectedGeneration != operationGeneration.get()) return@launch
                if (!LongRangeRadioPolicy.acceptsWifiDirectGroupFrequency(
                        apiLevel = Build.VERSION.SDK_INT,
                        frequencyMhz = negotiatedFrequencyMhz,
                    )
                ) {
                    val cleanup = removeGroupAndAwait()
                    val reason = if (negotiatedFrequencyMhz == null) {
                        "could not verify the negotiated Wi-Fi Direct frequency; Android 10+ requires a verified 2.4 GHz group"
                    } else {
                        "Wi-Fi Direct negotiated ${negotiatedFrequencyMhz} MHz; Android 10+ permits only 2.4 GHz (2400–2500 MHz)"
                    }
                    AppLog.log(TAG, "$reason" + (cleanup?.let { "; group cleanup: $it" } ?: ""))
                    mutex.withLock {
                        if (expectedGeneration != operationGeneration.get()) return@withLock
                        listeningRequested = false
                        pendingConnectPeerAddress = null
                        p2pListenModeActive = false
                        p2pDiscoveryActive = false
                        operationGeneration.incrementAndGet()
                        _error.value = TransportError.Unsupported(reason)
                        _state.value = TransportState.FAILED
                    }
                    return@launch
                }
                if (LongRangeRadioPolicy.canEnforceWifiDirect24Ghz(Build.VERSION.SDK_INT)) {
                    AppLog.log(TAG, "Wi-Fi Direct group frequency verified: ${negotiatedFrequencyMhz} MHz (2.4 GHz)")
                } else {
                    AppLog.log(
                        TAG,
                        "legacy Android Wi-Fi Direct group accepted; the OS-selected " +
                            "operating frequency cannot be queried or forced through " +
                            "the public API before Android 10",
                    )
                }

                // Short claim: re-validate everything the verification
                // window could have invalidated, then start socket setup.
                mutex.withLock {
                    if (expectedGeneration != operationGeneration.get()) return@withLock
                    if (!listeningRequested &&
                        _state.value != TransportState.CONNECTING &&
                        _state.value != TransportState.AUTHENTICATING &&
                        _state.value != TransportState.CONNECTED
                    ) return@withLock
                    if (framed != null) return@withLock // already have a socket
                    // Connection-changed broadcasts may be duplicated while the
                    // group is forming. Do not cancel/restart an active TCP
                    // accept/connect job for the same group.
                    if (_state.value == TransportState.AUTHENTICATING &&
                        socketJob?.isActive == true
                    ) {
                        AppLog.log(TAG, "duplicate group-formed event ignored; socket setup is already running")
                        return@withLock
                    }
                    connectWatchdog?.cancel()
                    connectWatchdog = null
                    // The P2P group socket is a local-network connection: on
                    // API 37+ it is silently blocked without ACCESS_LOCAL_NETWORK.
                    val missing = PermissionHelper.missingLocalNetworkPermission(context)
                    if (missing.isNotEmpty()) {
                        AppLog.log(TAG, "p2p socket blocked: missing $missing (API 37+)")
                        _error.value = TransportError.PermissionDenied(missing)
                        _state.value = TransportState.FAILED
                        return@withLock
                    }
                    _state.value = TransportState.AUTHENTICATING
                    // The group formed from a user-selected incoming peer or
                    // outgoing connect; neither discovery nor listen is needed
                    // while this socket is being established.
                    listeningRequested = false
                    socketJob?.cancel()
                    socketJob = scope.launch {
                        try {
                            // Android can announce groupFormed=true before it has
                            // populated groupOwnerAddress. Do not fail the whole
                            // transport on that short-lived framework race: query
                            // the authoritative connection info for a bounded window.
                            val readyInfo = withTimeout(Protocol.CONNECT_TIMEOUT_MS.toLong()) {
                                awaitGroupOwnerAddress(expectedGeneration)
                            }
                            val (socket, firstFrame) = if (readyInfo.isGroupOwner) {
                                // The owner accept loop carries its own
                                // budget: evicting a stalling pending peer
                                // can take longer than the plain connect
                                // timeout, and the legitimate peer queued
                                // behind it must still get its chance.
                                acceptAsOwner(readyInfo, expectedGeneration)
                            } else {
                                withTimeout(Protocol.CONNECT_TIMEOUT_MS.toLong()) {
                                    connectAsClient(readyInfo, expectedGeneration)
                                } to null
                            }
                            AppLog.log(TAG, "p2p socket established")
                            onSocketReady(socket, expectedGeneration, firstFrame)
                        } catch (e: TimeoutCancellationException) {
                            // The bounded socket setup actually timed out. A
                            // concurrent disconnect/group-loss may already have
                            // moved the transport to IDLE, so only publish failure
                            // while this socket setup is still the active state.
                            AppLog.log(TAG, "p2p socket setup timed out")
                            mutex.withLock {
                                if (operationGeneration.get() == expectedGeneration &&
                                    _state.value == TransportState.AUTHENTICATING
                                ) {
                                    // A timed-out socket setup must not be restarted
                                    // by a duplicate group-formed broadcast.
                                    operationGeneration.incrementAndGet()
                                    listeningRequested = false
                                    pendingConnectPeerAddress = null
                                    closeSocketLocked()
                                    _error.value = TransportError.ConnectFailed(
                                        "socket setup timed out",
                                    )
                                    _state.value = TransportState.FAILED
                                }
                            }
                        } catch (e: CancellationException) {
                            // closeSocketLocked() intentionally cancels this job
                            // during disconnect/group loss. Propagate it so the
                            // cancelled operation cannot resurrect FAILED state.
                            throw e
                        } catch (e: Exception) {
                            AppLog.log(TAG, "p2p socket failed: ${e.javaClass.simpleName}: ${e.message}")
                            mutex.withLock {
                                if (operationGeneration.get() == expectedGeneration &&
                                    _state.value == TransportState.AUTHENTICATING
                                ) {
                                    // A failed socket setup ends this attempt. Ignore
                                    // delayed callbacks until the user starts a new one.
                                    operationGeneration.incrementAndGet()
                                    listeningRequested = false
                                    pendingConnectPeerAddress = null
                                    closeSocketLocked()
                                    _error.value = TransportError.ConnectFailed(
                                        "socket failed: ${e.message}",
                                    )
                                    _state.value = TransportState.FAILED
                                }
                            }
                        }
                    }
                }
            } finally {
                groupCheckInFlight.compareAndSet(expectedGeneration, null)
            }
        }
    }

    /**
     * Bind the owner listener and accept the first peer that proves itself
     * to the pending-peer gate, returning its socket and the HELLO preamble
     * frame the gate already read (replayed to the session by the reader).
     * Stalling/garbage peers are evicted and the listener keeps accepting
     * within the [AcceptLoopBudget]; repeat offenders earn a cooldown.
     */
    private suspend fun acceptAsOwner(
        info: WifiP2pInfo,
        expectedGeneration: Long,
    ): Pair<Socket, ByteArray> {
        // Bind only to the P2P group-owner interface. Never bind to 0.0.0.0:
        // the fixed listener must not be exposed on unrelated LAN/VPN interfaces.
        val groupAddress = info.groupOwnerAddress
            ?: throw IOException("group owner address unavailable")
        val bindDeadlineNanos =
            System.nanoTime() + OWNER_BIND_RETRY_WINDOW_MS * 1_000_000L
        var server: ServerSocket? = null

        // A just-closed accepted TCP connection can temporarily leave the fixed
        // local port unavailable (EADDRINUSE/TIME_WAIT on some Android kernels).
        // Reuse is limited to the P2P interface above; authentication is still
        // enforced by the HamSeda handshake. Retry only briefly, never forever.
        while (server == null) {
            if (operationGeneration.get() != expectedGeneration) {
                throw IOException("stale Wi-Fi Direct owner socket attempt")
            }
            val candidate = ServerSocket()
            try {
                candidate.reuseAddress = true
                candidate.soTimeout = Protocol.CONNECT_TIMEOUT_MS
                // Publish before bind so disconnect() can close even a socket
                // whose setup races with teardown. Recheck generation afterwards
                // to avoid leaving an orphan listener when Stop wins the race.
                serverSocket = candidate
                if (operationGeneration.get() != expectedGeneration) {
                    throw IOException("stale Wi-Fi Direct owner socket attempt")
                }
                candidate.bind(InetSocketAddress(groupAddress, Protocol.WIFI_DIRECT_PORT))
                server = candidate
            } catch (e: BindException) {
                try { candidate.close() } catch (_: IOException) {}
                if (serverSocket === candidate) serverSocket = null
                val remainingNanos = bindDeadlineNanos - System.nanoTime()
                if (remainingNanos <= 0L) {
                    throw IOException(
                        "could not bind P2P listener ${groupAddress.hostAddress}:" +
                            "${Protocol.WIFI_DIRECT_PORT} after ${OWNER_BIND_RETRY_WINDOW_MS}ms; " +
                            "lastError=${e.message}",
                        e,
                    )
                }
                AppLog.log(
                    TAG,
                    "P2P listener port is temporarily unavailable; retrying bind " +
                        "(attemptWindowMs=${OWNER_BIND_RETRY_WINDOW_MS}, cause=EADDRINUSE)",
                )
                val sleepMs = minOf(
                    OWNER_BIND_RETRY_DELAY_MS,
                    (remainingNanos / 1_000_000L).coerceAtLeast(1L),
                )
                // Cancellable delay instead of Thread.sleep: this runs on
                // Dispatchers.IO inside a coroutine; blocking the thread
                // would pin it for the whole retry window.
                delay(sleepMs)
            } catch (e: Exception) {
                try { candidate.close() } catch (_: IOException) {}
                if (serverSocket === candidate) serverSocket = null
                throw e
            }
        }

        val listener = server ?: throw IOException("P2P listener was not created")
        Log.i(TAG, "group owner: accepting on P2P interface (port ${Protocol.WIFI_DIRECT_PORT})")
        // Nobody connecting at all still fails at the plain connect
        // timeout; each evicted pending peer extends the wait so the
        // legitimate peer queued behind it gets a bounded chance, capped
        // so connect/stall churn cannot hold AUTHENTICATING forever.
        val budget = AcceptLoopBudget(
            startMs = SystemClock.elapsedRealtime(),
            initialWaitMs = Protocol.CONNECT_TIMEOUT_MS.toLong(),
            extensionMs = Protocol.CONNECT_TIMEOUT_MS.toLong(),
            maxTotalMs = OWNER_ACCEPT_MAX_TOTAL_MS,
        )
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                if (operationGeneration.get() != expectedGeneration) {
                    throw IOException("stale Wi-Fi Direct owner socket attempt")
                }
                val remainingMs = budget.remainingMs(SystemClock.elapsedRealtime())
                if (remainingMs <= 0L) {
                    throw SocketTimeoutException(
                        "no HamSeda peer completed owner accept within the accept budget",
                    )
                }
                // Slice the blocking accept so the budget/generation are
                // re-checked even when nobody connects.
                listener.soTimeout = minOf(remainingMs, OWNER_ACCEPT_SLICE_MS)
                    .coerceAtLeast(1L)
                    .toInt()
                val accepted = try {
                    listener.accept()
                } catch (e: SocketTimeoutException) {
                    continue
                }
                // The blocking accept() is not cancellable: it can return a
                // socket after this job was cancelled (disconnect/group
                // loss). Never hand such a socket to onSocketReady — close
                // it before ownership moves and let the cancellation
                // propagate, otherwise the peer sees a half-open,
                // unauthenticated connection.
                try {
                    currentCoroutineContext().ensureActive()
                } catch (e: CancellationException) {
                    try { accepted.close() } catch (_: IOException) {}
                    throw e
                }
                if (operationGeneration.get() != expectedGeneration) {
                    try { accepted.close() } catch (_: IOException) {}
                    throw IOException("stale Wi-Fi Direct owner socket attempt")
                }
                val address = accepted.inetAddress?.hostAddress ?: UNKNOWN_PENDING_PEER
                when (val claim = pendingPeerGate.tryClaim(
                    address,
                    SystemClock.elapsedRealtime(),
                )) {
                    is PendingPeerGate.Claim.Accepted -> {
                        Log.i(TAG, "group owner: peer socket accepted; awaiting HELLO preamble")
                        pendingOwnerSocket = accepted
                        // Stop may have landed between accept() and the
                        // assignment above, before it could close this
                        // socket; do not sit in the gate read.
                        if (operationGeneration.get() != expectedGeneration) {
                            if (pendingOwnerSocket === accepted) pendingOwnerSocket = null
                            try { accepted.close() } catch (_: IOException) {}
                            pendingPeerGate.release(
                                address,
                                SystemClock.elapsedRealtime(),
                                countAsStall = false,
                            )
                            throw IOException("stale Wi-Fi Direct owner socket attempt")
                        }
                        val hello = try {
                            awaitHelloPreamble(accepted, claim.deadlineMs)
                        } finally {
                            if (pendingOwnerSocket === accepted) pendingOwnerSocket = null
                        }
                        if (hello == null) {
                            try { accepted.close() } catch (_: IOException) {}
                            // A user Stop supersedes the gate: it bumps
                            // the generation before closing the pending
                            // socket, and must not count as a peer stall.
                            val stillCurrent =
                                operationGeneration.get() == expectedGeneration
                            pendingPeerGate.release(
                                address,
                                SystemClock.elapsedRealtime(),
                                countAsStall = stillCurrent,
                            )
                            if (!stillCurrent) {
                                throw IOException("stale Wi-Fi Direct owner socket attempt")
                            }
                            budget.onEviction(SystemClock.elapsedRealtime())
                            AppLog.log(
                                TAG,
                                "evicted unauthenticated owner-TCP peer without a HELLO " +
                                    "preamble; listener stays up",
                            )
                            continue
                        }
                        // Session setup proven: the pending deadline and
                        // stall accounting no longer apply to this peer.
                        pendingPeerGate.clear()
                        Log.i(TAG, "group owner: peer proved HELLO preamble; listener closed")
                        return accepted to hello
                    }
                    PendingPeerGate.Claim.RejectedOccupied -> {
                        // The serial loop holds the slot itself, so this is
                        // defensive only; never queue a second pending peer.
                        AppLog.log(TAG, "rejecting owner-TCP peer while the pending slot is held")
                        try { accepted.close() } catch (_: IOException) {}
                    }
                    PendingPeerGate.Claim.RejectedCooldown -> {
                        AppLog.log(TAG, "rejecting owner-TCP peer in stall cooldown")
                        try { accepted.close() } catch (_: IOException) {}
                    }
                }
            }
        } finally {
            // Only the accepted socket is used for the session. Close the
            // listening endpoint once a peer is installed or on failure;
            // it stayed open across gate evictions above.
            try { listener.close() } catch (_: IOException) {}
            if (serverSocket === listener) serverSocket = null
        }
    }

    /**
     * Read the pending owner peer's first frame, bounded by [deadlineMs]:
     * a timer closes the socket at the deadline to unblock the read (the
     * framed reader's own SO_TIMEOUT only resumes partial reads, it never
     * gives up). Returns the frame only when it is a HELLO preamble; null
     * on timeout, disconnect, framing error, or a non-HELLO first frame.
     * Exactly one of the timer and a valid HELLO wins, so a HELLO read in
     * the same instant the deadline expires is never installed on a
     * closed socket.
     */
    private fun awaitHelloPreamble(socket: Socket, deadlineMs: Long): ByteArray? {
        val settled = AtomicBoolean(false)
        val timer = scope.launch {
            delay((deadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(1L))
            if (settled.compareAndSet(false, true)) {
                AppLog.log(TAG, "pending owner-TCP peer sent no HELLO in time; evicting it")
                try { socket.close() } catch (_: IOException) {}
            }
        }
        try {
            // No onClosed callback: evicting a pending peer must not look
            // like a session loss. The installed socket gets its own
            // FramedSocket (with the callback) in onSocketReady.
            val pending = FramedSocket.fromTcpSocket(socket)
            return when (val result = pending.readFrame()) {
                is FramedSocket.ReadResult.Frame ->
                    if (isHelloPreambleFrame(result.frame) &&
                        settled.compareAndSet(false, true)
                    ) {
                        result.frame
                    } else {
                        discardStaleFrame(result.frame)
                        AppLog.log(TAG, "pending owner-TCP peer's first frame was not a HELLO preamble")
                        null
                    }
                is FramedSocket.ReadResult.Closed -> null
                is FramedSocket.ReadResult.Error -> null
            }
        } catch (e: FrameException) {
            AppLog.log(TAG, "pending owner-TCP peer sent a malformed first frame: ${e.message}")
            return null
        } catch (e: Exception) {
            AppLog.log(
                TAG,
                "pending owner-TCP peer first-frame read failed: ${e.javaClass.simpleName}",
            )
            return null
        } finally {
            timer.cancel()
        }
    }

    private suspend fun connectAsClient(info: WifiP2pInfo, expectedGeneration: Long): Socket {
        val host = info.groupOwnerAddress?.hostAddress
            ?: throw IOException("group owner address unavailable")
        Log.i(TAG, "client: connecting to Wi-Fi Direct group owner")

        // Both phones receive the group-formed callback independently. The
        // client can reach this point a moment before the owner has bound its
        // ServerSocket; a single TCP attempt then fails immediately with
        // ECONNREFUSED even though Wi-Fi Direct itself succeeded. Retry
        // short connection attempts until the same bounded connection deadline.
        val deadlineNanos =
            System.nanoTime() + Protocol.CONNECT_TIMEOUT_MS.toLong() * 1_000_000L
        var lastFailure: IOException? = null
        var loggedNotReady = false
        while (true) {
            if (operationGeneration.get() != expectedGeneration) {
                throw IOException("stale Wi-Fi Direct client attempt")
            }
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) break
            val timeoutMs = (remainingNanos / 1_000_000L)
                .coerceAtLeast(1L)
                .coerceAtMost(1_000L)
                .toInt()
            val client = Socket()
            inFlightClientSocket = client
            if (operationGeneration.get() != expectedGeneration) {
                try { client.close() } catch (_: IOException) {}
                if (inFlightClientSocket === client) inFlightClientSocket = null
                throw IOException("stale Wi-Fi Direct client attempt")
            }
            try {
                client.connect(
                    InetSocketAddress(host, Protocol.WIFI_DIRECT_PORT),
                    timeoutMs,
                )
                client.tcpNoDelay = true
                if (operationGeneration.get() != expectedGeneration) {
                    throw IOException("stale Wi-Fi Direct client attempt")
                }
                // Keep this reference until onSocketReady transfers ownership;
                // disconnect() may race in the small hand-off window.
                Log.i(TAG, "client: connected to Wi-Fi Direct group owner")
                return client
            } catch (e: IOException) {
                lastFailure = e
                try { client.close() } catch (_: IOException) {}
                if (inFlightClientSocket === client) inFlightClientSocket = null
                if (operationGeneration.get() != expectedGeneration) {
                    throw IOException("stale Wi-Fi Direct client attempt", e)
                }
                if (!loggedNotReady) {
                    AppLog.log(TAG, "group owner socket not ready yet; retrying (${e.javaClass.simpleName})")
                    loggedNotReady = true
                }
                if (deadlineNanos - System.nanoTime() <= 0L) break
                // Cancellable delay: this is called from a coroutine
                // (see the withTimeout at the call site).
                delay(200L)
            }
        }
        throw IOException(
            "could not connect to group owner $host:${Protocol.WIFI_DIRECT_PORT} " +
                "within ${Protocol.CONNECT_TIMEOUT_MS}ms; lastError=${lastFailure?.message}",
            lastFailure,
        )
    }

    private suspend fun onSocketReady(
        socket: Socket,
        expectedGeneration: Long,
        // HELLO preamble already read by the pending-peer gate (owner
        // accept path only); replayed to the session before reader frames.
        firstFrame: ByteArray? = null,
    ) {
        mutex.withLock {
            if (operationGeneration.get() != expectedGeneration ||
                _state.value != TransportState.AUTHENTICATING
            ) {
                try { socket.close() } catch (_: IOException) {}
                if (inFlightClientSocket === socket) inFlightClientSocket = null
                AppLog.log(TAG, "discarding stale Wi-Fi Direct socket after stop/disconnect")
                firstFrame?.let(::discardStaleFrame)
                return@withLock
            }
            // Keep the client socket cancellable until ownership has safely
            // transferred into FramedSocket under the transport mutex.
            if (inFlightClientSocket === socket) inFlightClientSocket = null
            framed?.close()
            // Capture the new instance for the close callback so the
            // teardown can require socket identity, like every other
            // handleGroupLost call site.
            var newFramed: FramedSocket? = null
            newFramed = FramedSocket.fromTcpSocket(socket) {
                scope.launch {
                    handleGroupLost(
                        expectedGeneration = expectedGeneration,
                        expectedSocket = newFramed,
                    )
                }
            }
            framed = newFramed
            pendingConnectPeerAddress = null
            connectedSocket = socket
            _state.value = TransportState.CONNECTED
            _error.value = null
            acquireWifiLock()
            startReaderForCurrentSocket(expectedGeneration, firstFrame)
        }
    }

    // Reader-loop hooks (shared loop lives in AbstractFramedStreamTransport).
    // The generation is bound per-reader in the reader coroutine's closure
    // (see AbstractFramedStreamTransport.startReader) — never in a shared
    // mutable field — so a stale reader can never publish into, or tear
    // down, a newer session.

    // NOTE: the old name "startReaderLocked" was misleading — this takes no
    // lock itself; the caller (onSocketReady) holds the transport mutex.
    private fun startReaderForCurrentSocket(
        expectedGeneration: Long,
        firstFrame: ByteArray? = null,
    ) {
        val f = framed ?: return
        startReader(
            f,
            expectedGeneration,
            Protocol.TRANSPORT_IDLE_TIMEOUT_MS,
            firstFrame = firstFrame,
        )
    }

    override fun isReaderActive(source: FramedSocket, generation: Long): Boolean =
        operationGeneration.get() == generation &&
            (_state.value == TransportState.CONNECTED ||
                _state.value == TransportState.AUTHENTICATING)

    override suspend fun onFrame(
        source: FramedSocket,
        generation: Long,
        frame: ByteArray,
    ): Boolean {
        // A read can complete just as Stop/reconnect invalidates this
        // generation. Never publish a frame from the old socket into a newly
        // authenticated session.
        if (!isCurrentIncomingFrame(
                expectedGeneration = generation,
                currentGeneration = operationGeneration.get(),
                expectedSocket = source,
                currentSocket = framed,
                state = _state.value,
            )
        ) {
            discardStaleFrame(frame)
            AppLog.log(TAG, "discarding frame from stale Wi-Fi Direct socket generation")
            return false
        }
        _incomingFrames.emit(frame)
        return true
    }

    override suspend fun onClosed(source: FramedSocket, generation: Long) {
        handleGroupLost(expectedGeneration = generation, expectedSocket = source)
    }

    override suspend fun onReadError(
        reason: String,
        source: FramedSocket,
        generation: Long,
    ) {
        handleGroupLost(reason, generation, expectedSocket = source)
    }

    override fun isIgnorableReadError(cause: java.io.IOException): Boolean =
        cause is SocketTimeoutException // idle read timeout

    private suspend fun handleGroupLost(
        reason: String = "connection lost",
        expectedGeneration: Long? = null,
        // When the loss is reported for a specific socket, require it to
        // still be the live one: a defensive self-close without a generation
        // bump must never tear down a newer connection (mirrors BT's
        // `framed !== source` guard in handleLost).
        expectedSocket: FramedSocket? = null,
    ) {
        mutex.withLock {
            if (expectedGeneration != null &&
                expectedGeneration != operationGeneration.get()
            ) return@withLock
            if (expectedSocket != null && framed !== expectedSocket) return@withLock
            val previousState = _state.value
            AppLog.log(
                TAG,
                "p2p transport cleanup: reason=$reason, previousState=$previousState, " +
                    "expectedGeneration=$expectedGeneration",
            )
            if (previousState == TransportState.CONNECTED ||
                previousState == TransportState.AUTHENTICATING
            ) {
                _error.value = TransportError.ConnectionLost(reason)
            }
            // A lost/failed group ends the active listen/connect attempt. Bump
            // the generation and clear the listen intent before releasing the
            // lock so delayed framework callbacks cannot resurrect an old
            // socket after SessionManager has started teardown.
            operationGeneration.incrementAndGet()
            listeningRequested = false
            pendingConnectPeerAddress = null
            closeSocketLocked()
            releaseWifiLock()
            _state.value = TransportState.IDLE
        }
    }

    private fun closeSocketLocked() {
        cancelReader()
        socketJob?.cancel(); socketJob = null
        connectWatchdog?.cancel(); connectWatchdog = null
        framed?.close(); framed = null
        connectedSocket = null
        try { inFlightClientSocket?.close() } catch (_: IOException) {}
        inFlightClientSocket = null
        // Unblock a pending owner peer still inside its HELLO-preamble
        // read, and free its gate slot without penalty (teardown is not
        // a peer stall; the cooldown history itself is preserved).
        try { pendingOwnerSocket?.close() } catch (_: IOException) {}
        pendingOwnerSocket = null
        pendingPeerGate.clear()
        try { serverSocket?.close() } catch (_: IOException) {}
        serverSocket = null
    }

    // ------------------------------------------------------------------ io

    override suspend fun sendFrame(frameBytes: ByteArray) {
        sendFrames(listOf(frameBytes))
    }

    /**
     * TCP is a blocking byte stream just like RFCOMM. Batch complete frames
     * into one write and actively close the exact socket if the writer stalls;
     * coroutine cancellation alone cannot interrupt SocketOutputStream.write.
     */
    override suspend fun sendFrames(frames: List<ByteArray>) {
        if (frames.isEmpty()) return
        val (current, generation) = mutex.withLock { framed to operationGeneration.get() }
        val source = current ?: throw IOException("not connected")
        val writeFinished = AtomicBoolean(false)
        val watchdog = scope.launch {
            delay(TCP_WRITE_STALL_TIMEOUT_MS)
            if (writeFinished.compareAndSet(false, true) &&
                operationGeneration.get() == generation &&
                framed === source
            ) {
                val reason = "Wi-Fi Direct TCP send stalled (>${TCP_WRITE_STALL_TIMEOUT_MS} ms)"
                AppLog.log(TAG, "$reason; closing the matching P2P socket")
                scope.launch {
                    handleGroupLost(reason, generation, expectedSocket = source)
                }
            }
        }

        try {
            // TCP output is a blocking platform call. Keep it off the CPU
            // dispatcher and let the bounded sender queue absorb short pauses.
            withContext(Dispatchers.IO) {
                source.writeFrames(frames)
            }
            // If the watchdog won concurrently with the return from write(),
            // the link is already scheduled for teardown and must not be used.
            if (!writeFinished.compareAndSet(false, true)) {
                throw IOException("Wi-Fi Direct send exceeded its stall deadline")
            }
        } catch (cancelled: CancellationException) {
            if (writeFinished.compareAndSet(false, true)) {
                scope.launch {
                    handleGroupLost("Wi-Fi Direct TCP send cancelled", generation, expectedSocket = source)
                }
            }
            throw cancelled
        } catch (error: IOException) {
            scope.launch {
                handleGroupLost(error.message ?: "write error", generation, expectedSocket = source)
            }
            throw error
        } finally {
            watchdog.cancel()
        }
    }

    override suspend fun disconnect() {
        // Invalidate first, before waiting for the mutex. The mutex is now
        // only held for short claim/teardown sections (long framework
        // operations run outside it), so local teardown below is prompt
        // even mid-connect/listen-setup, and callbacks from the old attempt
        // cannot publish CONNECTED after user Stop.
        val disconnectGeneration = operationGeneration.incrementAndGet()
        discoveryGeneration.incrementAndGet()
        listeningRequested = false
        pendingConnectPeerAddress = null
        // Close the blocking client connect() immediately instead of waiting
        // for its per-attempt timeout.
        try { inFlightClientSocket?.close() } catch (_: IOException) {}
        mutex.withLock {
            closeSocketLocked()
            releaseWifiLock()
            _state.value = TransportState.IDLE
            // Preserve terminal errors for the screen after SessionManager
            // tears down a failed connection. stopDiscovery clears them next time.
            _peers.value = emptyList()
        }
        // Radio cleanup (cancel invitation, stop listen/discovery mode,
        // remove group) can take ~10s of framework callbacks; it runs
        // asynchronously so disconnect()/reconnect are not blocked behind
        // it. Each destructive step re-checks the generation: if the user
        // already started a new attempt, cleanup is skipped entirely and
        // the new attempt's existing-group verification deals with any
        // lingering group — cleanup must never remove a new attempt's group
        // or cancel its invitation.
        radioCleanupJob?.cancel()
        radioCleanupJob = scope.launch {
            if (operationGeneration.get() != disconnectGeneration) return@launch
            try {
                manager?.cancelConnect(channel, null)
            } catch (_: Exception) {}
            if (operationGeneration.get() != disconnectGeneration) return@launch
            val stopFailure = stopP2pRadioModeAndAwait()
            if (stopFailure != null) {
                AppLog.log(TAG, "P2P mode cleanup during disconnect returned: $stopFailure")
            }
            if (operationGeneration.get() != disconnectGeneration) return@launch
            val removeFailure = removeGroupAndAwait()
            if (removeFailure != null) {
                AppLog.log(TAG, "P2P group removal during disconnect: $removeFailure")
            }
        }
    }

    /**
     * Re-listen reset: disconnect, then wait (bounded) for the async radio
     * cleanup — cancelConnect, stop listen/discovery mode, removeGroup —
     * to finish before the session layer listens again. Without the join,
     * the fresh listen() could pick up the stale group still held by the
     * unauthenticated peer that just burned the attempt. On timeout we
     * proceed anyway: listen()'s existing-group verification is the
     * backstop, and blocking forever would burn the listen intent worse.
     */
    override suspend fun resetForRelisten() {
        disconnect()
        val cleanup = radioCleanupJob ?: return
        val finished = withTimeoutOrNull(RELISTEN_CLEANUP_TIMEOUT_MS) {
            cleanup.join()
            true
        }
        if (finished == null) {
            AppLog.log(
                TAG,
                "re-listen radio cleanup still running after " +
                    "${RELISTEN_CLEANUP_TIMEOUT_MS}ms; proceeding to re-listen",
            )
        }
    }

    override fun noteUnauthenticatedPeerFailure() {
        // The peer passed the HELLO-preamble gate but failed session
        // authentication: feed the gate's stall/cooldown accounting so
        // repeat garbage earns a cooldown on the next owner accept.
        val address = connectedSocket?.inetAddress?.hostAddress ?: return
        pendingPeerGate.recordStallFor(address, SystemClock.elapsedRealtime())
        AppLog.log(TAG, "recorded unauthenticated peer failure toward gate cooldown")
    }

    override fun close() {
        scope.launch {
            disconnect()
            // close() is permanent teardown: wait for the async radio
            // cleanup disconnect() launched before cancelling the scope.
            radioCleanupJob?.join()
            unregisterReceiver()
            scope.cancel()
        }
    }

    // ------------------------------------------------------------- receiver

    private val receiver = object : BroadcastReceiver() {
        // requestPeers/requestConnectionInfo need NEARBY_WIFI_DEVICES; the
        // helper check below is real but lint cannot trace it through the
        // helper, so this is suppressed rather than duplicated.
        @SuppressLint("MissingPermission")
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    // The receiver must be EXPORTED to hear broadcasts from
                    // the privileged Wi-Fi module. Treat broadcast extras as
                    // untrusted: on API 29+, query the framework's current
                    // state instead of accepting a caller-supplied boolean.
                    if (Build.VERSION.SDK_INT >= 29) {
                        val mgr = manager
                        val ch = channel
                        if (mgr != null && ch != null) {
                            try {
                                mgr.requestP2pState(ch) { state ->
                                    val enabled = state == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                                    p2pEnabled = enabled
                                    if (!enabled) {
                                        p2pDiscoveryActive = false
                                        p2pListenModeActive = false
                                        val previousState = _state.value
                                        val wasListening = listeningRequested
                                        if (previousState != TransportState.IDLE || wasListening) {
                                            scope.launch {
                                                handleGroupLost("wi-fi direct disabled")
                                                if (previousState == TransportState.DISCOVERING ||
                                                    previousState == TransportState.CONNECTING ||
                                                    wasListening
                                                ) {
                                                    _error.value = TransportError.RadioDisabled(TransportType.WIFI_DIRECT)
                                                    if (previousState == TransportState.CONNECTING || wasListening) {
                                                        _state.value = TransportState.FAILED
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            } catch (e: SecurityException) {
                                AppLog.log(TAG, "P2P state query denied: ${e.message}")
                            } catch (e: IllegalStateException) {
                                AppLog.log(TAG, "P2P state query ignored: channel is not ready (${e.message})")
                            }
                        }
                    } else {
                        p2pEnabled = intent.getIntExtra(
                            WifiP2pManager.EXTRA_WIFI_STATE, -1,
                        ) == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                        if (!p2pEnabled) {
                            p2pDiscoveryActive = false
                            p2pListenModeActive = false
                            val previousState = _state.value
                            val wasListening = listeningRequested
                            if (previousState != TransportState.IDLE || wasListening) {
                                scope.launch {
                                    handleGroupLost("wi-fi direct disabled")
                                    if (previousState == TransportState.DISCOVERING ||
                                        previousState == TransportState.CONNECTING ||
                                        wasListening
                                    ) {
                                        _error.value = TransportError.RadioDisabled(TransportType.WIFI_DIRECT)
                                        if (previousState == TransportState.CONNECTING || wasListening) {
                                            _state.value = TransportState.FAILED
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    AppLog.log(TAG, "p2p peers-changed broadcast received")
                    requestCurrentPeers(discoveryGeneration.get(), "peers-changed-broadcast")
                }
                WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiP2pManager.EXTRA_DISCOVERY_STATE, -1)
                    p2pDiscoveryActive = state == WifiP2pManager.WIFI_P2P_DISCOVERY_STARTED
                    val stateLabel = when (state) {
                        WifiP2pManager.WIFI_P2P_DISCOVERY_STARTED -> "started"
                        WifiP2pManager.WIFI_P2P_DISCOVERY_STOPPED -> "stopped"
                        else -> "unknown"
                    }
                    AppLog.log(TAG, "p2p discovery state changed: $stateLabel (state=$state)")
                }
                WifiP2pManager.ACTION_WIFI_P2P_LISTEN_STATE_CHANGED -> {
                    val state = intent.getIntExtra(WifiP2pManager.EXTRA_LISTEN_STATE, -1)
                    p2pListenModeActive = state == WifiP2pManager.WIFI_P2P_LISTEN_STARTED
                    AppLog.log(
                        TAG,
                        "p2p listen state changed: ${if (p2pListenModeActive) "started" else "stopped/unknown"} (state=$state)",
                    )
                }
                WifiP2pManager.ACTION_WIFI_P2P_REQUEST_RESPONSE_CHANGED -> {
                    // This is an enum, not a Boolean. In particular, Android
                    // can defer the decision to the system UI for legacy WPS
                    // or P2P R2 PIN/password bootstrapping. Do not report those
                    // valid hand-off states as a rejection.
                    val response = intent.getIntExtra(
                        WifiP2pManager.EXTRA_REQUEST_RESPONSE,
                        WifiP2pManager.CONNECTION_REQUEST_REJECT,
                    )
                    val responseLabel = when (response) {
                        WifiP2pManager.CONNECTION_REQUEST_ACCEPT -> "accepted"
                        WifiP2pManager.CONNECTION_REQUEST_REJECT -> "rejected"
                        WifiP2pManager.CONNECTION_REQUEST_DEFER_TO_SERVICE ->
                            "deferred-to-system-ui"
                        WifiP2pManager.CONNECTION_REQUEST_DEFER_SHOW_PIN_TO_SERVICE ->
                            "system-ui-pairing-pin"
                        WifiP2pManager.CONNECTION_REQUEST_DEFER_SHOW_PASSWORD_TO_SERVICE ->
                            "system-ui-pairing-password"
                        else -> "unknown"
                    }
                    AppLog.log(
                        TAG,
                        "p2p connection-request response: $responseLabel (code=$response)",
                    )
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    if (PermissionHelper.missingWifiDirectPermissions(ctx).isNotEmpty()) return

                    // Do not trust WifiP2pInfo/NetworkInfo extras from an
                    // exported broadcast receiver. They can be absent on some
                    // OEM builds, and an app could spoof an extra to make us
                    // open a socket to an arbitrary address. Ask WifiP2pManager
                    // for the authoritative connection state instead.
                    val mgr = manager
                    val ch = channel
                    if (mgr == null || ch == null) {
                        AppLog.log(TAG, "connection update ignored: P2P channel unavailable")
                        return
                    }
                    try {
                        val expectedGeneration = operationGeneration.get()
                        mgr.requestConnectionInfo(ch) { info: WifiP2pInfo ->
                            onConnectionInfo(info, expectedGeneration)
                        }
                    } catch (e: SecurityException) {
                        AppLog.log(TAG, "connection info query denied: ${e.message}")
                    } catch (e: IllegalStateException) {
                        AppLog.log(TAG, "connection info query ignored: channel is not ready (${e.message})")
                    }
                }
            }
        }
    }

    /**
     * Query the current Wi-Fi P2P state on API 29+, instead of relying only on
     * a state-changed broadcast that may have been sent before receiver setup.
     * Returns null if the framework does not answer; the last known state is
     * preserved in that case.
     */
    private suspend fun refreshP2pEnabledState(): Boolean? {
        if (Build.VERSION.SDK_INT < 29) return p2pEnabled
        val mgr = manager ?: return null
        val ch = channel ?: return null
        val state = CompletableDeferred<Int>()
        return try {
            mgr.requestP2pState(ch) { value ->
                if (!state.isCompleted) state.complete(value)
            }
            val reportedState = withTimeout(1_500L) { state.await() }
            (reportedState == WifiP2pManager.WIFI_P2P_STATE_ENABLED).also {
                p2pEnabled = it
                AppLog.log(TAG, "p2p framework state refreshed: enabled=$it")
            }
        } catch (e: TimeoutCancellationException) {
            AppLog.log(TAG, "p2p state refresh timed out; keeping last state=$p2pEnabled")
            null
        } catch (e: SecurityException) {
            AppLog.log(TAG, "p2p state refresh denied: ${e.message}")
            null
        } catch (e: IllegalStateException) {
            AppLog.log(TAG, "p2p state refresh rejected: ${e.message}")
            null
        }
    }

    /**
     * Android documents that discoverPeers(), requestPeers(), and service
     * discovery require system Location Mode to be enabled. This is a device
     * switch, distinct from the app's runtime location/nearby-device grants.
     */
    private fun isSystemLocationEnabled(): Boolean? {
        val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return null
        return try {
            if (Build.VERSION.SDK_INT >= 28) {
                locationManager.isLocationEnabled
            } else {
                @Suppress("DEPRECATION")
                (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
            }
        } catch (e: Exception) {
            AppLog.log(TAG, "could not read system Location switch: ${e.javaClass.simpleName}")
            null
        }
    }

    /**
     * Fetch a peer snapshot both when discovery starts and after framework
     * updates. This is not a substitute for PEERS_CHANGED events; it avoids
     * relying on a single OEM-specific broadcast timing for cached peers.
     */
    @SuppressLint("MissingPermission")
    private fun requestCurrentPeers(expectedDiscovery: Long, source: String) {
        if (expectedDiscovery != discoveryGeneration.get()) return
        val missing = PermissionHelper.missingWifiDirectPermissions(context)
        if (missing.isNotEmpty()) {
            AppLog.log(TAG, "p2p requestPeers skipped: missing permissions=${missing.joinToString()}")
            return
        }
        val mgr = manager
        val ch = channel
        if (mgr == null || ch == null) {
            AppLog.log(TAG, "p2p requestPeers skipped: manager/channel unavailable")
            return
        }
        val snapshotRequest = peerSnapshotGeneration.incrementAndGet()
        try {
            mgr.requestPeers(ch) { list: WifiP2pDeviceList ->
                // Drop late responses from an earlier query: otherwise an
                // empty initial snapshot could overwrite a newer populated
                // peer list returned after the PEERS_CHANGED broadcast.
                if (
                    expectedDiscovery != discoveryGeneration.get() ||
                    snapshotRequest != peerSnapshotGeneration.get()
                ) return@requestPeers
                val mapped = list.deviceList.map { device: WifiP2pDevice ->
                    PeerDevice(
                        id = device.deviceAddress,
                        displayName = device.deviceName.ifBlank { device.deviceAddress },
                        transport = TransportType.WIFI_DIRECT,
                    )
                }
                _peers.value = mapped
                AppLog.log(
                    TAG,
                    "p2p peer snapshot source=$source visiblePeers=${mapped.size}",
                )
            }
        } catch (e: SecurityException) {
            AppLog.log(TAG, "p2p requestPeers denied by Android: ${e.message}")
        } catch (e: IllegalStateException) {
            AppLog.log(TAG, "p2p requestPeers rejected by framework: ${e.message}")
        }
    }

    /**
     * Registers the P2P receiver eagerly and seeds [p2pEnabled] from the
     * sticky state broadcast. The state broadcast only arrives *after* a
     * receiver is registered, but availability() is called as soon as the
     * Discovery screen opens — without this, the UI wrongly reports
     * "Wi-Fi Direct is off" on a fresh launch even when the radio is on.
     */
    private fun ensureReceiver() {
        registerReceiver()
        if (!p2pEnabled) {
            try {
                val sticky = context.registerReceiver(
                    null,
                    IntentFilter(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION),
                )
                if (sticky != null) {
                    p2pEnabled = sticky.getIntExtra(
                        WifiP2pManager.EXTRA_WIFI_STATE, -1,
                    ) == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                }
            } catch (_: Exception) {
                // Best effort: future state changes arrive via the receiver.
            }
        }
    }

    // The filter includes API 33+/34 Wi-Fi-module broadcasts only on the
    // SDK levels where they exist. We use RECEIVER_EXPORTED on API 33+ because
    // the privileged Wi-Fi module sends these events, and the legacy overload
    // only on API <33 where those newer actions cannot be added at runtime.
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerReceiver() = synchronized(receiverLock) {
        if (receiverRegistered) return@synchronized
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION)
            if (Build.VERSION.SDK_INT >= 33) {
                addAction(WifiP2pManager.ACTION_WIFI_P2P_REQUEST_RESPONSE_CHANGED)
            }
            if (Build.VERSION.SDK_INT >= 34) {
                addAction(WifiP2pManager.ACTION_WIFI_P2P_LISTEN_STATE_CHANGED)
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                // Wi-Fi P2P broadcasts may be sent by the privileged Wi-Fi
                // module UID, not android's system UID. NOT_EXPORTED can
                // silently block them. The receiver only subscribes to
                // platform Wi-Fi P2P actions; socket peers still must pass the
                // authenticated HamSeda handshake.
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
            receiverRegistered = true
            AppLog.log(TAG, "Wi-Fi P2P system receiver registered")
        } catch (e: Exception) {
            Log.w(TAG, "receiver register failed", e)
        }
    }

    private fun unregisterReceiver() = synchronized(receiverLock) {
        if (!receiverRegistered) return@synchronized
        try {
            context.unregisterReceiver(receiver)
        } catch (_: IllegalArgumentException) {}
        receiverRegistered = false
    }

    private fun reasonName(reason: Int): String = when {
        reason == WifiP2pManager.P2P_UNSUPPORTED -> "p2p unsupported"
        reason == WifiP2pManager.BUSY -> "framework busy"
        reason == WifiP2pManager.ERROR -> "framework internal error"
        Build.VERSION.SDK_INT >= 36 && reason == WifiP2pManager.NO_PERMISSION ->
            "framework permission denied"
        else -> "unknown framework result"
    }

    companion object {
        private const val TAG = "HamSedaWifiDirect"
        private const val OWNER_BIND_RETRY_WINDOW_MS = 2_500L
        private const val OWNER_BIND_RETRY_DELAY_MS = 200L
        private const val GROUP_OWNER_ADDRESS_WAIT_MS = 2_500L
        private const val GROUP_OWNER_ADDRESS_RETRY_DELAY_MS = 200L
        private const val TCP_WRITE_STALL_TIMEOUT_MS = 12_000L
        private const val GROUP_VERIFY_ATTEMPTS = 3
        private const val GROUP_VERIFY_RETRY_DELAY_MS = 400L

        // Pending owner-TCP peer budget, mirroring the LE GATT gate: a
        // legitimate peer sends its HELLO preamble immediately on
        // connect, so 20s is generous while still bounding how long a
        // stalling device can hold the accept slot.
        private const val PENDING_PEER_TIMEOUT_MS = 20_000L
        private const val PENDING_PEER_MAX_STALLS = 4
        private const val PENDING_PEER_STALL_WINDOW_MS = 300_000L
        private const val PENDING_PEER_COOLDOWN_MS = 60_000L

        /** Hard cap on the owner accept loop, eviction extensions included. */
        private const val OWNER_ACCEPT_MAX_TOTAL_MS = 90_000L

        /** Blocking-accept slice so budget/generation are re-checked. */
        private const val OWNER_ACCEPT_SLICE_MS = 1_000L

        /** Gate key when the remote address cannot be read (shared slot). */
        private const val UNKNOWN_PENDING_PEER = "unknown-owner-peer"
        /** Bounded join of async radio cleanup before a re-listen. */
        private const val RELISTEN_CLEANUP_TIMEOUT_MS = 12_000L
    }
}
