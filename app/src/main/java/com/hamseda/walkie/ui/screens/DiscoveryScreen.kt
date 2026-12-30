@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.hamseda.walkie.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.location.LocationManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.hamseda.walkie.R
import com.hamseda.walkie.session.SessionManager
import com.hamseda.walkie.transport.Availability
import com.hamseda.walkie.transport.TransportPreference
import com.hamseda.walkie.transport.TransportState
import com.hamseda.walkie.transport.TransportType
import com.hamseda.walkie.ui.components.ErrorBanner
import com.hamseda.walkie.ui.components.HamSedaTopBar
import com.hamseda.walkie.ui.components.PeerCard
import com.hamseda.walkie.ui.components.responsiveContentPadding
import com.hamseda.walkie.ui.SingleFlightGate
import com.hamseda.walkie.ui.shouldAutoRequestNotificationPermission
import com.hamseda.walkie.ui.transportSwitchEnabled
import com.hamseda.walkie.ui.vm.DiscoveryViewModel
import com.hamseda.walkie.ui.vm.VmDeps
import com.hamseda.walkie.ui.vm.VmFactory
import com.hamseda.walkie.util.PermissionHelper

/** Descriptors for the action queued while a permission/system dialog is open. */
private const val PENDING_SCAN = "scan"
private const val PENDING_CONNECT = "connect"
private const val PENDING_LISTEN = "listen"
private const val PENDING_DISCOVERABLE = "discoverable"
private const val PENDING_DISCOVERABLE_PERM = "discoverable_perm"

@Composable
fun DiscoveryScreen(
    deps: VmDeps,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    vm: DiscoveryViewModel = viewModel(factory = VmFactory(deps)),
) {
    val preference by vm.preference.collectAsStateWithLifecycle()
    val activeType by vm.activeType.collectAsStateWithLifecycle()
    val choiceExplanation by vm.choiceExplanation.collectAsStateWithLifecycle()
    val peers by vm.peers.collectAsStateWithLifecycle()
    val transportState by vm.transportState.collectAsStateWithLifecycle()
    val transportError by vm.transportError.collectAsStateWithLifecycle()
    val availability by vm.availability.collectAsStateWithLifecycle()
    val phase by vm.phase.collectAsStateWithLifecycle()
    val sessionRole by vm.sessionRole.collectAsStateWithLifecycle()
    val starting by vm.starting.collectAsStateWithLifecycle()
    val discoverable by vm.discoverable.collectAsStateWithLifecycle()

    val context = LocalContext.current
    // Resolve user-facing strings in composition instead of reading resources from
    // LocalContext inside activity-result callbacks (configuration-aware Compose API).
    val permissionDeniedMessage = stringResource(R.string.perm_denied_hint)
    val discoverabilityDeclinedMessage = stringResource(R.string.discoverable_declined)
    val peerNotFoundMessage = stringResource(R.string.err_peer_not_found)
    // The action queued while a permission/system dialog is open, described
    // as plain data (kind + peer id) instead of a lambda: lambdas cannot be
    // saved, so the pre-fix version silently dropped the queued
    // scan/connect/listen when the screen rotated with the dialog open.
    var pendingActionKind by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingActionPeerId by rememberSaveable { mutableStateOf<String?>(null) }
    // Bumped when a grant arrives; the LaunchedEffect below (defined after
    // the do* helpers it invokes) consumes it and runs the queued action.
    var grantNonce by remember { mutableStateOf(0) }
    // One system dialog at a time: a double-tap (or tapping Scan then
    // Listen) before the permission dialog appears used to launch it
    // twice and overwrite the queued pending action.
    val permGate = remember { SingleFlightGate() }
    val discoverableGate = remember { SingleFlightGate() }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        permGate.release()
        // Do not retry automatically when the user denied a permission; that
        // would reopen the same system dialog in a loop.
        if (results.isNotEmpty() && results.values.all { it }) {
            grantNonce++
        } else {
            pendingActionKind = null
            pendingActionPeerId = null
            android.widget.Toast.makeText(
                context,
                permissionDeniedMessage,
                android.widget.Toast.LENGTH_LONG,
            ).show()
        }
        vm.refreshAvailability()
    }
    // System dialog that makes this phone visible to Bluetooth scans.
    // BLUETOOTH_ADVERTISE is requested only when this dialog is needed.
    val discoverableLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        discoverableGate.release()
        // ACTION_REQUEST_DISCOVERABLE returns the accepted duration in
        // seconds (e.g. 300), not Activity.RESULT_OK (-1) — but some devices
        // return RESULT_OK instead. Accept either; 0 / RESULT_CANCELED means
        // it was denied or the system could not enable it.
        if (result.resultCode == Activity.RESULT_OK || result.resultCode > 0) {
            grantNonce++
        } else {
            pendingActionKind = null
            pendingActionPeerId = null
            // The RFCOMM listener is already active at this point. If the user
            // declines visibility, end the pending wait rather than leaving a
            // hidden server running with a misleading "waiting" state.
            android.widget.Toast.makeText(
                context,
                discoverabilityDeclinedMessage,
                android.widget.Toast.LENGTH_LONG,
            ).show()
            vm.cancelSession()
        }
    }

    // POST_NOTIFICATIONS for the session foreground-service notification.
    // Asked here — the user is about to start a session — instead of only
    // on the Files screen, where most users never went before their first
    // call. Fire-and-forget: the result never blocks connecting, and the
    // policy (once per process, never after a denial) prevents nagging;
    // the Files card remains the explicit opt-in after a denial.
    var notificationAsked by rememberSaveable { mutableStateOf(false) }
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* granted or not, session flow is unaffected */ }
    LaunchedEffect(Unit) {
        val activity = findActivity(context)
        val rationale = activity?.let {
            ActivityCompat.shouldShowRequestPermissionRationale(
                it,
                Manifest.permission.POST_NOTIFICATIONS,
            )
        } ?: false
        if (shouldAutoRequestNotificationPermission(
                sdkInt = Build.VERSION.SDK_INT,
                granted = PermissionHelper.missingNotificationPermission(context).isEmpty(),
                rationale = rationale,
                askedThisProcess = notificationAsked,
            )
        ) {
            notificationAsked = true
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // Permissions and radio/location state can change in system Settings
    // while this screen is composed (e.g. the location-services card
    // sends the user there). Re-evaluate on resume: bump a refresh key so
    // the rationale card recomputes, refresh availability, and drop the
    // location error once location is actually back on.
    var permissionRefreshKey by remember { mutableIntStateOf(0) }
    @Suppress("UNUSED_VARIABLE")
    val permissionRefresh = permissionRefreshKey
    val currentTransportError by rememberUpdatedState(transportError)
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permissionRefreshKey++
                vm.refreshAvailability()
                val error = currentTransportError
                if (error is com.hamseda.walkie.transport.TransportError.ConnectFailed &&
                    error.reason.contains("location services disabled", ignoreCase = true) &&
                    isLocationEnabled(context)
                ) {
                    vm.clearTransportError()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    /**
     * Queues [kind]/[peerId] and launches the permission dialog, but
     * only if no dialog is already open: overwriting the queued action
     * while an earlier dialog is up would run the new action on the
     * old dialog's grant — e.g. connect (needs mic) on a scan grant.
     */
    fun launchPermissions(permissions: List<String>, kind: String, peerId: String? = null) {
        if (!permGate.tryAcquire()) return
        pendingActionKind = kind
        pendingActionPeerId = peerId
        runCatching { permLauncher.launch(permissions.toTypedArray()) }
            .onFailure {
                permGate.release()
                pendingActionKind = null
                pendingActionPeerId = null
            }
    }

    fun requestDiscoverable() {
        val intent = android.content.Intent(
            android.bluetooth.BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE,
        ).apply {
            putExtra(
                android.bluetooth.BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION,
                300, // max the platform honors
            )
        }
        if (!discoverableGate.tryAcquire()) return
        pendingActionKind = PENDING_DISCOVERABLE
        pendingActionPeerId = null
        runCatching { discoverableLauncher.launch(intent) }
            .onFailure { discoverableGate.release() }
    }

    fun missingForScan(): List<String> = if (activeType == TransportType.WIFI_DIRECT) {
        PermissionHelper.missingWifiDirectPermissions(context)
    } else {
        PermissionHelper.missingBluetoothPermissions(context, forDiscovery = true)
    }

    /** Permissions required before starting the microphone foreground service/session. */
    fun missingForSessionStart(): List<String> =
        (if (activeType == TransportType.WIFI_DIRECT) {
            PermissionHelper.missingWifiDirectConnectPermissions(context)
        } else {
            PermissionHelper.missingBluetoothPermissions(context, forDiscovery = false)
        } + PermissionHelper.missingMicrophonePermission(context)).distinct()

    fun doScan() {
        val missing = missingForScan()
        if (missing.isNotEmpty()) {
            launchPermissions(missing, PENDING_SCAN)
        } else {
            vm.startScan()
        }
    }

    fun doConnectPeer(peer: com.hamseda.walkie.transport.PeerDevice) {
        val missing = missingForSessionStart()
        if (missing.isNotEmpty()) {
            launchPermissions(missing, PENDING_CONNECT, peer.id)
        } else {
            vm.connectPeer(peer)
        }
    }

    fun doListen() {
        val missing = missingForSessionStart()
        if (missing.isNotEmpty()) {
            // Re-enter the full role setup after permission grant; Bluetooth
            // discoverability is requested once the listener is ready.
            launchPermissions(missing, PENDING_LISTEN)
            return
        }
        // Bluetooth Classic scans only find discoverable phones. Request the
        // additional permission only if this screen needs to make the phone
        // visible; outgoing scans/connections do not need ADVERTISE.
        if (activeType == TransportType.BLUETOOTH && !discoverable) {
            val missingAdvertise =
                PermissionHelper.missingBluetoothAdvertisePermission(context)
            if (missingAdvertise.isNotEmpty()) {
                launchPermissions(missingAdvertise, PENDING_LISTEN)
                return
            }
            // Open the RFCOMM server first, then expose the device. If
            // discoverability is enabled first, a peer can see the phone and
            // tap Connect before the server socket has been created.
            vm.listenForIncoming {
                requestDiscoverable()
            }
        } else {
            vm.listenForIncoming()
        }
    }

    // Runs the action queued before a permission/system-dialog grant. The
    // descriptor above is saveable, so a rotation while the dialog is open
    // no longer drops the queued scan/connect/listen. Clearing BEFORE
    // running matters: the action can open a second system prompt and queue
    // a new action.
    LaunchedEffect(grantNonce) {
        if (grantNonce == 0) return@LaunchedEffect
        val kind = pendingActionKind
        val peerId = pendingActionPeerId
        pendingActionKind = null
        pendingActionPeerId = null
        when (kind) {
            PENDING_SCAN -> vm.startScan()
            PENDING_CONNECT -> {
                val peer = peers.find { it.id == peerId }
                if (peer != null) {
                    vm.connectPeer(peer)
                } else {
                    // The peer list refreshed while the system dialog was up
                    // and this id is gone; don't swallow the tap silently.
                    android.widget.Toast.makeText(
                        context,
                        peerNotFoundMessage,
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                }
            }
            PENDING_LISTEN -> doListen()
            // Advertise permission granted while already listening: now
            // show the system discoverability prompt.
            PENDING_DISCOVERABLE_PERM -> requestDiscoverable()
            // PENDING_DISCOVERABLE (or null): no follow-up needed. The
            // discoverability result itself also bumps grantNonce, so
            // handling it here would re-launch the prompt in a loop.
            else -> Unit
        }
    }

    val currentPhase by rememberUpdatedState(phase)
    DisposableEffect(Unit) {
        onDispose {
            if (currentPhase == SessionManager.Phase.IDLE) {
                vm.stopScan()
            }
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            HamSedaTopBar(title = stringResource(R.string.discovery_title), onBack = onBack)
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = responsiveContentPadding()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(
                    text = stringResource(R.string.mode_label),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(6.dp))
            }
            item {
                ModeSelector(
                    preference = preference,
                    onSelect = vm::setPreference,
                    // Also locked while a session is starting: the phase
                    // is still IDLE then, and switching would move the
                    // pending session to another radio.
                    enabled = transportSwitchEnabled(
                        phaseIsIdle = phase == SessionManager.Phase.IDLE,
                        sessionStarting = starting,
                    ),
                )
            }
            if (phase != SessionManager.Phase.IDLE || starting) {
                item {
                    Text(
                        text = stringResource(R.string.transport_locked_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (choiceExplanation.isNotEmpty()) {
                item {
                    Text(
                        text = stringResource(choiceExplanationRes(choiceExplanation)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            item {
                AvailabilityCard(
                    availability = availability,
                    activeType = activeType,
                    onRetry = { vm.refreshAvailability() },
                )
            }
            // Bluetooth classic discovery only finds *discoverable* phones,
            // and connecting needs the peer to be *listening* too. The card
            // button runs the full flow (make visible → listen), same as
            // the Listen button below.
            // Hide the card while a session is active in any role other
            // than waiting-incoming: its button used to run doListen(),
            // whose restartIdle() would end an outgoing/live session.
            val waitingIncoming = phase != SessionManager.Phase.IDLE &&
                sessionRole == SessionManager.Role.INCOMING &&
                transportState == TransportState.IDLE
            if (activeType == TransportType.BLUETOOTH &&
                (phase == SessionManager.Phase.IDLE || waitingIncoming)
            ) {
                item {
                    DiscoverabilityCard(
                        discoverable = discoverable,
                        listening = waitingIncoming,
                        enabled = !starting,
                        onMakeVisibleAndListen = {
                            if (waitingIncoming) {
                                // Already listening: only (re)request
                                // discoverability, never restart the wait.
                                val missingAdvertise =
                                    PermissionHelper.missingBluetoothAdvertisePermission(context)
                                if (missingAdvertise.isNotEmpty()) {
                                    launchPermissions(
                                        missingAdvertise,
                                        PENDING_DISCOVERABLE_PERM,
                                    )
                                } else {
                                    requestDiscoverable()
                                }
                            } else {
                                doListen()
                            }
                        },
                    )
                }
            }
            // Permission rationale (shown before the system dialog when needed).
            // On API 37+, Wi-Fi Direct also needs local-network access to open
            // P2P sockets — surfaced here before connect/listen. Note: this
            // block runs in LazyListScope (not @Composable), so resolve the
            // string inside item {} below.
            val missingScan = missingForScan()
            val missingLocalNet =
                PermissionHelper.missingLocalNetworkPermission(context)
            val rationaleRes: Int? = when {
                missingLocalNet.isNotEmpty() && activeType == TransportType.WIFI_DIRECT ->
                    R.string.perm_localnet_message
                missingScan.isNotEmpty() && activeType == TransportType.WIFI_DIRECT ->
                    R.string.perm_wifi_message
                missingScan.isNotEmpty() ->
                    R.string.perm_bt_message
                else -> null
            }
            if (rationaleRes != null) {
                item {
                    PermissionRationaleCard(
                        message = stringResource(rationaleRes),
                        onGrant = {
                            launchPermissions(
                                (missingScan + missingLocalNet).distinct(),
                                PENDING_SCAN,
                            )
                        },
                    )
                }
            }
            val isWaitingRole = phase != SessionManager.Phase.IDLE &&
                sessionRole == SessionManager.Role.INCOMING &&
                transportState == TransportState.IDLE
            // ---- Mode A: wait for the peer to connect to this phone ----
            item {
                WaitCard(
                    activeType = activeType,
                    active = phase != SessionManager.Phase.IDLE || starting,
                    waiting = isWaitingRole,
                    onStartWaiting = { doListen() },
                    onStopWaiting = { vm.cancelSession() },
                )
            }
            // ---- Mode B: scan and connect to a peer ----
            if (phase == SessionManager.Phase.IDLE || !isWaitingRole) {
                item {
                    ScanCard(
                        scanning = transportState == TransportState.DISCOVERING,
                        connecting = (phase != SessionManager.Phase.IDLE || starting) &&
                            transportState != TransportState.DISCOVERING,
                        activeType = activeType,
                        onScanToggle = { if (transportState == TransportState.DISCOVERING) vm.stopScan() else doScan() },
                        onCancelConnect = { vm.cancelSession() },
                    )
                }
            }
            transportError?.let { e ->
                if (
                    activeType == TransportType.WIFI_DIRECT &&
                    e is com.hamseda.walkie.transport.TransportError.ConnectFailed &&
                    e.reason.contains("location services disabled", ignoreCase = true)
                ) {
                    item {
                        LocationServicesCard(
                            message = stringResource(R.string.err_wifi_location_disabled),
                            onOpenSettings = {
                                context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                            },
                        )
                    }
                } else {
                    item {
                        ErrorBanner(
                            message = transportErrorMessage(e),
                            onDismiss = { vm.clearTransportError() },
                        )
                    }
                }
            }
            // The selected role is exclusive for a session attempt. Do not
            // leave stale peer cards tappable while this device is waiting or
            // already connecting; switching roles must happen after Stop.
            if (phase == SessionManager.Phase.IDLE) {
                if (peers.isEmpty()) {
                    item {
                        EmptyPeers()
                    }
                } else {
                    items(peers, key = { it.id }) { peer ->
                        PeerCard(
                            peer = peer,
                            connecting = starting || transportState == TransportState.CONNECTING,
                            onConnect = { doConnectPeer(peer) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WaitCard(
    activeType: TransportType,
    active: Boolean,
    waiting: Boolean,
    onStartWaiting: () -> Unit,
    onStopWaiting: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.mode_wait_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(
                    if (activeType == TransportType.BLUETOOTH) R.string.mode_wait_bt_message
                    else R.string.mode_wait_wifi_message,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            if (waiting) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = stringResource(R.string.mode_waiting),
                        modifier = Modifier.weight(1f),
                        fontWeight = FontWeight.SemiBold,
                    )
                    OutlinedButton(
                        onClick = onStopWaiting,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(stringResource(R.string.btn_stop))
                    }
                }
            } else if (active) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = stringResource(R.string.mode_connecting),
                        modifier = Modifier.weight(1f),
                        fontWeight = FontWeight.SemiBold,
                    )
                    OutlinedButton(
                        onClick = onStopWaiting,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(stringResource(R.string.btn_cancel))
                    }
                }
            } else {
                Button(
                    onClick = onStartWaiting,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Text(stringResource(R.string.mode_wait_start), fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun ScanCard(
    scanning: Boolean,
    connecting: Boolean,
    activeType: TransportType,
    onScanToggle: () -> Unit,
    onCancelConnect: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.mode_scan_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.mode_scan_message),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            if (connecting) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.mode_connecting),
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (activeType == TransportType.WIFI_DIRECT) {
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = stringResource(R.string.mode_connecting_wifi_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = onCancelConnect,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(stringResource(R.string.btn_cancel))
                    }
                }
            } else {
                Button(
                    onClick = onScanToggle,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    if (scanning) CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        stringResource(
                            if (scanning) R.string.btn_stop_scan else R.string.btn_scan,
                        ),
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}

@Composable
private fun ModeSelector(
    preference: TransportPreference,
    onSelect: (TransportPreference) -> Unit,
    enabled: Boolean,
) {
    val options = listOf(
        Triple(TransportPreference.AUTO_RECOMMEND, R.string.transport_auto, Icons.Filled.Radar),
        Triple(TransportPreference.WIFI_DIRECT, R.string.transport_wifi_direct, Icons.Filled.Wifi),
        Triple(TransportPreference.BLUETOOTH, R.string.transport_bluetooth, Icons.Filled.Bluetooth),
    )
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(vertical = 4.dp)) {
            options.forEach { (pref, label, icon) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectable(
                            selected = preference == pref,
                            enabled = enabled,
                            onClick = { onSelect(pref) },
                            role = Role.RadioButton,
                        )
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = preference == pref, onClick = null, enabled = enabled)
                    Spacer(Modifier.width(8.dp))
                    Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = stringResource(label),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = if (preference == pref) FontWeight.Bold else FontWeight.Normal,
                    )
                }
            }
        }
    }
}

@Composable
private fun AvailabilityCard(
    availability: Availability?,
    activeType: TransportType,
    onRetry: () -> Unit,
) {
    if (availability == null) return
    if (availability.supported && availability.enabled) return
    val message = when {
        !availability.supported -> stringResource(R.string.err_unsupported)
        activeType == TransportType.WIFI_DIRECT -> stringResource(R.string.err_radio_disabled_wifi)
        else -> stringResource(R.string.err_radio_disabled_bt)
    }
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = message,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = onRetry, shape = RoundedCornerShape(12.dp)) {
                Text(stringResource(R.string.retry))
            }
        }
    }
}

@Composable
private fun LocationServicesCard(message: String, onOpenSettings: () -> Unit) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.err_wifi_location_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = onOpenSettings, shape = RoundedCornerShape(12.dp)) {
                Text(stringResource(R.string.open_location_settings))
            }
        }
    }
}

@Composable
private fun PermissionRationaleCard(message: String, onGrant: () -> Unit) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.perm_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            Spacer(Modifier.height(10.dp))
            Button(onClick = onGrant, shape = RoundedCornerShape(12.dp)) {
                Text(stringResource(R.string.perm_grant), fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun EmptyPeers() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = Icons.Filled.Radar,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.outline,
            modifier = Modifier.size(40.dp),
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.discovery_no_peers),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = stringResource(R.string.discovery_no_peers_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

private fun choiceExplanationRes(key: String): Int = when (key) {
    "auto_wifi_direct" -> R.string.choice_explain_auto_wifi
    "auto_bluetooth" -> R.string.choice_explain_auto_bt
    "manual_wifi_direct" -> R.string.choice_explain_manual_wifi
    else -> R.string.choice_explain_manual_bt
}

@Composable
private fun transportErrorMessage(e: com.hamseda.walkie.transport.TransportError): String =
    when (e) {
        is com.hamseda.walkie.transport.TransportError.PermissionDenied ->
            stringResource(R.string.perm_denied_hint)
        is com.hamseda.walkie.transport.TransportError.RadioDisabled ->
            stringResource(
                if (e.transport == TransportType.WIFI_DIRECT) R.string.err_radio_disabled_wifi
                else R.string.err_radio_disabled_bt,
            )
        is com.hamseda.walkie.transport.TransportError.ConnectFailed ->
            when {
                e.reason.contains("bluetooth discovery failed", ignoreCase = true) ->
                    stringResource(R.string.err_bluetooth_scan_failed)
                e.reason.contains("bluetooth connect failed", ignoreCase = true) &&
                    (e.reason.contains("read failed", ignoreCase = true) ||
                        e.reason.contains("socket might closed", ignoreCase = true)) ->
                    stringResource(R.string.err_bt_rfcomm_closed)
                e.reason.contains("location services disabled", ignoreCase = true) ->
                    stringResource(R.string.err_wifi_location_disabled)
                e.reason.startsWith("discovery failed:", ignoreCase = true) ->
                    stringResource(R.string.err_wifi_scan_failed)
                e.reason.contains("p2p listen failed", ignoreCase = true) ->
                    stringResource(R.string.err_wifi_listen_failed)
                e.reason.contains("wi-fi direct connect rejected", ignoreCase = true) ->
                    stringResource(R.string.err_wifi_p2p_connect_rejected)
                else -> stringResource(R.string.err_connect_failed)
            }
        is com.hamseda.walkie.transport.TransportError.ConnectionLost ->
            stringResource(R.string.err_transport_lost)
        is com.hamseda.walkie.transport.TransportError.PeerNotFound ->
            stringResource(R.string.err_peer_not_found)
        is com.hamseda.walkie.transport.TransportError.HandshakeTimeout ->
            stringResource(R.string.err_handshake_timeout)
        is com.hamseda.walkie.transport.TransportError.Unsupported ->
            stringResource(R.string.err_unsupported)
    }

@Composable
private fun DiscoverabilityCard(
    discoverable: Boolean,
    listening: Boolean,
    enabled: Boolean = true,
    onMakeVisibleAndListen: () -> Unit,
) {
    val ready = discoverable && listening
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (ready) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Filled.Bluetooth,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = stringResource(
                            if (ready) R.string.bt_ready_title
                            else R.string.bt_not_ready_title,
                        ),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.bt_not_ready_message),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (!ready) {
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = onMakeVisibleAndListen,
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(stringResource(R.string.bt_make_visible_and_listen))
                }
            }
        }
    }
}

/** Finds the hosting Activity without assuming ContextWrapper nesting depth. */
private fun findActivity(context: Context): Activity? {
    var current: Context = context
    while (true) {
        if (current is Activity) return current
        if (current !is ContextWrapper) return null
        val next = current.baseContext
        if (next === current) return null
        current = next
    }
}

/** Whether device location services are on (Wi-Fi Direct scan needs them). */
private fun isLocationEnabled(context: Context): Boolean {
    val manager = context.getSystemService(LocationManager::class.java) ?: return false
    return if (Build.VERSION.SDK_INT >= 28) {
        manager.isLocationEnabled
    } else {
        @Suppress("DEPRECATION")
        manager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
            manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    }
}
