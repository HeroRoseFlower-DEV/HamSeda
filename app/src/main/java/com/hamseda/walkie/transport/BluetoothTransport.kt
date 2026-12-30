package com.hamseda.walkie.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.hamseda.walkie.proto.FrameException
import com.hamseda.walkie.proto.FramedSocket
import com.hamseda.walkie.proto.Protocol
import com.hamseda.walkie.util.AppLog
import com.hamseda.walkie.util.PermissionHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Secondary transport: Bluetooth Classic RFCOMM.
 *
 * - Discovery via classic inquiry ([BluetoothAdapter.startDiscovery]);
 *   discovery is cancelled before connecting (required for reliable
 *   connection setup).
 * - Outgoing: [BluetoothDevice.createRfcommSocketToServiceRecord] with the
 *   fixed [Protocol.BLUETOOTH_SERVICE_UUID].
 * - Incoming: [BluetoothAdapter.listenUsingRfcommWithServiceRecord] accept
 *   loop on a dedicated thread; closing the server socket unblocks accept.
 *   An accepted peer must send its HELLO preamble within the pending-peer
 *   gate deadline before CONNECTED is published; stalling/garbage peers
 *   are evicted (with a cooldown for repeat offenders) and the listener
 *   keeps accepting, mirroring the LE GATT gate.
 * - Disconnect detection: RFCOMM delivers orderly shutdown as
 *   `InputStream.read() == -1` (EOF), which [FramedSocket] reports as
 *   [FramedSocket.ReadResult.Closed] — we do **not** rely on IOException
 *   alone.
 *
 * Bluetooth name/device-name is display-only, never identity.
 */
class BluetoothTransport(private val context: Context) : AbstractFramedStreamTransport(), Transport {
    override val tag: String = TAG

    override val type = TransportType.BLUETOOTH

    private val _state = MutableStateFlow(TransportState.IDLE)
    override val state: StateFlow<TransportState> = _state.asStateFlow()

    private val _error = MutableStateFlow<TransportError?>(null)
    override val error: StateFlow<TransportError?> = _error.asStateFlow()

    private val _peers = MutableStateFlow<List<PeerDevice>>(emptyList())
    override val peers: StateFlow<List<PeerDevice>> = _peers.asStateFlow()

    private val _discoverable = MutableStateFlow(false)
    override val discoverable: StateFlow<Boolean> = _discoverable.asStateFlow()

    private val _incomingFrames = MutableSharedFlow<ByteArray>()
    override val incomingFrames: SharedFlow<ByteArray> = _incomingFrames.asSharedFlow()

    override val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    // Serializes incoming-frame publication with socket replacement. A reader
    // from an old RFCOMM socket must never publish frames into a later session.
    private val readerGate = Any()

    // Serializes scan starts with Stop/disconnect so a delayed retry cannot
    // resurrect discovery after the user has explicitly stopped it.
    private val discoveryLock = Any()
    private var discoveryGeneration = 0L

    private val adapter: BluetoothAdapter? by lazy {
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    }

    private var framed: FramedSocket? = null
    // Volatile: read/closed from accept/connect threads and disconnect.
    @Volatile private var btSocket: BluetoothSocket? = null
    @Volatile private var serverSocket: BluetoothServerSocket? = null
    @Volatile private var acceptThread: Thread? = null

    /**
     * Deadline/cooldown gate for the unauthenticated RFCOMM peer holding
     * the incoming slot while it sends its HELLO preamble. Without it the
     * first nearby device to connect was installed as CONNECTED and burned
     * the whole listen session (mirrors the LE GATT pending-peer gate).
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

    /** Accepted socket still proving itself to the gate; closed by Stop. */
    @Volatile private var pendingAcceptedSocket: BluetoothSocket? = null

    // Outgoing RFCOMM connect() is a blocking platform call. Keep its job and
    // socket reference so disconnect() can close it immediately instead of
    // allowing a delayed connection to resurrect CONNECTED afterwards.
    private val connectionGeneration = AtomicLong(0L)
    @Volatile private var connectJob: Job? = null
    @Volatile private var pendingConnectSocket: AtomicReference<BluetoothSocket?>? = null
    private var receiverRegistered = false
    // Receiver callbacks and scan coroutines can touch these maps on different
    // dispatchers. Bound the cache even though ACTION_FOUND is a protected
    // platform broadcast; a dense environment can still contain many devices.
    private val peerLock = Any()
    private val found = LinkedHashMap<String, PeerDevice>()
    /** Monotonic timestamps for currently discovered (unbonded) peers. */
    private val foundSeenAt = LinkedHashMap<String, Long>()
    private val bondedCache = LinkedHashMap<String, PeerDevice>()

    // Windowed write telemetry avoids per-packet logs and never records audio contents.
    private val rfcommWriteStatsLock = Any()
    private var rfcommWriteFrames = 0
    private var rfcommWriteCalls = 0
    private var rfcommWriteFailedCalls = 0
    private var rfcommWriteBytes = 0L
    private var rfcommWriteTotalNanos = 0L
    private var rfcommWriteMaxNanos = 0L
    private var rfcommWriteMaxBatchFrames = 0

    /** Merge a bounded snapshot without racing receiver and scan callbacks. */
    private fun publishPeers() {
        val nowMs = SystemClock.elapsedRealtime()
        val (snapshot, expiredCount) = synchronized(peerLock) {
            val stale = stalePeerIds(foundSeenAt, nowMs, FOUND_PEER_TTL_MS)
            stale.forEach { id ->
                found.remove(id)
                foundSeenAt.remove(id)
            }
            val result = ArrayList<PeerDevice>(MAX_VISIBLE_PEERS)
            found.values.take(MAX_DISCOVERED_PEERS).forEach(result::add)
            for (peer in bondedCache.values) {
                if (result.size >= MAX_VISIBLE_PEERS) break
                if (peer.id !in found && result.none { it.id == peer.id }) result.add(peer)
            }
            result to stale.size
        }
        if (expiredCount > 0) {
            AppLog.log(TAG, "expiring $expiredCount stale discovered peer(s)")
        }
        _peers.value = snapshot
    }

    private fun isUsableBluetoothAddress(address: String): Boolean =
        BluetoothAdapter.checkBluetoothAddress(address) &&
            !address.equals("02:00:00:00:00:00", ignoreCase = true) &&
            !address.equals("00:00:00:00:00:00", ignoreCase = true) &&
            !address.equals("FF:FF:FF:FF:FF:FF", ignoreCase = true)

    /**
     * A bonded headset/speaker is not a HamSeda peer. Exclude devices that
     * advertise the Bluetooth Audio/Video major class from the candidate list
     * so the app does not try RFCOMM against ordinary audio accessories.
     *
     * Unknown classes are intentionally retained: Android/vendor stacks may
     * not expose a class for every phone, and the authenticated HamSeda
     * handshake remains the definitive protocol check.
     */
    @SuppressLint("MissingPermission")
    private fun isLikelyAudioAccessory(device: BluetoothDevice): Boolean = try {
        device.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO
    } catch (_: SecurityException) {
        false
    }

    override fun availability(): Availability {
        val a = adapter ?: return Availability(false, false, "bluetooth_unsupported")
        // Adapter state and scan mode require BLUETOOTH_CONNECT on Android 12+.
        // TransportManager calls availability during startup, before the user
        // necessarily grants that runtime permission.
        if (PermissionHelper.missingBluetoothPermissions(context, forDiscovery = false).isNotEmpty()) {
            return Availability(true, false, "bluetooth_permission_missing")
        }
        return try {
            val enabled = a.isEnabled
            registerReceiver()
            updateDiscoverable()
            Availability(true, enabled, if (enabled) "" else "bluetooth_disabled")
        } catch (e: SecurityException) {
            AppLog.log(TAG, "adapter availability denied: ${e.message}")
            Availability(true, false, "bluetooth_permission_missing")
        }
    }

    override fun clearError() {
        _error.value = null
    }

    /**
     * Whether this phone is currently visible to other phones' scans.
     * Classic discovery only finds *discoverable* devices — without this,
     * two phones running the app scan forever and never see each other.
     */
    @SuppressLint("MissingPermission")
    private fun updateDiscoverable() {
        _discoverable.value = try {
            adapter?.scanMode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE
        } catch (_: SecurityException) {
            false
        }
    }

    /**
     * Lists already-paired phones as connectable peers. Discovery is not
     * required to open an RFCOMM socket to a bonded device, so this keeps
     * the app usable on devices where startDiscovery() misbehaves.
     */
    @SuppressLint("MissingPermission")
    private fun refreshBondedPeers() {
        val a = adapter ?: return
        try {
            if (!a.isEnabled) return
            val bonded = a.bondedDevices
                .filterNot { isLikelyAudioAccessory(it) }
                .map { d ->
                    val name = try {
                        d.name?.ifBlank { d.address } ?: d.address
                    } catch (_: SecurityException) {
                        d.address
                    }
                    PeerDevice(id = d.address, displayName = name, transport = TransportType.BLUETOOTH)
                }
            // HS-11: always reconcile. A successfully empty bonded set clears
            // the cache (stale peers must not linger); only a permission
            // failure leaves the old cache (unknown state, logged as such).
            synchronized(peerLock) {
                bondedCache.clear()
                bonded.take(MAX_VISIBLE_PEERS).forEach { bondedCache[it.id] = it }
            }
            if (bonded.isNotEmpty()) {
                AppLog.log(TAG, "found ${bonded.size} paired device(s)")
            } else {
                AppLog.log(TAG, "no paired devices")
            }
            publishPeers()
        } catch (e: SecurityException) {
            AppLog.log(TAG, "bonded-device list denied: ${e.message}")
        }
    }

    // ------------------------------------------------------------ discovery

    @SuppressLint("MissingPermission")
    override suspend fun startDiscovery() {
        if (_state.value == TransportState.CONNECTED ||
            _state.value == TransportState.CONNECTING ||
            acceptThread?.isAlive == true
        ) {
            AppLog.log(TAG, "discovery ignored: Bluetooth is connected, connecting, or accepting")
            return
        }
        val attempt = synchronized(discoveryLock) { ++discoveryGeneration }
        val missing = PermissionHelper.missingBluetoothPermissions(context, forDiscovery = true)
        if (missing.isNotEmpty()) {
            AppLog.log(TAG, "discovery blocked: missing permissions $missing")
            updateDiscoveryOutcome(
                attempt,
                state = TransportState.UNAVAILABLE,
                error = TransportError.PermissionDenied(missing),
            )
            return
        }
        val a = adapter ?: run {
            AppLog.log(TAG, "discovery failed: no adapter")
            updateDiscoveryOutcome(
                attempt,
                state = TransportState.UNAVAILABLE,
                error = TransportError.Unsupported("bluetooth_unsupported"),
            )
            return
        }
        val enabled = try {
            a.isEnabled
        } catch (e: SecurityException) {
            failDiscoveryAfterSecurityException(attempt, "read adapter state", e)
            return
        }
        if (!enabled) {
            AppLog.log(TAG, "discovery failed: radio disabled")
            updateDiscoveryOutcome(
                attempt,
                state = TransportState.UNAVAILABLE,
                error = TransportError.RadioDisabled(TransportType.BLUETOOTH),
            )
            return
        }
        if (!isCurrentDiscovery(attempt)) return
        registerReceiver()
        synchronized(discoveryLock) {
            if (attempt != discoveryGeneration) return
            synchronized(peerLock) {
                found.clear()
                foundSeenAt.clear()
            }
            _peers.value = emptyList()
        }
        updateDiscoverable()
        // Paired phones are connectable without discovery — list them even
        // if the discovery scan itself fails on this device.
        refreshBondedPeers()

        when (tryStartDiscovery(a, attempt)) {
            DiscoveryStartResult.STARTED -> {
                AppLog.log(TAG, "discovery started")
                return
            }
            DiscoveryStartResult.ALREADY_ACTIVE -> {
                AppLog.log(TAG, "discovery already in progress; keeping it")
                return
            }
            DiscoveryStartResult.CANCELLED,
            DiscoveryStartResult.PERMISSION_ERROR -> return
            DiscoveryStartResult.FAILED -> Unit
        }

        // Bluetooth service readiness can lag behind STATE_ON on some OEM
        // builds. Retry with bounded backoff, but abandon this generation if
        // the user stops scanning, disconnects, or starts a newer scan.
        val retryDelaysMs = longArrayOf(750L, 1_500L, 3_000L)
        for ((index, waitMs) in retryDelaysMs.withIndex()) {
            val retrySnapshot = try {
                a.state to a.isDiscovering
            } catch (e: SecurityException) {
                failDiscoveryAfterSecurityException(attempt, "inspect retry state", e)
                return
            }
            AppLog.log(
                TAG,
                "discovery start returned false; retry ${index + 1}/${retryDelaysMs.size} in ${waitMs}ms " +
                    "(adapterState=${retrySnapshot.first}, discovering=${retrySnapshot.second})",
            )
            delay(waitMs)
            if (!isCurrentDiscovery(attempt)) {
                AppLog.log(TAG, "discovery retry cancelled because the request is no longer current")
                return
            }
            val retryState = try {
                a.state
            } catch (e: SecurityException) {
                failDiscoveryAfterSecurityException(attempt, "read adapter state during retry", e)
                return
            }
            if (retryState != BluetoothAdapter.STATE_ON) {
                AppLog.log(TAG, "discovery retry stopped: adapter no longer STATE_ON (state=$retryState)")
                updateDiscoveryOutcome(
                    attempt,
                    state = TransportState.UNAVAILABLE,
                    error = TransportError.RadioDisabled(TransportType.BLUETOOTH),
                )
                return
            }
            when (tryStartDiscovery(a, attempt)) {
                DiscoveryStartResult.STARTED -> {
                    AppLog.log(TAG, "discovery started on retry ${index + 1}")
                    return
                }
                DiscoveryStartResult.ALREADY_ACTIVE -> {
                    AppLog.log(TAG, "discovery became active during retry wait")
                    return
                }
                DiscoveryStartResult.CANCELLED,
                DiscoveryStartResult.PERMISSION_ERROR -> return
                DiscoveryStartResult.FAILED -> Unit
            }
        }
        if (!isCurrentDiscovery(attempt)) return
        val scanPermissionGranted = if (Build.VERSION.SDK_INT >= 31) {
            PermissionHelper.isGranted(context, android.Manifest.permission.BLUETOOTH_SCAN)
        } else null
        val fineLocationGranted = if (Build.VERSION.SDK_INT in 26..30) {
            PermissionHelper.isGranted(context, android.Manifest.permission.ACCESS_FINE_LOCATION)
        } else null
        val finalSnapshot = try {
            Triple(a.state, a.isDiscovering, runCatching { a.scanMode }.getOrNull())
        } catch (e: SecurityException) {
            failDiscoveryAfterSecurityException(attempt, "collect final scan diagnostics", e)
            return
        }
        AppLog.log(
            TAG,
            "discovery failed after bounded retries: startDiscovery() returned false " +
                "(sdk=${Build.VERSION.SDK_INT}, adapterState=${finalSnapshot.first}, discovering=${finalSnapshot.second}, " +
                "scanPermissionGranted=$scanPermissionGranted, fineLocationGranted=$fineLocationGranted, " +
                "scanMode=${finalSnapshot.third}, " +
                "bondedCandidates=${synchronized(peerLock) { bondedCache.size }})",
        )
        updateDiscoveryOutcome(
            attempt,
            state = TransportState.FAILED,
            error = TransportError.ConnectFailed(
                "bluetooth discovery failed to start; retry or restart Bluetooth",
            ),
        )
    }

    private enum class DiscoveryStartResult {
        STARTED,
        ALREADY_ACTIVE,
        FAILED,
        PERMISSION_ERROR,
        CANCELLED,
    }

    /**
     * Android permissions can be revoked between our preflight check and the
     * Bluetooth binder call. Convert that race into an observable transport
     * error instead of letting the discovery coroutine crash.
     */
    private fun failDiscoveryAfterSecurityException(
        attempt: Long,
        operation: String,
        error: SecurityException,
    ) {
        AppLog.log(TAG, "Bluetooth discovery denied during $operation: ${error.message}")
        val missing = PermissionHelper.missingBluetoothPermissions(context, forDiscovery = true)
        if (missing.isNotEmpty()) {
            updateDiscoveryOutcome(
                attempt,
                state = TransportState.UNAVAILABLE,
                error = TransportError.PermissionDenied(missing),
            )
        } else {
            updateDiscoveryOutcome(
                attempt,
                state = TransportState.FAILED,
                error = TransportError.ConnectFailed(
                    "Android denied Bluetooth discovery access; re-check Bluetooth and nearby-device permissions",
                ),
            )
        }
    }

    /** Start scan + commit the state atomically with Stop/disconnect. */
    @SuppressLint("MissingPermission")
    private fun tryStartDiscovery(
        adapter: BluetoothAdapter,
        attempt: Long,
    ): DiscoveryStartResult = synchronized(discoveryLock) {
        if (attempt != discoveryGeneration) return@synchronized DiscoveryStartResult.CANCELLED
        try {
            val alreadyActive = adapter.isDiscovering
            if (!alreadyActive && !adapter.startDiscovery()) {
                return@synchronized DiscoveryStartResult.FAILED
            }
            _state.value = TransportState.DISCOVERING
            _error.value = null
            if (alreadyActive) DiscoveryStartResult.ALREADY_ACTIVE else DiscoveryStartResult.STARTED
        } catch (e: SecurityException) {
            AppLog.log(TAG, "Bluetooth discovery start denied by Android: ${e.message}")
            val missing = PermissionHelper.missingBluetoothPermissions(context, forDiscovery = true)
            if (missing.isNotEmpty()) {
                _state.value = TransportState.UNAVAILABLE
                _error.value = TransportError.PermissionDenied(missing)
            } else {
                _state.value = TransportState.FAILED
                _error.value = TransportError.ConnectFailed(
                    "Android denied Bluetooth discovery access; re-check Bluetooth and nearby-device permissions",
                )
            }
            DiscoveryStartResult.PERMISSION_ERROR
        }
    }

    private fun isCurrentDiscovery(attempt: Long): Boolean =
        synchronized(discoveryLock) { attempt == discoveryGeneration }

    private fun updateDiscoveryOutcome(
        attempt: Long,
        state: TransportState? = null,
        error: TransportError? = null,
    ): Boolean = synchronized(discoveryLock) {
        if (attempt != discoveryGeneration) return@synchronized false
        state?.let { _state.value = it }
        _error.value = error
        true
    }

    override suspend fun stopDiscovery() {
        // Clear an old terminal error only when the user explicitly stops
        // discovery or starts a new role, not during failure teardown.
        invalidateDiscovery(clearError = true)
    }

    /** Invalidates pending retries before cancelling the platform scan. */
    @SuppressLint("MissingPermission")
    private fun invalidateDiscovery(clearError: Boolean = false) {
        synchronized(discoveryLock) {
            discoveryGeneration++
            try {
                adapter?.cancelDiscovery()
            } catch (_: Exception) {}
            if (_state.value == TransportState.DISCOVERING ||
                _state.value == TransportState.FAILED ||
                _state.value == TransportState.UNAVAILABLE
            ) {
                _state.value = TransportState.IDLE
            }
            if (clearError) _error.value = null
        }
    }

    // ------------------------------------------------------------- connect

    @SuppressLint("MissingPermission")
    override suspend fun connect(peer: PeerDevice) {
        if (_state.value == TransportState.CONNECTED ||
            _state.value == TransportState.CONNECTING
        ) {
            AppLog.log(TAG, "connect ignored: already ${_state.value}")
            return
        }
        val missing = PermissionHelper.missingBluetoothPermissions(context, forDiscovery = false)
        if (missing.isNotEmpty()) {
            AppLog.log(TAG, "connect blocked: missing permissions $missing")
            _error.value = TransportError.PermissionDenied(missing)
            _state.value = TransportState.FAILED
            return
        }
        mutex.withLock {
            if (_state.value == TransportState.CONNECTED ||
                _state.value == TransportState.CONNECTING
            ) {
                AppLog.log(TAG, "connect ignored: already ${_state.value}")
                return
            }
            val a = adapter ?: run {
                _error.value = TransportError.Unsupported("bluetooth_unsupported")
                _state.value = TransportState.FAILED
                return
            }
            val radioEnabled = try {
                a.isEnabled
            } catch (e: SecurityException) {
                AppLog.log(TAG, "connect denied while checking Bluetooth state: ${e.message}")
                val stillMissing = PermissionHelper.missingBluetoothPermissions(context, forDiscovery = false)
                _error.value = if (stillMissing.isNotEmpty()) {
                    TransportError.PermissionDenied(stillMissing)
                } else {
                    TransportError.ConnectFailed("Android denied Bluetooth access; re-check Nearby devices permission")
                }
                _state.value = if (stillMissing.isNotEmpty()) TransportState.UNAVAILABLE else TransportState.FAILED
                return
            }
            if (!radioEnabled) {
                _error.value = TransportError.RadioDisabled(TransportType.BLUETOOTH)
                _state.value = TransportState.FAILED
                return
            }
            registerReceiver()
            // Invalidate any discovery retry that could otherwise publish
            // DISCOVERING after the outgoing attempt has entered CONNECTING.
            invalidateDiscovery(clearError = false)
            cancelPendingConnectLocked()
            // stopAcceptLocked() bumps the generation (see its contract), so
            // the outgoing attempt must be captured AFTER it returns —
            // otherwise the new attempt would instantly fail its own guard.
            stopAcceptLocked()
            val attempt = connectionGeneration.incrementAndGet()
            val socketRef = AtomicReference<BluetoothSocket?>()
            pendingConnectSocket = socketRef
            _state.value = TransportState.CONNECTING
            _error.value = null
            AppLog.log(TAG, "connecting to selected Bluetooth peer")
            try {
                a.cancelDiscovery()
            } catch (_: SecurityException) {}
            // HS-06: the blocking connect() runs on Dispatchers.IO, and the
            // deadline is enforced by a watchdog that CLOSES the socket —
            // closing unblocks the pending connect(), which withTimeout
            // alone cannot interrupt. The AtomicReference guarantees the
            // watchdog never closes a newer socket.
            connectJob = scope.launch(Dispatchers.IO) {
                var socket: BluetoothSocket? = null
                val watchdog = launch {
                    delay(Protocol.CONNECT_TIMEOUT_MS.toLong())
                    socketRef.getAndSet(null)?.let { s ->
                        // Never close a socket that connected exactly on the
                        // deadline: the post-connect generation/state checks
                        // below install or discard it. Close only to unblock
                        // a still-pending connect().
                        if (!s.isConnected) {
                            AppLog.log(TAG, "connect timed out; closing socket to unblock")
                            try { s.close() } catch (_: IOException) {}
                        }
                    }
                }
                try {
                    val device: BluetoothDevice = try {
                        a.getRemoteDevice(peer.id)
                    } catch (e: IllegalArgumentException) {
                        throw IOException("invalid device address: ${peer.id}")
                    }
                    socket = device.createRfcommSocketToServiceRecord(
                        Protocol.BLUETOOTH_SERVICE_UUID,
                    )
                    socketRef.set(socket)
                    // disconnect() invalidates the generation and closes this
                    // reference. Check before entering the blocking call so a
                    // cancellation during device/socket creation cannot start
                    // a fresh RFComm connection after the user stopped it.
                    if (connectionGeneration.get() != attempt) {
                        socketRef.getAndSet(null)?.let { try { it.close() } catch (_: IOException) {} }
                        return@launch
                    }
                    socket.connect() // blocking; disconnect/watchdog close unblocks it
                    watchdog.cancel()
                    socketRef.set(null)
                    if (!socket.isConnected) {
                        throw SocketTimeoutException("bluetooth connect timed out")
                    }
                    if (connectionGeneration.get() != attempt) {
                        try { socket.close() } catch (_: IOException) {}
                        socket = null
                        return@launch
                    }
                    AppLog.log(TAG, "RFCOMM connection established")
                    onSocketReady(socket, expectedGeneration = attempt)
                    socket = null // onSocketReady accepted or closed the socket
                } catch (e: CancellationException) {
                    watchdog.cancel()
                    socketRef.getAndSet(null)?.let { try { it.close() } catch (_: IOException) {} }
                    try { socket?.close() } catch (_: IOException) {}
                    throw e
                } catch (e: SecurityException) {
                    watchdog.cancel()
                    socketRef.getAndSet(null)?.let { try { it.close() } catch (_: IOException) {} }
                    try { socket?.close() } catch (_: IOException) {}
                    AppLog.log(TAG, "RFCOMM connect denied by Android: ${e.message}")
                    val stillMissing = PermissionHelper.missingBluetoothPermissions(
                        context,
                        forDiscovery = false,
                    )
                    mutex.withLock {
                        if (connectionGeneration.get() == attempt &&
                            _state.value == TransportState.CONNECTING
                        ) {
                            _error.value = if (stillMissing.isNotEmpty()) {
                                TransportError.PermissionDenied(stillMissing)
                            } else {
                                TransportError.ConnectFailed(
                                    "Android denied Bluetooth RFCOMM access; check Nearby devices permission",
                                )
                            }
                            _state.value = if (stillMissing.isNotEmpty()) {
                                TransportState.UNAVAILABLE
                            } else {
                                TransportState.FAILED
                            }
                        }
                    }
                } catch (e: Exception) {
                    watchdog.cancel()
                    socketRef.set(null)
                    AppLog.log(TAG, "connect failed: ${e.javaClass.simpleName}: ${e.message}")
                    try {
                        socket?.close()
                    } catch (_: IOException) {}
                    mutex.withLock {
                        // An old attempt that was cancelled by disconnect() or
                        // superseded by a retry must not overwrite the newer
                        // transport state with FAILED.
                        if (connectionGeneration.get() == attempt &&
                            _state.value == TransportState.CONNECTING
                        ) {
                            _error.value = TransportError.ConnectFailed(
                                "bluetooth connect failed: ${e.message}",
                            )
                            _state.value = TransportState.FAILED
                        }
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    override suspend fun listen() {
        if (_state.value == TransportState.CONNECTED ||
            _state.value == TransportState.CONNECTING
        ) {
            AppLog.log(TAG, "listen() ignored: state=${_state.value}")
            return
        }
        val missing = PermissionHelper.missingBluetoothPermissions(context, forDiscovery = false)
        if (missing.isNotEmpty()) {
            _error.value = TransportError.PermissionDenied(missing)
            _state.value = TransportState.FAILED
            return
        }
        mutex.withLock {
            val a = adapter ?: run {
                _error.value = TransportError.Unsupported("bluetooth_unsupported")
                _state.value = TransportState.FAILED
                return
            }
            val radioEnabled = try {
                a.isEnabled
            } catch (e: SecurityException) {
                AppLog.log(TAG, "listen denied while checking Bluetooth state: ${e.message}")
                val stillMissing = PermissionHelper.missingBluetoothPermissions(context, forDiscovery = false)
                _error.value = if (stillMissing.isNotEmpty()) {
                    TransportError.PermissionDenied(stillMissing)
                } else {
                    TransportError.ConnectFailed("Android denied Bluetooth access; re-check Nearby devices permission")
                }
                _state.value = if (stillMissing.isNotEmpty()) TransportState.UNAVAILABLE else TransportState.FAILED
                return
            }
            if (!radioEnabled) {
                _state.value = TransportState.FAILED
                _error.value = TransportError.RadioDisabled(TransportType.BLUETOOTH)
                return
            }
            if (_state.value == TransportState.CONNECTED ||
                _state.value == TransportState.CONNECTING
            ) {
                AppLog.log(TAG, "listen() ignored: state=${_state.value}")
                return
            }
            if (acceptThread?.isAlive == true) return
            // Adapter-state receiver must be live while listening so a
            // Bluetooth-off mid-listen surfaces FAILED/RadioDisabled
            // instead of silently leaving a dead acceptor.
            registerReceiver()
            // A pending discovery retry must not restart inquiry after the
            // RFCOMM server has begun accepting an incoming connection.
            invalidateDiscovery(clearError = false)
            updateDiscoverable()
            startAcceptLocked(a)
            Log.i(TAG, "listening for incoming RFCOMM connections")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAcceptLocked(a: BluetoothAdapter) {
        stopAcceptLocked()
        try {
            serverSocket = a.listenUsingRfcommWithServiceRecord(
                "HamSeda",
                Protocol.BLUETOOTH_SERVICE_UUID,
            )
            AppLog.log(TAG, "rfcomm server listening (uuid=${Protocol.BLUETOOTH_SERVICE_UUID})")
        } catch (e: IOException) {
            AppLog.log(TAG, "rfcomm listen failed: ${e.message}")
            _error.value = TransportError.ConnectFailed("rfcomm listen failed: ${e.message}")
            _state.value = TransportState.FAILED
            return
        } catch (e: SecurityException) {
            AppLog.log(TAG, "rfcomm listen denied: ${e.message}")
            _error.value = TransportError.PermissionDenied(listOf("bluetooth_connect"))
            _state.value = TransportState.FAILED
            return
        }
        val server = serverSocket ?: return
        // Bind the acceptor to the generation that created this server. If
        // disconnect() races with accept(), reading the *current* generation
        // after accept() could accidentally bless that stale socket with the
        // new generation and let it reconnect after Stop.
        val acceptGeneration = connectionGeneration.get()
        acceptThread = Thread(
            { acceptLoop(server, acceptGeneration) },
            "HamSeda-BtAccept",
        ).also { it.start() }
    }

    /**
     * Accept loop with the pending-peer gate. The server socket stays open
     * across evictions: a peer that connects but does not send a HELLO
     * preamble within the pending deadline (or sends garbage, or drops) is
     * evicted and the loop accepts the next peer, so the legitimate peer
     * queued behind it still gets in without the user re-tapping Listen.
     * The loop exits once a peer passes the gate (installed, or discarded
     * as a glare/stale socket — either way the 1-to-1 listener is done),
     * or when Stop/disconnect/connect closes the server socket.
     */
    @SuppressLint("MissingPermission")
    private fun acceptLoop(server: BluetoothServerSocket, acceptGeneration: Long) {
        try {
            while (connectionGeneration.get() == acceptGeneration) {
                val socket: BluetoothSocket = try {
                    server.accept()
                } catch (e: IOException) {
                    Log.i(TAG, "rfcomm accept ended: ${e.message}")
                    return
                }
                if (connectionGeneration.get() != acceptGeneration) {
                    try { socket.close() } catch (_: IOException) {}
                    return
                }
                val address = try {
                    socket.remoteDevice.address
                } catch (_: SecurityException) {
                    null
                } ?: UNKNOWN_PENDING_PEER
                when (val claim = pendingPeerGate.tryClaim(
                    address,
                    SystemClock.elapsedRealtime(),
                )) {
                    is PendingPeerGate.Claim.Accepted -> {
                        Log.i(TAG, "incoming RFCOMM connection accepted; awaiting HELLO preamble")
                        pendingAcceptedSocket = socket
                        // Stop may have landed between accept() and the
                        // assignment above, before it could close this
                        // socket; do not sit in the gate read (holding
                        // acceptThread, which blocks a fresh listen()).
                        if (connectionGeneration.get() != acceptGeneration) {
                            if (pendingAcceptedSocket === socket) {
                                pendingAcceptedSocket = null
                            }
                            try { socket.close() } catch (_: IOException) {}
                            pendingPeerGate.release(
                                address,
                                SystemClock.elapsedRealtime(),
                                countAsStall = false,
                            )
                            return
                        }
                        val hello = awaitHelloPreamble(socket, claim.deadlineMs)
                        if (pendingAcceptedSocket === socket) pendingAcceptedSocket = null
                        if (hello == null) {
                            try { socket.close() } catch (_: IOException) {}
                            // A user Stop supersedes the gate: it bumps the
                            // generation before closing the pending socket,
                            // and must not count as a peer stall.
                            val stillListening =
                                connectionGeneration.get() == acceptGeneration
                            pendingPeerGate.release(
                                address,
                                SystemClock.elapsedRealtime(),
                                countAsStall = stillListening,
                            )
                            if (!stillListening) return
                            AppLog.log(
                                TAG,
                                "evicted unauthenticated RFCOMM peer without a HELLO " +
                                    "preamble; listener stays up",
                            )
                            continue
                        }
                        // Session setup proven: the pending deadline and
                        // stall accounting no longer apply to this peer.
                        pendingPeerGate.clear()
                        try {
                            adapter?.cancelDiscovery()
                        } catch (_: SecurityException) {}
                        // The accept thread may block on the transport
                        // mutex; disconnect holds it only for short
                        // sections and closes the pending/server sockets
                        // first, so this cannot deadlock teardown.
                        runBlocking {
                            onSocketReady(
                                socket,
                                expectedGeneration = acceptGeneration,
                                requireConnectingState = false,
                                firstFrame = hello,
                            )
                        }
                        return
                    }
                    PendingPeerGate.Claim.RejectedOccupied -> {
                        // The serial loop holds the slot itself, so this is
                        // defensive only; never queue a second pending peer.
                        AppLog.log(TAG, "rejecting RFCOMM peer while the pending slot is held")
                        try { socket.close() } catch (_: IOException) {}
                    }
                    PendingPeerGate.Claim.RejectedCooldown -> {
                        AppLog.log(TAG, "rejecting RFCOMM peer in stall cooldown")
                        try { socket.close() } catch (_: IOException) {}
                    }
                }
            }
        } finally {
            // Close the listening server socket when the loop exits (peer
            // installed/discarded, or teardown) so no background acceptor
            // stays open during a session or after Stop.
            try { server.close() } catch (_: IOException) {}
            if (serverSocket === server) serverSocket = null
            if (acceptThread === Thread.currentThread()) acceptThread = null
        }
    }

    /**
     * Read the pending peer's first frame, bounded by [deadlineMs]: a
     * timer closes the socket at the deadline to unblock the read.
     * Returns the frame only when it is a HELLO preamble; null on timeout,
     * disconnect, framing error, or a non-HELLO first frame. Exactly one
     * of the timer and a valid HELLO wins, so a HELLO read in the same
     * instant the deadline expires is never installed on a closed socket.
     */
    private fun awaitHelloPreamble(socket: BluetoothSocket, deadlineMs: Long): ByteArray? {
        val settled = AtomicBoolean(false)
        val timer = scope.launch {
            delay((deadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(1L))
            if (settled.compareAndSet(false, true)) {
                AppLog.log(TAG, "pending RFCOMM peer sent no HELLO in time; evicting it")
                try { socket.close() } catch (_: IOException) {}
            }
        }
        try {
            // No onClosed callback: evicting a pending peer must not look
            // like a session loss. The installed socket gets its own
            // FramedSocket (with the callback) in onSocketReady.
            val pending = FramedSocket.fromStreams(socket.inputStream, socket.outputStream)
            return when (val result = pending.readFrame()) {
                is FramedSocket.ReadResult.Frame ->
                    if (isHelloPreambleFrame(result.frame) &&
                        settled.compareAndSet(false, true)
                    ) {
                        result.frame
                    } else {
                        discardStaleFrame(result.frame)
                        AppLog.log(TAG, "pending RFCOMM peer's first frame was not a HELLO preamble")
                        null
                    }
                is FramedSocket.ReadResult.Closed -> null
                is FramedSocket.ReadResult.Error -> null
            }
        } catch (e: FrameException) {
            AppLog.log(TAG, "pending RFCOMM peer sent a malformed first frame: ${e.message}")
            return null
        } catch (e: Exception) {
            AppLog.log(
                TAG,
                "pending RFCOMM peer first-frame read failed: ${e.javaClass.simpleName}",
            )
            return null
        } finally {
            timer.cancel()
        }
    }

    private fun stopAcceptLocked() {
        // Stopping the acceptor invalidates its generation: any socket the
        // old accept thread already accepted (but has not installed yet)
        // must fail the generation guard in onSocketReady. Bumping here —
        // rather than relying on every caller to bump first — keeps the
        // guard self-contained. Callers that capture a generation for a NEW
        // operation (connect()) must do so AFTER this returns.
        connectionGeneration.incrementAndGet()
        acceptThread?.interrupt()
        acceptThread = null
        // Unblock a pending peer still inside its HELLO-preamble read, and
        // free its gate slot without penalty (teardown is not a peer
        // stall; the cooldown history itself is preserved).
        try { pendingAcceptedSocket?.close() } catch (_: IOException) {}
        pendingAcceptedSocket = null
        pendingPeerGate.clear()
        try { serverSocket?.close() } catch (_: IOException) {}
        serverSocket = null
    }

    // --------------------------------------------------------------- socket

    /** Returns true when [socket] was installed as the live connection. */
    private suspend fun onSocketReady(
        socket: BluetoothSocket,
        expectedGeneration: Long? = null,
        // Incoming accepts arrive while IDLE/LISTENING, never CONNECTING,
        // so the state requirement is skipped for that path. The generation
        // check below still applies: only the generation that was current
        // when accept() returned may install the socket.
        requireConnectingState: Boolean = true,
        // HELLO preamble already read by the pending-peer gate (incoming
        // path only); replayed to the session before any reader frame.
        firstFrame: ByteArray? = null,
    ): Boolean {
        return mutex.withLock {
            // A socket may finish connecting (or be accepted) at the same
            // moment as Stop or disconnect. Validate generation AND install
            // the socket inside this single critical section so no disconnect
            // can slip between the check and the install and resurrect a
            // stale socket as CONNECTED.
            if (expectedGeneration != null &&
                (!isCurrentConnectionGeneration(expectedGeneration, connectionGeneration.get()) ||
                    (requireConnectingState && _state.value != TransportState.CONNECTING))
            ) {
                try { socket.close() } catch (_: IOException) {}
                AppLog.log(TAG, "discarding stale RFCOMM socket after disconnect/retry")
                firstFrame?.let(::discardStaleFrame)
                return@withLock false
            }
            if (!requireConnectingState &&
                (framed != null || _state.value == TransportState.CONNECTING)
            ) {
                // An incoming socket must never displace a live connection
                // or an outgoing attempt: in a glare (both sides connect
                // and accept simultaneously) installing the incoming socket
                // here let the outgoing socket replace it moments later,
                // silently swapping the session peer mid-handshake.
                try { socket.close() } catch (_: IOException) {}
                AppLog.log(TAG, "discarding incoming RFCOMM socket: already connected/connecting")
                firstFrame?.let(::discardStaleFrame)
                return@withLock false
            }
            closeSocketLocked()
            btSocket = socket
            AppLog.log(TAG, "RFCOMM socket ready")
            val sourceRef = AtomicReference<FramedSocket?>()
            val newFramed = FramedSocket.fromStreams(socket.inputStream, socket.outputStream) {
                sourceRef.get()?.let { source ->
                    scope.launch { handleLost("peer closed the connection", source) }
                }
            }
            sourceRef.set(newFramed)
            synchronized(readerGate) { framed = newFramed }
            _state.value = TransportState.CONNECTED
            _error.value = null
            // Bind the current generation to this reader's coroutine. BT's
            // hooks ignore it (socket identity is the liveness check), but
            // the per-reader binding keeps the shared loop's contract uniform.
            // The idle watchdog also applies: RFCOMM reads have no socket
            // timeout, so a half-open socket would block the reader forever.
            startReader(
                newFramed,
                connectionGeneration.get(),
                Protocol.TRANSPORT_IDLE_TIMEOUT_MS,
                firstFrame = firstFrame,
            )
            true
        }
    }

    // Reader-loop hooks (shared loop lives in AbstractFramedStreamTransport).
    // Bluetooth guards on socket identity (framed === source), not on
    // generation, so the per-reader generation is accepted and ignored here.

    override fun isReaderActive(source: FramedSocket, generation: Long): Boolean =
        isCurrentSocketConnected(source)

    override suspend fun onFrame(
        source: FramedSocket,
        generation: Long,
        frame: ByteArray,
    ): Boolean {
        if (!publishIncomingFrame(source, frame)) {
            return false // socket was replaced or closed
        }
        return true
    }

    override suspend fun onClosed(source: FramedSocket, generation: Long) {
        handleLost("peer closed the connection", source)
    }

    override suspend fun onReadError(
        reason: String,
        source: FramedSocket,
        generation: Long,
    ) {
        handleLost(reason, source)
    }

    /**
     * Publish with backpressure rather than buffering up to 64 stale media
     * frames. The stream reader stops reading while the session collector
     * processes a frame, allowing the socket/peer's bounded send queue to
     * absorb congestion instead of replaying a long burst later.
     *
     * The reader job is cancelled when this socket is replaced; emit is
     * cancellable, so a suspended old reader cannot publish into a new session.
     */
    private suspend fun publishIncomingFrame(source: FramedSocket, frame: ByteArray): Boolean {
        val current = synchronized(readerGate) {
            framed === source && _state.value == TransportState.CONNECTED
        }
        if (!current) {
            discardStaleFrame(frame)
            return false
        }
        _incomingFrames.emit(frame)
        return true
    }

    private fun isCurrentSocketConnected(source: FramedSocket): Boolean =
        synchronized(readerGate) {
            framed === source && _state.value == TransportState.CONNECTED
        }

    private suspend fun handleLost(reason: String, source: FramedSocket) {
        mutex.withLock {
            if (framed !== source || _state.value != TransportState.CONNECTED) {
                AppLog.log(
                    TAG,
                    "ignoring stale RFCOMM close/error (reason=$reason, state=${_state.value})",
                )
                return@withLock
            }
            AppLog.log(TAG, "connection lost: $reason (was ${_state.value})")
            _error.value = TransportError.ConnectionLost(reason)
            closeSocketLocked()
            stopAcceptLocked()
            _state.value = TransportState.IDLE
        }
    }

    /** Must be called under [mutex]. Invalidates and actively closes a pending connect. */
    private fun cancelPendingConnectLocked() {
        connectionGeneration.incrementAndGet()
        pendingConnectSocket?.getAndSet(null)?.let { socket ->
            try { socket.close() } catch (_: IOException) {}
        }
        pendingConnectSocket = null
        connectJob?.cancel()
        connectJob = null
    }

    private fun closeSocketLocked() {
        // Invalidate this reader before closing the stream. Closing an old
        // RFCOMM socket can unblock its read concurrently with a new connect.
        val oldFramed = synchronized(readerGate) {
            framed.also { framed = null }
        }
        cancelReader()
        oldFramed?.close()
        try { btSocket?.close() } catch (_: IOException) {}
        btSocket = null
    }

    // ------------------------------------------------------------------ io

    override suspend fun sendFrame(frameBytes: ByteArray) {
        sendFrames(listOf(frameBytes))
    }

    /**
     * RFCOMM is a byte stream, so several complete length-prefixed frames can
     * share one output write without changing the protocol seen by the reader.
     * This reduces per-write stack overhead when the sender queue has a backlog.
     */
    override suspend fun sendFrames(frames: List<ByteArray>) {
        if (frames.isEmpty()) return
        val f = mutex.withLock { framed }
            ?: throw IOException("not connected")
        val byteCount = frames.sumOf { 4L + it.size }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val startedAtNanos = System.nanoTime()
        val writeGuard = RfcommWriteGuard()
        var succeeded = false

        // Socket stream writes are blocking platform calls: coroutine timeout
        // alone cannot interrupt one. SessionManager already bounds its audio
        // queue and drops stale frames while this writer is blocked; allow that
        // freshness policy to absorb short RF pauses before declaring the link lost.
        // The watchdog still closes this exact socket after a sustained stall so
        // a native write cannot remain blocked indefinitely.
        val watchdog = scope.launch {
            delay(RFCOMM_WRITE_STALL_TIMEOUT_MS)
            if (!writeGuard.tryTimeout()) return@launch

            mutex.withLock {
                if (framed !== f || _state.value != TransportState.CONNECTED) {
                    AppLog.log(TAG, "RFCOMM write watchdog ignored a stale socket")
                    return@withLock
                }
                val reason = "Bluetooth send stalled (>${RFCOMM_WRITE_STALL_TIMEOUT_MS} ms)"
                AppLog.log(TAG, "$reason; sustained stall, closing socket after audio freshness drops")
                _error.value = TransportError.ConnectionLost(reason)
                closeSocketLocked()
                _state.value = TransportState.IDLE
            }
        }

        try {
            withContext(Dispatchers.IO) {
                f.writeFrames(frames)
            }
            // A timeout may win just as the blocking write returns. If it did,
            // this connection is no longer safe to treat as live.
            if (!writeGuard.tryComplete()) {
                throw IOException("RFCOMM write exceeded watchdog deadline")
            }
            succeeded = true
        } catch (e: CancellationException) {
            // Cancellation does not reliably interrupt a blocking Java I/O
            // call. Close the matching socket so no orphan write thread stays
            // blocked after the caller has stopped sending.
            if (writeGuard.tryAbort()) {
                scope.launch { handleLost("RFCOMM write cancelled", f) }
            }
            throw e
        } catch (e: IOException) {
            scope.launch { handleLost(e.message ?: "write error", f) }
            throw e
        } finally {
            writeGuard.tryComplete()
            watchdog.cancel()
            recordRfcommWriteTiming(
                frameCount = frames.size,
                byteCount = byteCount,
                elapsedNanos = System.nanoTime() - startedAtNanos,
                succeeded = succeeded,
            )
        }
    }

    private fun recordRfcommWriteTiming(
        frameCount: Int,
        byteCount: Int,
        elapsedNanos: Long,
        succeeded: Boolean,
    ) {
        val report = synchronized(rfcommWriteStatsLock) {
            rfcommWriteFrames += frameCount
            rfcommWriteCalls++
            if (!succeeded) rfcommWriteFailedCalls++
            rfcommWriteBytes += byteCount.toLong()
            rfcommWriteTotalNanos += elapsedNanos.coerceAtLeast(0L)
            rfcommWriteMaxNanos = maxOf(rfcommWriteMaxNanos, elapsedNanos)
            rfcommWriteMaxBatchFrames = maxOf(rfcommWriteMaxBatchFrames, frameCount)
            if (rfcommWriteFrames < RFCOMM_WRITE_DIAGNOSTIC_INTERVAL) {
                null
            } else {
                val avgCallMs = rfcommWriteTotalNanos / rfcommWriteCalls / 1_000_000.0
                val maxCallMs = rfcommWriteMaxNanos / 1_000_000.0
                val avgFramesPerCall = rfcommWriteFrames.toDouble() / rfcommWriteCalls
                val avgBytesPerFrame = rfcommWriteBytes.toDouble() / rfcommWriteFrames
                val summary = "frames=$rfcommWriteFrames, calls=$rfcommWriteCalls, " +
                    "failedCalls=$rfcommWriteFailedCalls, " +
                    "avgCallMs=" + String.format(java.util.Locale.ROOT, "%.2f", avgCallMs) + ", " +
                    "maxCallMs=" + String.format(java.util.Locale.ROOT, "%.2f", maxCallMs) + ", " +
                    "avgFramesPerCall=" + String.format(java.util.Locale.ROOT, "%.2f", avgFramesPerCall) + ", " +
                    "avgBytesPerFrame=" + String.format(java.util.Locale.ROOT, "%.1f", avgBytesPerFrame) + ", " +
                    "maxBatchFrames=$rfcommWriteMaxBatchFrames"
                rfcommWriteFrames = 0
                rfcommWriteCalls = 0
                rfcommWriteFailedCalls = 0
                rfcommWriteBytes = 0L
                rfcommWriteTotalNanos = 0L
                rfcommWriteMaxNanos = 0L
                rfcommWriteMaxBatchFrames = 0
                summary
            }
        }
        report?.let { AppLog.log(TAG, "RFCOMM write timing: $it") }
    }

    override suspend fun disconnect() {
        // Invalidate and unblock a pending outgoing connect before waiting
        // for the mutex, so Stop is prompt and no delayed connect can
        // install a socket while teardown is queued.
        connectionGeneration.incrementAndGet()
        pendingConnectSocket?.getAndSet(null)?.let { socket ->
            try { socket.close() } catch (_: IOException) {}
        }
        invalidateDiscovery()
        mutex.withLock {
            cancelPendingConnectLocked()
            closeSocketLocked()
            stopAcceptLocked()
            _state.value = TransportState.IDLE
            // Preserve the terminal transport error for the UI diagnostics
            // banner; a subsequent stopDiscovery/new attempt clears it.
            _peers.value = emptyList()
            synchronized(peerLock) {
                found.clear()
                foundSeenAt.clear()
            }
        }
    }

    override fun noteUnauthenticatedPeerFailure() {
        val address = try {
            btSocket?.remoteDevice?.address
        } catch (_: SecurityException) {
            null
        } ?: return
        pendingPeerGate.recordStallFor(address, SystemClock.elapsedRealtime())
        AppLog.log(TAG, "recorded unauthenticated peer failure toward gate cooldown")
    }

    /**
     * Bluetooth turned off while listening/connecting/connected/discovering:
     * publish FAILED/RadioDisabled (terminal — the session layer must not
     * re-listen into a dead radio) and tear the acceptor/socket down.
     * Previously nothing observed the adapter, so mid-listen BT-off left a
     * silent zombie listener and the session hung until timeout.
     */
    private fun onAdapterOff() {
        scope.launch {
            mutex.withLock {
                val wasActive = acceptThread?.isAlive == true ||
                    framed != null ||
                    _state.value == TransportState.CONNECTING ||
                    _state.value == TransportState.CONNECTED ||
                    _state.value == TransportState.DISCOVERING
                _discoverable.value = false
                if (!wasActive) return@withLock
                AppLog.log(TAG, "Bluetooth adapter off while active (state=${_state.value}); failing")
                connectionGeneration.incrementAndGet()
                cancelPendingConnectLocked()
                closeSocketLocked()
                stopAcceptLocked()
                invalidateDiscovery()
                _error.value = TransportError.RadioDisabled(TransportType.BLUETOOTH)
                _state.value = TransportState.FAILED
            }
        }
    }

    override fun close() {
        invalidateDiscovery()
        scope.launch { disconnect() }.invokeOnCompletion {
            unregisterReceiver()
            scope.cancel()
        }
    }

    // ------------------------------------------------------------- receiver

    private val receiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(
                            BluetoothDevice.EXTRA_DEVICE,
                            BluetoothDevice::class.java,
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                    device ?: return
                    val address = try {
                        device.address
                    } catch (_: SecurityException) {
                        return
                    }
                    val name = try {
                        device.name
                    } catch (_: SecurityException) {
                        null
                    }
                    if (isLikelyAudioAccessory(device)) {
                        AppLog.log(TAG, "ignoring non-phone Audio/Video Bluetooth device during discovery")
                        return
                    }
                    if (!isUsableBluetoothAddress(address)) return
                    val displayName = name
                        ?.filterNot { it.isISOControl() }
                        ?.take(MAX_PEER_NAME_CHARS)
                        ?.takeIf { it.isNotBlank() }
                        ?: address
                    val peer = PeerDevice(
                        id = address,
                        displayName = displayName,
                        transport = TransportType.BLUETOOTH,
                    )
                    val seenAtMs = SystemClock.elapsedRealtime()
                    synchronized(peerLock) {
                        if (address in found || found.size < MAX_DISCOVERED_PEERS) {
                            // Re-insert so insertion order tracks the latest
                            // sighting; publishPeers shows the first
                            // MAX_DISCOVERED_PEERS and must not drop a
                            // freshly seen peer behind stale entries.
                            found.remove(address)
                            found[address] = peer
                            foundSeenAt[address] = seenAtMs
                        }
                    }
                    // Keep paired-but-not-discovered phones in the list too.
                    publishPeers()
                }
                BluetoothAdapter.ACTION_DISCOVERY_STARTED -> {
                    // This is a system-wide inquiry broadcast and may be
                    // triggered by another app; our own startDiscovery()
                    // call is responsible for setting our requested state.
                    AppLog.log(TAG, "system Bluetooth discovery started (appState=${_state.value})")
                }
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    val stillDiscovering = try {
                        adapter?.isDiscovering == true
                    } catch (_: SecurityException) {
                        false
                    }
                    AppLog.log(
                        TAG,
                        "system Bluetooth discovery finished (visiblePeers=${_peers.value.size}, " +
                            "stillDiscovering=$stillDiscovering)",
                    )
                    synchronized(discoveryLock) {
                        // An older finish broadcast must not clear state if a
                        // newer inquiry is already running.
                        if (!stillDiscovering && _state.value == TransportState.DISCOVERING) {
                            _state.value = TransportState.IDLE
                        }
                    }
                    // Expire vanished non-bonded peers even when this scan found nothing.
                    publishPeers()
                }
                BluetoothAdapter.ACTION_SCAN_MODE_CHANGED -> {
                    updateDiscoverable()
                }
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val extraState = intent.getIntExtra(
                        BluetoothAdapter.EXTRA_STATE,
                        BluetoothAdapter.STATE_ON,
                    )
                    if (extraState == BluetoothAdapter.STATE_OFF ||
                        extraState == BluetoothAdapter.STATE_TURNING_OFF
                    ) {
                        // Confirm against the adapter itself: this receiver
                        // is EXPORTED (for ACTION_FOUND), so a spoofed
                        // broadcast must not kill a live session while
                        // Bluetooth is actually on.
                        val adapterState = try {
                            adapter?.state
                        } catch (_: SecurityException) {
                            null
                        }
                        if (adapterState == null ||
                            adapterState != BluetoothAdapter.STATE_ON
                        ) {
                            onAdapterOff()
                        }
                    } else if (extraState == BluetoothAdapter.STATE_ON) {
                        updateDiscoverable()
                    }
                }
            }
        }
    }

    private fun registerReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothAdapter.ACTION_SCAN_MODE_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                // ACTION_FOUND/DISCOVERY_FINISHED can originate from the
                // privileged Bluetooth app UID rather than android's system
                // UID. NOT_EXPORTED can silently block those broadcasts.
                // The filter is restricted to platform Bluetooth actions;
                // discovered peer identity is still established only by the
                // authenticated HamSeda protocol handshake.
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
            receiverRegistered = true
            AppLog.log(TAG, "Bluetooth system receiver registered")
        } catch (e: Exception) {
            Log.w(TAG, "receiver register failed", e)
        }
    }

    private fun unregisterReceiver() {
        if (!receiverRegistered) return
        try {
            context.unregisterReceiver(receiver)
        } catch (_: IllegalArgumentException) {}
        receiverRegistered = false
    }

    companion object {
        private const val RFCOMM_WRITE_DIAGNOSTIC_INTERVAL = 50
        /**
         * RFCOMM write-stall watchdog. Calibrated to 8s: Bluetooth Classic
         * can legitimately stall for several seconds during interference,
         * retransmission bursts, or headset profile switches; the session's
         * bounded audio-freshness policy already drops stale voice frames
         * while the writer is blocked, so only a sustained stall (link truly
         * dead) should tear the socket down. Shorter values caused false
         * disconnects on congested 2.4 GHz links during field testing.
         */
        private const val RFCOMM_WRITE_STALL_TIMEOUT_MS = 8_000L
        private const val TAG = "HamSedaBluetooth"
        private const val MAX_DISCOVERED_PEERS = 128
        private const val MAX_VISIBLE_PEERS = 192
        private const val MAX_PEER_NAME_CHARS = 64
        /** Discovered peers expire after two minutes without a fresh sighting. */
        const val FOUND_PEER_TTL_MS = 120_000L

        // Pending RFCOMM peer budget, mirroring the LE GATT gate: a
        // legitimate peer sends its HELLO preamble immediately on
        // connect, so 20s is generous while still bounding how long a
        // stalling device can hold the incoming slot.
        private const val PENDING_PEER_TIMEOUT_MS = 20_000L
        private const val PENDING_PEER_MAX_STALLS = 4
        private const val PENDING_PEER_STALL_WINDOW_MS = 300_000L
        private const val PENDING_PEER_COOLDOWN_MS = 60_000L

        /** Gate key when the remote address cannot be read (shared slot). */
        private const val UNKNOWN_PENDING_PEER = "unknown-rfcomm-peer"
    }
}


/** True only while a callback still belongs to the operation that created it. */
internal fun isCurrentConnectionGeneration(
    expectedGeneration: Long,
    currentGeneration: Long,
): Boolean = expectedGeneration == currentGeneration
