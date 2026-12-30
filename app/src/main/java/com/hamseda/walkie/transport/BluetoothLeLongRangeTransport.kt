package com.hamseda.walkie.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import com.hamseda.walkie.proto.FramedSocket
import com.hamseda.walkie.proto.Protocol
import com.hamseda.walkie.util.AppLog
import com.hamseda.walkie.util.PermissionHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Direct, one-to-one Bluetooth LE long-range path.
 *
 * Discovery and connectable extended advertising use LE Coded PHY. A short
 * GATT control link shares the dynamic PSM of a secure LE L2CAP CoC listener.
 * Both ends request the LE Coded PHY with S=8; the controller's actual choice
 * is reported in onPhyUpdate and is not assumed to be guaranteed.
 *
 * Voice and HamSeda protocol frames travel over the authenticated/encrypted
 * CoC byte stream, not GATT notifications. The normal HamSeda ECDH/SAS/AES-GCM
 * session handshake still runs above this transport.
 *
 * This transport is only enabled on API 29+ devices that report both Coded PHY
 * and Extended Advertising support. Bluetooth Classic remains the fallback.
 */
@SuppressLint("NewApi", "MissingPermission")
class BluetoothLeLongRangeTransport(
    private val context: Context,
) : AbstractFramedStreamTransport(), Transport {

    override val tag: String = TAG
    override val type: TransportType = TransportType.BLUETOOTH_LE_LONG_RANGE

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

    override val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val generation = AtomicLong(0L)
    private val scanGeneration = AtomicLong(0L)

    private val bluetoothManager: BluetoothManager? by lazy {
        context.getSystemService(BluetoothManager::class.java)
    }
    private val adapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter

    @Volatile private var scanCallback: ScanCallback? = null
    @Volatile private var advertisingCallback: AdvertisingSetCallback? = null
    @Volatile private var l2capServer: BluetoothServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var gattServer: BluetoothGattServer? = null
    @Volatile private var clientGatt: BluetoothGatt? = null
    @Volatile private var gattPeerDevice: BluetoothDevice? = null
    @Volatile private var psmCharacteristic: BluetoothGattCharacteristic? = null
    @Volatile private var framed: FramedSocket? = null
    @Volatile private var l2capSocket: BluetoothSocket? = null
    private val pendingClientSocket = AtomicReference<BluetoothSocket?>()
    @Volatile private var acceptingIncoming = false
    // Volatile: completed from teardown paths, awaited by listen().
    @Volatile private var serviceAddedWaiter: CompletableDeferred<Int>? = null
    @Volatile private var advertisingWaiter: CompletableDeferred<Unit>? = null
    @Volatile private var connectWatchdog: Job? = null

    /**
     * Deadline/cooldown gate for the unauthenticated GATT peer that may hold
     * the incoming slot while it reads the PSM and opens the CoC. Without it
     * the first nearby device to connect GATT locked the listener forever.
     */
    private val pendingPeerGate = PendingPeerGate(
        pendingTimeoutMs = GATT_PENDING_PEER_TIMEOUT_MS,
        progressExtensionMs = GATT_PROGRESS_EXTENSION_MS,
        maxStalls = GATT_MAX_STALLS,
        stallWindowMs = GATT_STALL_WINDOW_MS,
        cooldownMs = GATT_STALL_COOLDOWN_MS,
    )
    @Volatile private var pendingPeerTimer: Job? = null

    @Volatile private var receiverRegistered = false

    /**
     * Adapter-state receiver: Bluetooth-off mid-listen/connect must
     * publish FAILED/RadioDisabled instead of silently leaving dead
     * advertising/GATT resources the session waits on forever.
     */
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val extraState = intent.getIntExtra(
                BluetoothAdapter.EXTRA_STATE,
                BluetoothAdapter.STATE_ON,
            )
            if (extraState != BluetoothAdapter.STATE_OFF &&
                extraState != BluetoothAdapter.STATE_TURNING_OFF
            ) return
            // Confirm against the adapter: a spoofed broadcast must not
            // kill a live session while Bluetooth is actually on.
            val adapterState = try {
                adapter?.state
            } catch (_: SecurityException) {
                null
            }
            if (adapterState == BluetoothAdapter.STATE_ON) return
            onAdapterOff()
        }
    }

    private fun registerReceiver() {
        if (receiverRegistered) return
        try {
            val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
            receiverRegistered = true
        } catch (e: Exception) {
            AppLog.log(TAG, "LE adapter receiver register failed: ${e.javaClass.simpleName}")
        }
    }

    private fun unregisterReceiver() {
        if (!receiverRegistered) return
        try {
            context.unregisterReceiver(receiver)
        } catch (_: IllegalArgumentException) {}
        receiverRegistered = false
    }

    private fun onAdapterOff() {
        scope.launch {
            mutex.withLock {
                val wasActive = acceptingIncoming ||
                    _state.value == TransportState.CONNECTING ||
                    _state.value == TransportState.CONNECTED ||
                    _state.value == TransportState.DISCOVERING
                _discoverable.value = false
                if (!wasActive) return@withLock
                AppLog.log(TAG, "Bluetooth adapter off while LE active (state=${_state.value}); failing")
                generation.incrementAndGet()
                acceptingIncoming = false
                releaseResourcesLocked()
                _error.value = TransportError.RadioDisabled(
                    TransportType.BLUETOOTH_LE_LONG_RANGE,
                )
                _state.value = TransportState.FAILED
            }
        }
    }

    /** Shared write progress so a queued sender is not declared stalled. */
    @Volatile private var lastWriteProgressNanos: Long = 0L
    private val peerLock = Any()
    private val discoveredPeers = LinkedHashMap<String, PeerDevice>()

    /** Monotonic timestamps for discovered peers; they expire by TTL. */
    private val discoveredSeenAt = LinkedHashMap<String, Long>()

    /** Periodic discovered-peer expiry while a scan is running. */
    @Volatile private var peerPruneJob: Job? = null

    private fun longRangeSupported(): Boolean {
        if (Build.VERSION.SDK_INT < 29 ||
            !context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
        ) return false
        val a = adapter ?: return false
        return try {
            LongRangeRadioPolicy.supportsBluetoothLeLongRange(
                apiLevel = Build.VERSION.SDK_INT,
                codedPhySupported = a.isLeCodedPhySupported,
                extendedAdvertisingSupported = a.isLeExtendedAdvertisingSupported,
            )
        } catch (_: SecurityException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    override fun availability(): Availability {
        if (Build.VERSION.SDK_INT < 29) {
            return Availability(false, false, "le_coc_requires_android_10")
        }
        if (!longRangeSupported()) {
            return Availability(false, false, "le_coded_phy_or_extended_advertising_unsupported")
        }
        val a = adapter ?: return Availability(false, false, "bluetooth_unsupported")
        registerReceiver()
        val enabled = try {
            a.isEnabled
        } catch (_: SecurityException) {
            false
        }
        return Availability(true, enabled, if (enabled) "" else "bluetooth_disabled")
    }

    override fun clearError() {
        _error.value = null
    }

    // ---------------------------------------------------------------- discovery

    @SuppressLint("MissingPermission")
    override suspend fun startDiscovery() {
        // Never let a stale scan request overwrite a live/connecting session
        // state with UNAVAILABLE/FAILED from the preflight checks below.
        if (_state.value == TransportState.CONNECTED ||
            _state.value == TransportState.CONNECTING ||
            acceptingIncoming
        ) {
            AppLog.log(TAG, "LE discovery ignored: connection active or listening")
            return
        }
        val missing = PermissionHelper.missingBluetoothPermissions(context, forDiscovery = true)
        if (missing.isNotEmpty()) {
            _error.value = TransportError.PermissionDenied(missing)
            _state.value = TransportState.UNAVAILABLE
            return
        }
        if (!longRangeSupported()) {
            _error.value = TransportError.Unsupported("Bluetooth LE Coded PHY is unavailable")
            _state.value = TransportState.UNAVAILABLE
            return
        }
        val a = adapter
        val scanner = a?.bluetoothLeScanner
        if (a == null || scanner == null) {
            _error.value = TransportError.Unsupported("Bluetooth LE scanner unavailable")
            _state.value = TransportState.UNAVAILABLE
            return
        }
        val enabled = try { a.isEnabled } catch (_: SecurityException) { false }
        if (!enabled) {
            _error.value = TransportError.RadioDisabled(TransportType.BLUETOOTH_LE_LONG_RANGE)
            _state.value = TransportState.UNAVAILABLE
            return
        }

        stopDiscovery()
        val attempt = scanGeneration.incrementAndGet()
        synchronized(peerLock) {
            discoveredPeers.clear()
            discoveredSeenAt.clear()
        }
        _peers.value = emptyList()
        _error.value = null

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (scanGeneration.get() == attempt) publishScanResult(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                if (scanGeneration.get() == attempt) results.forEach(::publishScanResult)
            }

            override fun onScanFailed(errorCode: Int) {
                if (scanGeneration.get() != attempt) return
                peerPruneJob?.cancel()
                peerPruneJob = null
                AppLog.log(TAG, "LE coded scan failed (code=$errorCode)")
                _error.value = TransportError.ConnectFailed(
                    "Bluetooth LE long-range scan failed (code=$errorCode)",
                )
                _state.value = TransportState.FAILED
            }
        }

        mutex.withLock {
            // Connect/listen/disconnect can invalidate this request while the
            // scan was preparing. Serialize the final platform call with those
            // operations and never start inquiry over an active connection or
            // an incoming-listener session.
            if (scanGeneration.get() != attempt ||
                acceptingIncoming ||
                _state.value == TransportState.CONNECTING ||
                _state.value == TransportState.CONNECTED
            ) return@withLock

            try {
                val filter = ScanFilter.Builder()
                    .setServiceUuid(SERVICE_PARCEL_UUID)
                    .build()
                val settings = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .setLegacy(false)
                    .setPhy(BluetoothDevice.PHY_LE_CODED)
                    .setReportDelay(0L)
                    .build()
                scanCallback = callback
                scanner.startScan(listOf(filter), settings, callback)
                _state.value = TransportState.DISCOVERING
                startPeerPruneJob(attempt)
                AppLog.log(TAG, "LE extended scan started on PHY_LE_CODED")
            } catch (e: SecurityException) {
                scanCallback = null
                val stillMissing = PermissionHelper.missingBluetoothPermissions(context, forDiscovery = true)
                _error.value = if (stillMissing.isNotEmpty()) {
                    TransportError.PermissionDenied(stillMissing)
                } else {
                    TransportError.ConnectFailed("Android denied Bluetooth LE scan: ${e.message}")
                }
                _state.value = if (stillMissing.isNotEmpty()) TransportState.UNAVAILABLE else TransportState.FAILED
            } catch (e: Exception) {
                scanCallback = null
                _error.value = TransportError.ConnectFailed(
                    "Bluetooth LE scan could not start: ${e.javaClass.simpleName}",
                )
                _state.value = TransportState.FAILED
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun publishScanResult(result: ScanResult) {
        val record = result.scanRecord ?: return
        val marker = try { record.getServiceData(SERVICE_PARCEL_UUID) } catch (_: Exception) { null }
            ?: return
        if (!marker.contentEquals(ADVERTISEMENT_MARKER)) return

        val device = result.device ?: return
        val address = try { device.address } catch (_: SecurityException) { return }
        if (!BluetoothAdapter.checkBluetoothAddress(address)) return

        val name = (record.deviceName?.takeIf { it.isNotBlank() } ?: runCatching { device.name }.getOrNull())
            ?.filterNot { it.isISOControl() }
            ?.take(MAX_PEER_NAME_CHARS)
            ?.takeIf { it.isNotBlank() }
            ?: "HamSeda LE"

        val peer = PeerDevice(
            id = address,
            displayName = name,
            transport = TransportType.BLUETOOTH_LE_LONG_RANGE,
        )
        val nowMs = SystemClock.elapsedRealtime()
        synchronized(peerLock) {
            // Expire vanished peers on every sighting, and re-insert so
            // insertion order tracks the latest sighting: the size cap
            // below must evict the stalest peer, never a fresh one.
            pruneStalePeers(discoveredPeers, discoveredSeenAt, nowMs, DISCOVERED_PEER_TTL_MS)
            discoveredPeers.remove(address)
            discoveredPeers[address] = peer
            discoveredSeenAt[address] = nowMs
            while (discoveredPeers.size > MAX_DISCOVERED_PEERS) {
                val iterator = discoveredPeers.entries.iterator()
                if (iterator.hasNext()) {
                    val eldest = iterator.next()
                    iterator.remove()
                    discoveredSeenAt.remove(eldest.key)
                } else break
            }
            _peers.value = discoveredPeers.values.toList()
        }
        AppLog.log(
            TAG,
            "LE coded peer seen (rssi=${result.rssi} dBm)",
        )
    }

    /**
     * Expire discovered peers that have not been seen within the TTL.
     * Scan results also prune on arrival, but when every peer vanishes no
     * further results arrive to trigger that — without this timer the
     * peer list would keep showing ghosts indefinitely.
     */
    private fun startPeerPruneJob(attempt: Long) {
        peerPruneJob?.cancel()
        peerPruneJob = scope.launch {
            while (scanGeneration.get() == attempt) {
                delay(PEER_PRUNE_INTERVAL_MS)
                if (scanGeneration.get() != attempt) return@launch
                val expired = synchronized(peerLock) {
                    val count = pruneStalePeers(
                        discoveredPeers,
                        discoveredSeenAt,
                        SystemClock.elapsedRealtime(),
                        DISCOVERED_PEER_TTL_MS,
                    )
                    if (count > 0) _peers.value = discoveredPeers.values.toList()
                    count
                }
                if (expired > 0) {
                    AppLog.log(TAG, "expiring $expired stale LE discovered peer(s)")
                }
            }
        }
    }

    override suspend fun stopDiscovery() {
        scanGeneration.incrementAndGet()
        peerPruneJob?.cancel()
        peerPruneJob = null
        val callback = scanCallback ?: return
        scanCallback = null
        try {
            adapter?.bluetoothLeScanner?.stopScan(callback)
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
        if (_state.value == TransportState.DISCOVERING) {
            _state.value = TransportState.IDLE
        }
    }

    // ---------------------------------------------------------------- listen

    @SuppressLint("MissingPermission")
    override suspend fun listen() {
        // Idempotent: already listening (setup in flight or advertising).
        // A redundant listen() must not bump the generation and tear down
        // the live listener/advertising a peer may be connecting to.
        if (acceptingIncoming) {
            AppLog.log(TAG, "LE listen ignored: already listening")
            return
        }
        // A redundant listen() must not overwrite a live session's state
        // with a preflight failure below.
        if (_state.value == TransportState.CONNECTED ||
            _state.value == TransportState.CONNECTING
        ) {
            AppLog.log(TAG, "LE listen ignored: state=${_state.value}")
            return
        }
        registerReceiver()
        val missing = (
            PermissionHelper.missingBluetoothPermissions(context, forDiscovery = false) +
                PermissionHelper.missingBluetoothAdvertisePermission(context)
            ).distinct()
        if (missing.isNotEmpty()) {
            _error.value = TransportError.PermissionDenied(missing)
            _state.value = TransportState.FAILED
            return
        }
        if (!longRangeSupported()) {
            _error.value = TransportError.Unsupported("Bluetooth LE long-range transport unavailable")
            _state.value = TransportState.UNAVAILABLE
            return
        }
        val a = adapter
        if (a == null || !runCatching { a.isEnabled }.getOrDefault(false)) {
            _error.value = TransportError.RadioDisabled(TransportType.BLUETOOTH_LE_LONG_RANGE)
            _state.value = TransportState.UNAVAILABLE
            return
        }

        stopDiscovery()
        // Claim the attempt under the mutex, then run the long framework
        // setup (GATT service registration ~5s, advertising start ~8s)
        // WITHOUT holding it: previously disconnect()/reconnect queued
        // behind this mutex for the whole setup. Each created resource is
        // published under a short mutex section guarded by the generation,
        // so a disconnect that lands mid-setup closes what was published
        // and this attempt closes whatever it created afterwards.
        val attempt = mutex.withLock {
            if (acceptingIncoming ||
                _state.value == TransportState.CONNECTED ||
                _state.value == TransportState.CONNECTING
            ) return
            // Invalidate every callback from the previous listener/session
            // before closing its resources. A late GATT callback must never
            // attach itself to the replacement listener.
            val claimed = generation.incrementAndGet()
            acceptingIncoming = true
            releaseResourcesLocked()
            _state.value = TransportState.IDLE
            _error.value = null
            claimed
        }

        var server: BluetoothServerSocket? = null
        var openedGattServer: BluetoothGattServer? = null
        var characteristic: BluetoothGattCharacteristic? = null
        var serviceAdded: CompletableDeferred<Int>? = null
        var advertisingCallbackUsed: AdvertisingSetCallback? = null
        try {
            val createdServer = a.listenUsingL2capChannel()
            server = createdServer
            if (!publishListenResource(attempt) { l2capServer = createdServer }) {
                closeUnpublishedListenResources(server, null, null, null, null)
                return
            }

            val createdGattServer = bluetoothManager?.openGattServer(
                context,
                createServerGattCallback(attempt),
            ) ?: throw IOException("Bluetooth GATT server could not be opened")
            openedGattServer = createdGattServer

            val createdCharacteristic = BluetoothGattCharacteristic(
                PSM_CHARACTERISTIC_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ,
            ).apply {
                value = LongRangeRadioPolicy.encodeLePsm(createdServer.psm)
            }
            characteristic = createdCharacteristic
            val service = BluetoothGattService(
                SERVICE_UUID,
                BluetoothGattService.SERVICE_TYPE_PRIMARY,
            ).apply {
                addCharacteristic(createdCharacteristic)
            }
            val waiter = CompletableDeferred<Int>()
            serviceAdded = waiter
            if (!publishListenResource(attempt) {
                    gattServer = createdGattServer
                    psmCharacteristic = createdCharacteristic
                    serviceAddedWaiter = waiter
                }
            ) {
                closeUnpublishedListenResources(
                    server, openedGattServer, characteristic, serviceAdded, null,
                )
                return
            }
            check(createdGattServer.addService(service)) {
                "GATT service registration was rejected"
            }
            val serviceStatus = try {
                withTimeout(SERVICE_SETUP_TIMEOUT_MS) { waiter.await() }
            } catch (e: TimeoutCancellationException) {
                // A setup timeout is a listen failure, not caller
                // cancellation: do not let it escape as CancellationException
                // and cancel the caller's job.
                throw IOException("GATT service registration timed out")
            }
            if (serviceStatus != BluetoothGatt.GATT_SUCCESS) {
                throw IOException("GATT service registration failed (status=$serviceStatus)")
            }

            advertisingCallbackUsed = startCodedAdvertising(a, attempt)

            val ready = mutex.withLock {
                if (generation.get() != attempt || !acceptingIncoming) {
                    false
                } else {
                    startAcceptThread(createdServer, attempt)
                    _discoverable.value = true
                    true
                }
            }
            if (!ready) {
                closeUnpublishedListenResources(
                    server, openedGattServer, characteristic, serviceAdded,
                    advertisingCallbackUsed,
                )
                return
            }
            AppLog.log(TAG, "LE long-range listener ready (coded advertising, secure L2CAP CoC, requested S=8)")
        } catch (e: CancellationException) {
            // If this attempt was superseded (disconnect/reconnect bumped
            // the generation), only its own resources are closed; the newer
            // attempt's state and resources are never touched.
            if (generation.get() == attempt) {
                mutex.withLock {
                    if (generation.get() == attempt) {
                        generation.incrementAndGet()
                        acceptingIncoming = false
                        releaseResourcesLocked()
                    }
                }
            } else {
                closeUnpublishedListenResources(
                    server, openedGattServer, characteristic, serviceAdded,
                    advertisingCallbackUsed,
                )
            }
            throw e
        } catch (e: Exception) {
            if (generation.get() == attempt) {
                mutex.withLock {
                    if (generation.get() == attempt) {
                        generation.incrementAndGet()
                        acceptingIncoming = false
                        AppLog.log(TAG, "LE long-range listen failed: ${e.javaClass.simpleName}: ${e.message}")
                        releaseResourcesLocked()
                        _error.value = TransportError.ConnectFailed(
                            "Bluetooth LE long-range listen failed: ${e.message ?: e.javaClass.simpleName}",
                        )
                        _state.value = TransportState.FAILED
                    }
                }
            } else {
                AppLog.log(TAG, "LE listen setup superseded; closing its own resources")
                closeUnpublishedListenResources(
                    server, openedGattServer, characteristic, serviceAdded,
                    advertisingCallbackUsed,
                )
            }
        }
    }

    /**
     * Publish a listen-setup resource under the mutex only while [attempt]
     * is still current. Returns false when superseded; the caller then
     * closes the resource it created instead of leaking it.
     */
    private suspend fun publishListenResource(attempt: Long, publish: () -> Unit): Boolean =
        mutex.withLock {
            if (generation.get() != attempt || !acceptingIncoming) {
                false
            } else {
                publish()
                true
            }
        }

    /**
     * Close resources created by a superseded listen attempt. Identity
     * checks ensure a newer attempt's published resources are never closed
     * or cleared by the stale attempt.
     */
    @SuppressLint("MissingPermission")
    private fun closeUnpublishedListenResources(
        server: BluetoothServerSocket?,
        gattServerToClose: BluetoothGattServer?,
        characteristic: BluetoothGattCharacteristic?,
        waiter: CompletableDeferred<Int>?,
        advertisingCallbackToStop: AdvertisingSetCallback?,
    ) {
        if (server != null) {
            if (l2capServer === server) l2capServer = null
            try { server.close() } catch (_: IOException) {}
        }
        if (gattServerToClose != null) {
            if (gattServer === gattServerToClose) gattServer = null
            try { gattServerToClose.close() } catch (_: Exception) {}
        }
        if (characteristic != null && psmCharacteristic === characteristic) {
            psmCharacteristic = null
        }
        if (waiter != null && serviceAddedWaiter === waiter) {
            serviceAddedWaiter = null
        }
        if (advertisingCallbackToStop != null) {
            if (advertisingCallback === advertisingCallbackToStop) {
                advertisingCallback = null
            }
            try {
                adapter?.bluetoothLeAdvertiser?.stopAdvertisingSet(advertisingCallbackToStop)
            } catch (_: Exception) {}
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun startCodedAdvertising(
        a: BluetoothAdapter,
        expectedGeneration: Long,
    ): AdvertisingSetCallback {
        val advertiser = a.bluetoothLeAdvertiser ?: throw IOException("Bluetooth LE advertiser unavailable")
        val callbackReady = CompletableDeferred<Unit>()
        val callback = object : AdvertisingSetCallback() {
            override fun onAdvertisingSetStarted(
                set: AdvertisingSet?,
                txPower: Int,
                status: Int,
            ) {
                if (generation.get() != expectedGeneration) {
                    try { set?.let { advertiser.stopAdvertisingSet(this) } } catch (_: Exception) {}
                    callbackReady.completeExceptionally(IOException("advertising attempt superseded"))
                    return
                }
                if (status == ADVERTISE_SUCCESS && set != null) {
                    callbackReady.complete(Unit)
                    AppLog.log(TAG, "LE coded extended advertising started (txPower=$txPower dBm)")
                } else {
                    callbackReady.completeExceptionally(IOException("LE coded advertising failed (status=$status)"))
                }
            }
        }
        // Publish under the mutex only while this attempt is current, so a
        // superseded attempt cannot overwrite the replacement listener's
        // callback (which teardown would then stop instead of its own).
        // The await below runs outside the mutex; teardown completes the
        // waiter exceptionally so a superseded attempt aborts promptly
        // instead of waiting out the advertising timeout.
        val published = publishListenResource(expectedGeneration) {
            advertisingCallback = callback
            advertisingWaiter = callbackReady
        }
        if (!published) throw IOException("advertising attempt superseded")

        val parameters = AdvertisingSetParameters.Builder()
            .setConnectable(true)
            .setScannable(false)
            .setLegacyMode(false)
            .setPrimaryPhy(BluetoothDevice.PHY_LE_CODED)
            .setSecondaryPhy(BluetoothDevice.PHY_LE_CODED)
            .setInterval(AdvertisingSetParameters.INTERVAL_HIGH)
            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(SERVICE_PARCEL_UUID)
            .addServiceData(SERVICE_PARCEL_UUID, ADVERTISEMENT_MARKER)
            .setIncludeTxPowerLevel(true)
            .build()

        try {
            advertiser.startAdvertisingSet(parameters, data, null, null, null, 0, 0, callback)
            try {
                withTimeout(ADVERTISING_START_TIMEOUT_MS) { callbackReady.await() }
            } catch (e: TimeoutCancellationException) {
                throw IOException("LE coded advertising start timed out")
            }
        } catch (e: Exception) {
            // A set that started (or starts late) for a failed/superseded
            // attempt must not keep advertising: stop by callback identity
            // and clear the field only if it is still ours. The started
            // callback also stops itself when the generation has moved on.
            if (advertisingCallback === callback) advertisingCallback = null
            try { advertiser.stopAdvertisingSet(callback) } catch (_: Exception) {}
            throw e
        } finally {
            if (advertisingWaiter === callbackReady) advertisingWaiter = null
        }
        return callback
    }

    @SuppressLint("MissingPermission")
    private fun startAcceptThread(server: BluetoothServerSocket, expectedGeneration: Long) {
        acceptThread?.interrupt()
        acceptThread = Thread({
            try {
                while (generation.get() == expectedGeneration && l2capServer === server) {
                    val socket = server.accept()
                    val expectedAddress = try { gattPeerDevice?.address } catch (_: SecurityException) { null }
                    val actualAddress = try { socket.remoteDevice.address } catch (_: SecurityException) { null }
                    if (expectedAddress.isNullOrBlank() ||
                        !expectedAddress.equals(actualAddress, ignoreCase = true)
                    ) {
                        AppLog.log(TAG, "discarding LE CoC socket without matching GATT control peer")
                        try { socket.close() } catch (_: IOException) {}
                        continue
                    }
                    scope.launch { onSocketReady(socket, expectedGeneration, incoming = true) }
                    return@Thread
                }
            } catch (e: IOException) {
                if (generation.get() == expectedGeneration) {
                    failAttempt(expectedGeneration, "Bluetooth LE accept failed: ${e.message}")
                }
            } catch (e: SecurityException) {
                if (generation.get() == expectedGeneration) {
                    failAttempt(expectedGeneration, "Bluetooth LE accept permission denied")
                }
            } finally {
                if (l2capServer === server) {
                    l2capServer = null
                    try { server.close() } catch (_: IOException) {}
                }
                if (acceptThread === Thread.currentThread()) acceptThread = null
            }
        }, "HamSeda-LeCocAccept").apply {
            isDaemon = true
            start()
        }
    }

    // ---------------------------------------------------------------- connect

    @SuppressLint("MissingPermission")
    override suspend fun connect(peer: PeerDevice) {
        if (_state.value == TransportState.CONNECTED ||
            _state.value == TransportState.CONNECTING
        ) {
            AppLog.log(TAG, "LE connect ignored: state=${_state.value}")
            return
        }
        registerReceiver()
        val missing = PermissionHelper.missingBluetoothPermissions(context, forDiscovery = false)
        if (missing.isNotEmpty()) {
            _error.value = TransportError.PermissionDenied(missing)
            _state.value = TransportState.FAILED
            return
        }
        if (!longRangeSupported()) {
            _error.value = TransportError.Unsupported("Bluetooth LE Coded PHY unavailable")
            _state.value = TransportState.UNAVAILABLE
            return
        }
        val a = adapter
        if (a == null || !runCatching { a.isEnabled }.getOrDefault(false)) {
            _error.value = TransportError.RadioDisabled(TransportType.BLUETOOTH_LE_LONG_RANGE)
            _state.value = TransportState.UNAVAILABLE
            return
        }

        stopDiscovery()
        mutex.withLock {
            if (_state.value == TransportState.CONNECTED ||
                _state.value == TransportState.CONNECTING
            ) return
            // Invalidate the previous listener/attempt before releasing its
            // callbacks and sockets. This closes the window where stale GATT
            // events could act on a newly started outgoing connection.
            val attempt = generation.incrementAndGet()
            acceptingIncoming = false
            releaseResourcesLocked()
            _state.value = TransportState.CONNECTING
            _error.value = null

            val device = try {
                a.getRemoteDevice(peer.id)
            } catch (_: IllegalArgumentException) {
                generation.incrementAndGet()
                _error.value = TransportError.PeerNotFound("invalid Bluetooth LE device address")
                _state.value = TransportState.FAILED
                return
            }

            try {
                val gatt = device.connectGatt(
                    context,
                    false,
                    createClientGattCallback(device, attempt),
                    BluetoothDevice.TRANSPORT_LE,
                ) ?: throw IOException("Bluetooth LE GATT connection could not start")
                clientGatt = gatt
                connectWatchdog?.cancel()
                connectWatchdog = scope.launch {
                    delay(Protocol.CONNECT_TIMEOUT_MS.toLong())
                    if (generation.get() == attempt && _state.value == TransportState.CONNECTING) {
                        failAttempt(attempt, "Bluetooth LE setup timed out")
                    }
                }
                AppLog.log(TAG, "connecting GATT control channel to LE long-range peer")
            } catch (e: SecurityException) {
                if (generation.get() == attempt) generation.incrementAndGet()
                acceptingIncoming = false
                releaseResourcesLocked()
                _error.value = TransportError.PermissionDenied(
                    PermissionHelper.missingBluetoothPermissions(context, forDiscovery = false),
                )
                _state.value = TransportState.FAILED
            } catch (e: Exception) {
                if (generation.get() == attempt) generation.incrementAndGet()
                acceptingIncoming = false
                releaseResourcesLocked()
                _error.value = TransportError.ConnectFailed("Bluetooth LE GATT connect failed: ${e.message}")
                _state.value = TransportState.FAILED
            }
        }
    }

    private fun createClientGattCallback(
        device: BluetoothDevice,
        expectedGeneration: Long,
    ): BluetoothGattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (!isCurrentLeConnectionAttempt(expectedGeneration, generation.get(), _state.value)) {
                try { gatt.close() } catch (_: Exception) {}
                return
            }
            if (clientGatt != null && clientGatt !== gatt) {
                try { gatt.close() } catch (_: Exception) {}
                return
            }
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                clientGatt = gatt
                gattPeerDevice = device
                try {
                    gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                    gatt.setPreferredPhy(
                        BluetoothDevice.PHY_LE_CODED_MASK,
                        BluetoothDevice.PHY_LE_CODED_MASK,
                        BluetoothDevice.PHY_OPTION_S8,
                    )
                } catch (e: SecurityException) {
                    failAttempt(expectedGeneration, "Bluetooth LE PHY preference was denied")
                    return
                } catch (e: Exception) {
                    AppLog.log(TAG, "LE PHY S=8 request failed: ${e.javaClass.simpleName}")
                }
                if (!gatt.discoverServices()) {
                    failAttempt(expectedGeneration, "Bluetooth LE GATT service discovery could not start")
                } else {
                    AppLog.log(TAG, "GATT connected; requested LE Coded PHY S=8 and discovering PSM service")
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                onGattDisconnected(gatt, expectedGeneration, status)
            } else if (status != BluetoothGatt.GATT_SUCCESS) {
                failAttempt(expectedGeneration, "Bluetooth LE GATT connection failed (status=$status)")
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (!isCurrentLeConnectionAttempt(expectedGeneration, generation.get(), _state.value) ||
                clientGatt !== gatt
            ) {
                if (clientGatt !== gatt) try { gatt.close() } catch (_: Exception) {}
                return
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failAttempt(expectedGeneration, "Bluetooth LE service discovery failed (status=$status)")
                return
            }
            val characteristic = gatt.getService(SERVICE_UUID)
                ?.getCharacteristic(PSM_CHARACTERISTIC_UUID)
            if (characteristic == null) {
                failAttempt(expectedGeneration, "peer does not expose the HamSeda LE PSM service")
                return
            }
            if (!gatt.readCharacteristic(characteristic)) {
                failAttempt(expectedGeneration, "Bluetooth LE PSM read could not start")
            }
        }

        @Deprecated("Android 13 dispatches the value-bearing overload")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            handlePsmRead(gatt, device, expectedGeneration, characteristic.uuid, characteristic.value, status)
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            handlePsmRead(gatt, device, expectedGeneration, characteristic.uuid, value, status)
        }

        override fun onPhyUpdate(gatt: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            if (generation.get() == expectedGeneration) {
                logNegotiatedPhy("central", txPhy, rxPhy, status)
            }
        }
    }

    private fun handlePsmRead(
        gatt: BluetoothGatt,
        device: BluetoothDevice,
        expectedGeneration: Long,
        characteristicUuid: UUID,
        value: ByteArray?,
        status: Int,
    ) {
        if (!isCurrentLeConnectionAttempt(expectedGeneration, generation.get(), _state.value) ||
            clientGatt !== gatt || characteristicUuid != PSM_CHARACTERISTIC_UUID
        ) {
            if (clientGatt !== gatt) try { gatt.close() } catch (_: Exception) {}
            return
        }
        if (status != BluetoothGatt.GATT_SUCCESS) {
            failAttempt(expectedGeneration, "Bluetooth LE PSM read failed (status=$status)")
            return
        }
        val psm = LongRangeRadioPolicy.decodeLePsm(value)
        if (psm == null) {
            failAttempt(expectedGeneration, "peer advertised an invalid LE L2CAP PSM")
            return
        }
        connectL2cap(device, psm, expectedGeneration)
    }

    @SuppressLint("MissingPermission")
    private fun connectL2cap(device: BluetoothDevice, psm: Int, expectedGeneration: Long) {
        scope.launch(Dispatchers.IO) {
            var socket: BluetoothSocket? = null
            var watchdog: Job? = null
            try {
                val attemptSocket = device.createL2capChannel(psm)
                socket = attemptSocket
                pendingClientSocket.set(attemptSocket)
                if (!isCurrentLeConnectionAttempt(
                        expectedGeneration,
                        generation.get(),
                        _state.value,
                    )
                ) {
                    pendingClientSocket.compareAndSet(attemptSocket, null)
                    try { attemptSocket.close() } catch (_: IOException) {}
                    return@launch
                }
                // Start the deadline only after the actual socket is stored.
                // The old watchdog could fire before socket creation, miss the
                // pending connect entirely, and allow a blocking connect() to
                // outlive its timeout. Compare-and-set also prevents an old
                // watchdog from ever closing a replacement attempt's socket.
                watchdog = scope.launch {
                    delay(Protocol.CONNECT_TIMEOUT_MS.toLong())
                    if (pendingClientSocket.compareAndSet(attemptSocket, null)) {
                        AppLog.log(TAG, "LE CoC connect timed out; closing its exact pending socket")
                        try { attemptSocket.close() } catch (_: IOException) {}
                    }
                }
                attemptSocket.connect()
                watchdog.cancel()
                pendingClientSocket.compareAndSet(attemptSocket, null)
                if (!attemptSocket.isConnected ||
                    !isCurrentLeConnectionAttempt(expectedGeneration, generation.get(), _state.value)
                ) {
                    throw IOException("LE CoC connection did not remain active")
                }
                AppLog.log(TAG, "secure LE L2CAP CoC established")
                onSocketReady(attemptSocket, expectedGeneration)
                socket = null
            } catch (e: CancellationException) {
                watchdog?.cancel()
                socket?.let {
                    pendingClientSocket.compareAndSet(it, null)
                    try { it.close() } catch (_: IOException) {}
                }
                throw e
            } catch (e: Exception) {
                watchdog?.cancel()
                socket?.let {
                    pendingClientSocket.compareAndSet(it, null)
                    try { it.close() } catch (_: IOException) {}
                }
                failAttempt(
                    expectedGeneration,
                    "secure LE L2CAP connect failed: ${e.message ?: e.javaClass.simpleName}",
                )
            } finally {
                watchdog?.cancel()
            }
        }
    }

    // --------------------------------------------------------------- GATT server

    private fun createServerGattCallback(expectedGeneration: Long): BluetoothGattServerCallback =
        object : BluetoothGattServerCallback() {
            override fun onServiceAdded(status: Int, service: BluetoothGattService) {
                if (generation.get() == expectedGeneration &&
                    gattServer != null &&
                    service.uuid == SERVICE_UUID
                ) {
                    serviceAddedWaiter?.complete(status)
                }
            }

            @SuppressLint("MissingPermission")
            override fun onConnectionStateChange(
                device: BluetoothDevice,
                status: Int,
                newState: Int,
            ) {
                if (generation.get() != expectedGeneration || gattServer == null) {
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        try { gattServer?.cancelConnection(device) } catch (_: Exception) {}
                    }
                    return
                }

                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    if (!acceptingIncoming) {
                        AppLog.log(TAG, "rejecting LE GATT peer outside an active listen window")
                        try { gattServer?.cancelConnection(device) } catch (_: Exception) {}
                        return
                    }
                    // One unauthenticated peer may hold the pending slot,
                    // but only until its setup deadline: a peer that never
                    // reads the PSM / opens the CoC is evicted by the timer
                    // (see expirePendingGattPeer) instead of locking the
                    // listener against the legitimate peer forever.
                    val alreadyEstablished = framed != null &&
                        gattPeerDevice?.address?.equals(device.address, ignoreCase = true) == true
                    if (!alreadyEstablished) {
                        when (val claim = pendingPeerGate.tryClaim(
                            device.address,
                            SystemClock.elapsedRealtime(),
                        )) {
                            is PendingPeerGate.Claim.Accepted -> {
                                gattPeerDevice = device
                                armPendingPeerTimer(device, claim.deadlineMs, expectedGeneration)
                            }
                            PendingPeerGate.Claim.RejectedOccupied -> {
                                AppLog.log(TAG, "rejecting second GATT peer while a one-to-one session is pending")
                                try { gattServer?.cancelConnection(device) } catch (_: Exception) {}
                                return
                            }
                            PendingPeerGate.Claim.RejectedCooldown -> {
                                AppLog.log(TAG, "rejecting GATT peer in stall cooldown")
                                try { gattServer?.cancelConnection(device) } catch (_: Exception) {}
                                return
                            }
                        }
                    }
                    try {
                        gattServer?.setPreferredPhy(
                            device,
                            BluetoothDevice.PHY_LE_CODED_MASK,
                            BluetoothDevice.PHY_LE_CODED_MASK,
                            BluetoothDevice.PHY_OPTION_S8,
                        )
                    } catch (e: Exception) {
                        AppLog.log(TAG, "peripheral LE PHY S=8 request failed: ${e.javaClass.simpleName}")
                    }
                    AppLog.log(TAG, "GATT control peer connected; requested LE Coded PHY S=8")
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    val wasPeer = gattPeerDevice?.address?.equals(device.address, ignoreCase = true) == true
                    if (wasPeer) {
                        val current = framed
                        if (current != null) {
                            gattPeerDevice = null
                            scope.launch {
                                handleLost("Bluetooth LE GATT control link disconnected", current)
                            }
                        } else {
                            // A pending peer that disconnects before CoC setup
                            // only frees its slot. It must not kill the
                            // listener: previously any nearby device could
                            // connect GATT, disconnect, and take the whole
                            // incoming listener down with it.
                            gattPeerDevice = null
                            pendingPeerTimer?.cancel()
                            pendingPeerTimer = null
                            pendingPeerGate.release(
                                device.address,
                                SystemClock.elapsedRealtime(),
                                countAsStall = acceptingIncoming,
                            )
                            AppLog.log(TAG, "pending LE GATT peer disconnected; listener stays up")
                        }
                    }
                }
            }

            @SuppressLint("MissingPermission")
            override fun onCharacteristicReadRequest(
                device: BluetoothDevice,
                requestId: Int,
                offset: Int,
                characteristic: BluetoothGattCharacteristic,
            ) {
                val server = gattServer
                if (generation.get() != expectedGeneration ||
                    !acceptingIncoming ||
                    server == null ||
                    characteristic.uuid != PSM_CHARACTERISTIC_UUID ||
                    gattPeerDevice?.address?.equals(device.address, ignoreCase = true) != true
                ) {
                    server?.sendResponse(
                        device,
                        requestId,
                        BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED,
                        offset,
                        null,
                    )
                    return
                }
                val value = psmCharacteristic?.value
                if (value == null || offset > value.size) {
                    server.sendResponse(
                        device,
                        requestId,
                        BluetoothGatt.GATT_INVALID_OFFSET,
                        offset,
                        null,
                    )
                    return
                }
                server.sendResponse(
                    device,
                    requestId,
                    BluetoothGatt.GATT_SUCCESS,
                    offset,
                    value.copyOfRange(offset, value.size),
                )
                if (offset == 0) {
                    pendingPeerGate.recordProgress(
                        device.address,
                        SystemClock.elapsedRealtime(),
                    )?.let { newDeadline ->
                        armPendingPeerTimer(device, newDeadline, expectedGeneration)
                    }
                }
            }

            override fun onPhyUpdate(device: BluetoothDevice, txPhy: Int, rxPhy: Int, status: Int) {
                if (generation.get() == expectedGeneration) {
                    logNegotiatedPhy("peripheral", txPhy, rxPhy, status)
                }
            }
        }

    /** (Re)arm the eviction timer for the pending GATT peer's deadline. */
    private fun armPendingPeerTimer(
        device: BluetoothDevice,
        deadlineMs: Long,
        expectedGeneration: Long,
    ) {
        pendingPeerTimer?.cancel()
        val delayMs = (deadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
        pendingPeerTimer = scope.launch {
            delay(delayMs)
            expirePendingGattPeer(device, expectedGeneration)
        }
    }

    /**
     * Evict a pending GATT peer that did not finish CoC setup by its
     * deadline. Only the slot is freed and that peer disconnected — the
     * GATT server, advertising, and CoC listener stay up so the legitimate
     * peer can connect next.
     */
    @SuppressLint("MissingPermission")
    private fun expirePendingGattPeer(device: BluetoothDevice, expectedGeneration: Long) {
        if (generation.get() != expectedGeneration || framed != null) return
        val expired = pendingPeerGate.expireIfDue(SystemClock.elapsedRealtime()) ?: return
        if (!expired.equals(device.address, ignoreCase = true)) return
        if (gattPeerDevice?.address?.equals(device.address, ignoreCase = true) == true) {
            gattPeerDevice = null
        }
        AppLog.log(
            TAG,
            "pending LE GATT peer did not finish CoC setup in time; " +
                "evicting it and keeping the listener up",
        )
        try { gattServer?.cancelConnection(device) } catch (_: Exception) {}
    }

    private fun logNegotiatedPhy(role: String, txPhy: Int, rxPhy: Int, status: Int) {
        val tx = if (txPhy == BluetoothDevice.PHY_LE_CODED) "LE_CODED" else txPhy.toString()
        val rx = if (rxPhy == BluetoothDevice.PHY_LE_CODED) "LE_CODED" else rxPhy.toString()
        AppLog.log(TAG, "LE PHY update ($role): tx=$tx, rx=$rx, status=$status; S=8 was requested")
    }

    // --------------------------------------------------------------- socket I/O

    private suspend fun onSocketReady(
        socket: BluetoothSocket,
        expectedGeneration: Long,
        incoming: Boolean = false,
    ) {
        mutex.withLock {
            val currentAttempt = if (incoming) {
                generation.get() == expectedGeneration &&
                    acceptingIncoming &&
                    _state.value == TransportState.IDLE
            } else {
                isCurrentLeConnectionAttempt(expectedGeneration, generation.get(), _state.value)
            }
            if (!currentAttempt || _state.value == TransportState.CONNECTED) {
                try { socket.close() } catch (_: IOException) {}
                return@withLock
            }
            if (incoming) {
                val expectedAddress = gattPeerDevice?.address
                val actualAddress = try { socket.remoteDevice.address } catch (_: SecurityException) { null }
                if (expectedAddress.isNullOrBlank() ||
                    !expectedAddress.equals(actualAddress, ignoreCase = true)
                ) {
                    try { socket.close() } catch (_: IOException) {}
                    AppLog.log(TAG, "discarding stale or mismatched incoming LE CoC socket")
                    return@withLock
                }
                acceptingIncoming = false
            }

            // Session established: the pending-peer deadline no longer
            // applies (gattPeerDevice stays for control-link liveness).
            pendingPeerGate.clear()
            pendingPeerTimer?.cancel()
            pendingPeerTimer = null
            closeSocketLocked()
            l2capSocket = socket
            val sourceRef = AtomicReference<FramedSocket?>()
            val source = FramedSocket.fromStreams(socket.inputStream, socket.outputStream) {
                sourceRef.get()?.let { current ->
                    scope.launch { handleLost("LE CoC socket closed", current) }
                }
            }
            sourceRef.set(source)
            framed = source
            connectWatchdog?.cancel()
            connectWatchdog = null
            _state.value = TransportState.CONNECTED
            _error.value = null
            _discoverable.value = false
            stopAdvertisingLocked()
            closeL2capListenerLocked()
            startReader(source, expectedGeneration, Protocol.TRANSPORT_IDLE_TIMEOUT_MS)
            AppLog.log(TAG, "LE CoC stream ready; secure HamSeda handshake may begin")
        }
    }

    override fun isReaderActive(source: FramedSocket, generation: Long): Boolean =
        framed === source &&
            this.generation.get() == generation &&
            _state.value == TransportState.CONNECTED

    override suspend fun onFrame(source: FramedSocket, generation: Long, frame: ByteArray): Boolean {
        if (!isReaderActive(source, generation)) {
            discardStaleFrame(frame)
            return false
        }
        incomingMutable.emit(frame)
        return true
    }

    override suspend fun onClosed(source: FramedSocket, generation: Long) {
        handleLost("peer closed the LE CoC stream", source)
    }

    override suspend fun onReadError(reason: String, source: FramedSocket, generation: Long) {
        handleLost(reason, source)
    }

    override suspend fun sendFrame(frameBytes: ByteArray) {
        sendFrames(listOf(frameBytes))
    }

    override suspend fun sendFrames(frames: List<ByteArray>) {
        if (frames.isEmpty()) return
        val (current, writeGeneration) = mutex.withLock { framed to generation.get() }
        val source = current
            ?: throw IOException("Bluetooth LE long-range transport is not connected")
        // Progress-aware stall watchdog. The old watchdog fired purely on
        // elapsed time since the write started and checked only socket
        // identity, so a batch still progressing on the slow Coded PHY — or
        // one that completed in the instant the deadline expired — could
        // tear down a healthy connection. Frames are written one by one
        // (identical length-prefixed wire envelopes) so each completed
        // frame records progress; the watchdog fires only when nothing has
        // progressed for the whole stall window, this exact generation and
        // socket are still current, and the write has not already finished.
        val guard = WriteStallGuard(System.nanoTime())
        val watchdog = scope.launch {
            while (true) {
                delay(
                    guard.msUntilStallDeadline(
                        System.nanoTime(),
                        LE_WRITE_STALL_TIMEOUT_MS,
                        lastWriteProgressNanos,
                    ),
                )
                if (guard.tryFire(
                        nowNanos = System.nanoTime(),
                        stallTimeoutMs = LE_WRITE_STALL_TIMEOUT_MS,
                        generationMatches = generation.get() == writeGeneration,
                        socketMatches = framed === source,
                        externalLastProgressNanos = lastWriteProgressNanos,
                    )
                ) {
                    AppLog.log(TAG, "LE CoC write stalled with no progress; closing the exact active stream")
                    handleLost("Bluetooth LE CoC send stalled", source)
                    return@launch
                }
                if (guard.didFire || generation.get() != writeGeneration || framed !== source) {
                    return@launch
                }
                // Progress was recorded after this watchdog was armed; loop
                // and re-check at the extended deadline.
            }
        }
        try {
            withContext(Dispatchers.IO) {
                for (frame in frames) {
                    source.writeFrame(frame)
                    val now = System.nanoTime()
                    guard.recordProgress(now)
                    lastWriteProgressNanos = now
                }
            }
            // If the watchdog won concurrently with the write returning, the
            // link is already being torn down and the batch must not be
            // reported as delivered.
            if (!guard.tryFinish()) {
                throw IOException("Bluetooth LE CoC write exceeded its stall deadline")
            }
        } catch (e: CancellationException) {
            if (guard.tryFinish()) {
                scope.launch { handleLost("LE CoC write cancelled", source) }
            }
            throw e
        } catch (e: IOException) {
            if (guard.tryFinish()) {
                scope.launch { handleLost(e.message ?: "LE CoC write failed", source) }
            }
            throw e
        } finally {
            watchdog.cancel()
        }
    }

    private suspend fun handleLost(reason: String, source: FramedSocket) {
        mutex.withLock {
            if (framed !== source) return@withLock
            AppLog.log(TAG, "LE long-range connection lost: $reason")
            // Invalidate callbacks before releasing GATT/CoC resources. GATT
            // may dispatch a final disconnect/service event during close().
            generation.incrementAndGet()
            acceptingIncoming = false
            closeSessionResourcesLocked()
            _error.value = TransportError.ConnectionLost(reason)
            _state.value = TransportState.IDLE
        }
    }

    private fun failAttempt(expectedGeneration: Long, reason: String) {
        scope.launch {
            mutex.withLock {
                val incomingSetup = acceptingIncoming && _state.value == TransportState.IDLE
                if (generation.get() != expectedGeneration ||
                    (!isCurrentLeConnectionAttempt(expectedGeneration, generation.get(), _state.value) &&
                        !incomingSetup)
                ) return@withLock
                AppLog.log(TAG, "LE long-range attempt failed: $reason")
                // A failed attempt must become stale immediately; otherwise a
                // late GATT read or connect callback can revive it as CONNECTED.
                generation.incrementAndGet()
                acceptingIncoming = false
                closeSessionResourcesLocked()
                _error.value = TransportError.ConnectFailed(reason)
                _state.value = TransportState.FAILED
            }
        }
    }

    private fun onGattDisconnected(gatt: BluetoothGatt, expectedGeneration: Long, status: Int) {
        scope.launch {
            mutex.withLock {
                if (generation.get() != expectedGeneration || clientGatt !== gatt) {
                    if (clientGatt !== gatt) try { gatt.close() } catch (_: Exception) {}
                    return@withLock
                }
                val current = framed
                // Invalidate the GATT callback before closeSessionResourcesLocked
                // closes the peer and may dispatch another state callback.
                generation.incrementAndGet()
                acceptingIncoming = false
                clientGatt = null
                try { gatt.close() } catch (_: Exception) {}
                closeSessionResourcesLocked()
                if (current != null) {
                    _error.value = TransportError.ConnectionLost(
                        "Bluetooth LE GATT control connection ended (status=$status)",
                    )
                    _state.value = TransportState.IDLE
                } else if (_state.value == TransportState.CONNECTING) {
                    _error.value = TransportError.ConnectFailed(
                        "Bluetooth LE GATT connection ended before CoC setup (status=$status)",
                    )
                    _state.value = TransportState.FAILED
                }
            }
        }
    }

    // --------------------------------------------------------------- teardown

    private fun closeSocketLocked() {
        val old = framed
        framed = null
        cancelReader()
        old?.close()
        try { l2capSocket?.close() } catch (_: IOException) {}
        l2capSocket = null
    }

    private fun closeL2capListenerLocked() {
        acceptThread?.interrupt()
        acceptThread = null
        try { l2capServer?.close() } catch (_: IOException) {}
        l2capServer = null
    }

    private fun stopAdvertisingLocked() {
        val callback = advertisingCallback
        advertisingCallback = null
        // Wake a listen() still awaiting the advertising callback so the
        // superseded attempt aborts now instead of at its timeout. A no-op
        // when advertising already started (waiter completed normally).
        advertisingWaiter?.completeExceptionally(
            IOException("advertising attempt superseded"),
        )
        advertisingWaiter = null
        try {
            if (callback != null) adapter?.bluetoothLeAdvertiser?.stopAdvertisingSet(callback)
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
        _discoverable.value = false
    }

    private fun closeGattLocked() {
        try { clientGatt?.disconnect() } catch (_: Exception) {}
        try { clientGatt?.close() } catch (_: Exception) {}
        clientGatt = null
        try { gattServer?.close() } catch (_: Exception) {}
        gattServer = null
        gattPeerDevice = null
        psmCharacteristic = null
        // Wake a listen() still awaiting service registration (see
        // stopAdvertisingLocked); a no-op once registration completed.
        serviceAddedWaiter?.completeExceptionally(
            IOException("GATT listen attempt superseded"),
        )
        serviceAddedWaiter = null
        pendingPeerGate.clear()
        pendingPeerTimer?.cancel()
        pendingPeerTimer = null
    }

    private fun closeSessionResourcesLocked() {
        closeSocketLocked()
        closeL2capListenerLocked()
        stopAdvertisingLocked()
        connectWatchdog?.cancel()
        connectWatchdog = null
        pendingClientSocket.getAndSet(null)?.let {
            try { it.close() } catch (_: IOException) {}
        }
        closeGattLocked()
    }

    private fun releaseResourcesLocked() {
        scanGeneration.incrementAndGet()
        peerPruneJob?.cancel()
        peerPruneJob = null
        val callback = scanCallback
        scanCallback = null
        try {
            if (callback != null) adapter?.bluetoothLeScanner?.stopScan(callback)
        } catch (_: Exception) {
        }
        closeSessionResourcesLocked()
        _discoverable.value = false
    }

    override suspend fun disconnect() {
        // Invalidate callbacks before waiting for the mutex so no GATT/CoC
        // event can install a socket while teardown is queued. The mutex is
        // now only held for short claim/publish sections, so this returns
        // promptly even during listen setup.
        generation.incrementAndGet()
        acceptingIncoming = false
        pendingPeerTimer?.cancel()
        pendingPeerTimer = null
        pendingPeerGate.clear()
        pendingClientSocket.get()?.let { try { it.close() } catch (_: IOException) {} }
        scanGeneration.incrementAndGet()
        peerPruneJob?.cancel()
        peerPruneJob = null
        val callback = scanCallback
        scanCallback = null
        try {
            if (callback != null) adapter?.bluetoothLeScanner?.stopScan(callback)
        } catch (_: Exception) {
        }
        mutex.withLock {
            generation.incrementAndGet()
            acceptingIncoming = false
            releaseResourcesLocked()
            _state.value = TransportState.IDLE
            _error.value = null
            _peers.value = emptyList()
            synchronized(peerLock) {
                discoveredPeers.clear()
                discoveredSeenAt.clear()
            }
        }
    }

    override fun noteUnauthenticatedPeerFailure() {
        val address = gattPeerDevice?.address ?: try {
            l2capSocket?.remoteDevice?.address
        } catch (_: SecurityException) {
            null
        } ?: return
        pendingPeerGate.recordStallFor(address, SystemClock.elapsedRealtime())
        AppLog.log(TAG, "recorded unauthenticated peer failure toward gate cooldown")
    }

    override fun close() {
        scope.launch { disconnect() }.invokeOnCompletion {
            unregisterReceiver()
            scope.cancel()
        }
    }

    companion object {
        private const val TAG = "HamSedaBluetoothLE"
        private const val MAX_DISCOVERED_PEERS = 128
        private const val MAX_PEER_NAME_CHARS = 64

        /** Discovered peers expire after two minutes without a fresh sighting. */
        const val DISCOVERED_PEER_TTL_MS = 120_000L
        private const val PEER_PRUNE_INTERVAL_MS = 15_000L
        private const val SERVICE_SETUP_TIMEOUT_MS = 5_000L
        private const val ADVERTISING_START_TIMEOUT_MS = 8_000L
        private const val LE_WRITE_STALL_TIMEOUT_MS = 8_000L

        // Pending GATT peer setup budget. The outgoing side bounds its whole
        // GATT+CoC setup by Protocol.CONNECT_TIMEOUT_MS (12s), so 20s is
        // generous for a legitimate peer on the slow Coded PHY while still
        // bounding how long a stalling device can hold the slot.
        private const val GATT_PENDING_PEER_TIMEOUT_MS = 20_000L
        private const val GATT_PROGRESS_EXTENSION_MS = 10_000L
        private const val GATT_MAX_STALLS = 4
        private const val GATT_STALL_WINDOW_MS = 300_000L
        private const val GATT_STALL_COOLDOWN_MS = 60_000L

        private val SERVICE_UUID = UUID.fromString("6f8b8b50-7d7a-4a31-9e9c-2c2d7a4d5e10")
        private val PSM_CHARACTERISTIC_UUID = UUID.fromString("6f8b8b51-7d7a-4a31-9e9c-2c2d7a4d5e10")
        private val SERVICE_PARCEL_UUID = ParcelUuid(SERVICE_UUID)
        private val ADVERTISEMENT_MARKER = byteArrayOf(1)
    }
}
