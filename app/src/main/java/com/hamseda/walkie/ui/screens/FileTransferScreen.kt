package com.hamseda.walkie.ui.screens

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hamseda.walkie.R
import com.hamseda.walkie.transfer.FileTransferNotification
import com.hamseda.walkie.transfer.FileTransferRecord
import com.hamseda.walkie.transfer.IncomingFileOffer
import com.hamseda.walkie.transfer.LocalSendTransferEngine
import com.hamseda.walkie.transfer.TransferDirection
import com.hamseda.walkie.transfer.FileTransferUiState
import com.hamseda.walkie.transfer.TransferStatus
import com.hamseda.walkie.ui.OneShotClaim
import com.hamseda.walkie.ui.SingleFlightGate
import com.hamseda.walkie.ui.components.HamSedaTopBar
import com.hamseda.walkie.ui.components.responsiveContentPadding
import com.hamseda.walkie.ui.vm.VmDeps
import com.hamseda.walkie.util.AppLog
import com.hamseda.walkie.util.PermissionHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val stringSetSaver = listSaver<Set<String>, String>(
    save = { it.sorted() },
    restore = { it.toSet() },
)

private val legacyStorageApprovalSaver = listSaver<Pair<String, Set<String>>?, String>(
    save = { value -> value?.let { listOf(it.first) + it.second.sorted() } ?: emptyList() },
    restore = { saved -> saved.firstOrNull()?.let { offerId -> offerId to saved.drop(1).toSet() } },
)

@Composable
fun FileTransferScreen(
    deps: VmDeps,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val engine = deps.messaging.fileTransfers
    val state by engine.state.collectAsStateWithLifecycle()
    val records by engine.records.collectAsStateWithLifecycle()
    val pendingOffer by engine.pendingOffer.collectAsStateWithLifecycle()
    var notificationsGranted by remember {
        mutableStateOf(
            PermissionHelper.missingNotificationPermission(context).isEmpty(),
        )
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        notificationsGranted = granted
        if (granted) pendingOffer?.let { FileTransferNotification.show(context, it) }
    }
    val openWithLabel = stringResource(R.string.file_transfer_open_with)
    val expiredOfferMessage = stringResource(R.string.file_transfer_offer_expired)
    val legacyStorageDeniedMessage = stringResource(R.string.file_transfer_legacy_storage_denied)
    val pickerPermissionFailedMessage = stringResource(R.string.file_transfer_picker_permission_failed)
    var pendingLegacyStorageApproval by rememberSaveable(stateSaver = legacyStorageApprovalSaver) {
        mutableStateOf<Pair<String, Set<String>>?>(null)
    }

    // One-shot claim per offer: a double-tap on Accept (or Accept then
    // Reject before the card leaves) must not invoke the engine twice —
    // the second call reported a false "offer expired" even though the
    // first tap had accepted. Released only on a genuine failure so the
    // user can retry; reset when a different offer shows.
    val offerClaim = remember { OneShotClaim() }
    var claimedOfferId by remember { mutableStateOf<String?>(null) }
    fun claimOffer(offerId: String): Boolean {
        if (!offerClaim.tryClaim(offerId)) return false
        claimedOfferId = offerId
        return true
    }
    fun releaseOffer(offerId: String) {
        offerClaim.release(offerId)
        if (claimedOfferId == offerId) claimedOfferId = null
    }
    LaunchedEffect(pendingOffer?.id) {
        offerClaim.resetUnless(pendingOffer?.id)
        if (claimedOfferId != pendingOffer?.id) claimedOfferId = null
    }

    // Notification permission can be granted/revoked in system Settings
    // while this screen is composed; re-check on resume instead of
    // showing the enable-card (or hiding it) based on a stale value.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val granted = PermissionHelper
                    .missingNotificationPermission(context).isEmpty()
                if (granted && !notificationsGranted) {
                    pendingOffer?.let { FileTransferNotification.show(context, it) }
                }
                notificationsGranted = granted
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val legacyStoragePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val request = pendingLegacyStorageApproval
        pendingLegacyStorageApproval = null
        if (request != null) {
            when {
                granted -> {
                    if (!engine.approveIncomingOffer(request.first, request.second)) {
                        releaseOffer(request.first)
                        android.widget.Toast.makeText(
                            context,
                            expiredOfferMessage,
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    }
                }
                else -> {
                    // Permission denied: the offer is still actionable.
                    releaseOffer(request.first)
                    android.widget.Toast.makeText(
                        context,
                        legacyStorageDeniedMessage,
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    // Android 8/9 need legacy write permission only for the public Downloads
    // destination. Defer that request until the receiver explicitly accepts
    // an offer; a user-selected SAF folder does not need broad storage access.
    val acceptIncomingOffer: (String, Set<String>) -> Unit = { offerId, selectedIds ->
        if (claimOffer(offerId)) scope.launch {
            val customFolder = runCatching {
                deps.settings.downloadTreeUriFlow.first()
            }.getOrNull()
            val needsLegacyDownloadsPermission =
                Build.VERSION.SDK_INT in 26..28 &&
                    customFolder.isNullOrBlank() &&
                    PermissionHelper.missingLegacyDownloadsPermission(context).isNotEmpty()

            if (needsLegacyDownloadsPermission) {
                pendingLegacyStorageApproval = offerId to selectedIds
                legacyStoragePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            } else if (!engine.approveIncomingOffer(offerId, selectedIds)) {
                releaseOffer(offerId)
                android.widget.Toast.makeText(
                    context,
                    expiredOfferMessage,
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    // One picker at a time (double-tap launched it twice).
    val pickerGate = remember { SingleFlightGate() }
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { selected ->
        pickerGate.release()
        if (selected.isNotEmpty()) {
            android.util.Log.i("FileTransferScreen", "document picker returned ${selected.size} item(s)")
            AppLog.log("HamSedaFileTransfer", "document picker returned ${selected.size} item(s)")
            if (selected.size > LocalSendTransferEngine.MAX_FILES_PER_OFFER) {
                // Enforce the cap before taking any persistable grants:
                // granting (and later releasing) access for a batch that
                // will be rejected anyway wastes the limited grant quota.
                engine.rejectOversizedSelection()
            } else {
                // Taking persistable grants is binder IPC per file; keep it
                // off the main thread so a large selection cannot jank the UI.
                scope.launch(Dispatchers.IO) {
                    val retainedUris = mutableListOf<Uri>()
                    var failedCount = 0
                    // NonCancellable: leaving/rotating the screen in the
                    // brief grant-taking window must not drop the batch or
                    // leak half-taken persistable grants.
                    withContext(NonCancellable) {
                        for (uri in selected) {
                            runCatching {
                                context.contentResolver.takePersistableUriPermission(
                                    uri,
                                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                                )
                            }.onSuccess {
                                retainedUris += uri
                            }.onFailure { error ->
                                // One file without a persistable grant must
                                // not cancel the whole batch: skip and
                                // report it, keep the rest.
                                failedCount++
                                android.util.Log.w(
                                    "FileTransferScreen",
                                    "could not retain access to one selected document; skipping it",
                                    error,
                                )
                            }
                        }
                        if (failedCount > 0) {
                            AppLog.log(
                                "HamSedaFileTransfer",
                                "document picker access failed for $failedCount of ${selected.size} file(s); " +
                                    "continuing with ${retainedUris.size}",
                            )
                            withContext(Dispatchers.Main) {
                                android.widget.Toast.makeText(
                                    context,
                                    pickerPermissionFailedMessage,
                                    android.widget.Toast.LENGTH_LONG,
                                ).show()
                            }
                        }
                        if (retainedUris.isNotEmpty()) {
                            // The engine owns this job, so leaving/recreating the screen cannot cancel the upload.
                            engine.sendFilesInBackground(retainedUris)
                        }
                    }
                }
            }
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            HamSedaTopBar(title = stringResource(R.string.file_transfer_title))
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = responsiveContentPadding()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { Spacer(Modifier.height(4.dp)) }
            item { TransferStatusCard(state) }

            if (Build.VERSION.SDK_INT >= 33 && !notificationsGranted) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.file_transfer_notifications_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            OutlinedButton(
                                onClick = {
                                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.file_transfer_enable_notifications))
                            }
                        }
                    }
                }
            }

            pendingOffer?.let { offer ->
                item(key = "incoming-offer-" + offer.id) {
                    IncomingFileOfferCard(
                        offer = offer,
                        actionInFlight = claimedOfferId == offer.id,
                        onAccept = { selectedFileIds ->
                            acceptIncomingOffer(offer.id, selectedFileIds)
                        },
                        onReject = {
                            if (claimOffer(offer.id) &&
                                !engine.rejectIncomingOffer(offer.id)
                            ) {
                                releaseOffer(offer.id)
                                android.widget.Toast.makeText(
                                    context,
                                    expiredOfferMessage,
                                    android.widget.Toast.LENGTH_LONG,
                                ).show()
                            }
                        },
                    )
                }
            }

            item {
                Button(
                    onClick = {
                        if (pickerGate.tryAcquire()) {
                            runCatching { picker.launch(arrayOf("*/*")) }
                                .onFailure { pickerGate.release() }
                        }
                    },
                    enabled = state.canSend,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Filled.UploadFile, contentDescription = null)
                    Text(
                        text = stringResource(R.string.file_transfer_choose),
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
            item {
                Text(
                    text = stringResource(R.string.file_transfer_receive_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.FolderOpen, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Text(
                        text = stringResource(R.string.file_transfer_history),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
            if (records.isEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.file_transfer_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 18.dp),
                    )
                }
            } else {
                items(
                    items = records,
                    key = { record -> record.id },
                    contentType = { "transfer-record" },
                ) { record ->
                    TransferRecordCard(
                        record = record,
                        onOpen = {
                            val value = record.uri ?: return@TransferRecordCard
                            runCatching {
                                val intent = Intent(Intent.ACTION_VIEW).apply {
                                    setDataAndType(Uri.parse(value), record.mimeType)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(
                                    Intent.createChooser(intent, openWithLabel),
                                )
                            }.onFailure {
                                android.util.Log.w("FileTransferScreen", "could not open received file", it)
                            }
                        },
                    )
                }
            }
            item { Spacer(Modifier.height(12.dp)) }
        }
    }
}

@Composable
private fun IncomingFileOfferCard(
    offer: IncomingFileOffer,
    actionInFlight: Boolean,
    onAccept: (Set<String>) -> Unit,
    onReject: () -> Unit,
) {
    var selectedFileIds by rememberSaveable(offer.id, stateSaver = stringSetSaver) {
        mutableStateOf(offer.files.map { it.id }.toSet())
    }
    val deviceDetails = listOfNotNull(
        offer.deviceModel?.takeIf { it.isNotBlank() },
        offer.deviceType?.takeIf { it.isNotBlank() },
    ).joinToString(" · ")
    val receivedAt = java.text.DateFormat.getDateTimeInstance(
        java.text.DateFormat.SHORT,
        java.text.DateFormat.SHORT,
    ).format(java.util.Date(offer.receivedAt))

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.file_transfer_incoming_offer),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = stringResource(R.string.file_transfer_offer_sender, offer.senderAlias),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = stringResource(
                    R.string.file_transfer_offer_device,
                    deviceDetails.ifBlank { stringResource(R.string.file_transfer_unknown_device) },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(
                    R.string.file_transfer_offer_summary,
                    offer.files.size,
                    formatTransferBytes(offer.totalSizeBytes),
                ),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = stringResource(R.string.file_transfer_offer_received_at, receivedAt),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            offer.certificateFingerprint?.let { fingerprint ->
                Text(
                    text = stringResource(
                        R.string.file_transfer_offer_fingerprint,
                        "\u2066" + fingerprint.chunked(4).joinToString(" ") + "\u2069", // LRI/PDI: keep group order in RTL
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            androidx.compose.material3.HorizontalDivider()
            Text(
                text = stringResource(R.string.file_transfer_offer_select_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            offer.files.forEachIndexed { index, file ->
                // Whole row toggles (bigger touch target, one TalkBack
                // checkbox node with the file name) instead of only the
                // small checkbox being operable.
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .toggleable(
                            value = file.id in selectedFileIds,
                            enabled = !actionInFlight,
                            role = Role.Checkbox,
                            onValueChange = { checked ->
                                selectedFileIds = if (checked) {
                                    selectedFileIds + file.id
                                } else {
                                    selectedFileIds - file.id
                                }
                            },
                        )
                        .padding(vertical = 4.dp),
                ) {
                    Checkbox(
                        checked = file.id in selectedFileIds,
                        onCheckedChange = null,
                        enabled = !actionInFlight,
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = "${index + 1}. ${file.fileName}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "${file.mimeType} · ${formatTransferBytes(file.sizeBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = file.sha256?.let {
                                stringResource(R.string.file_transfer_offer_sha256, it)
                            } ?: stringResource(R.string.file_transfer_offer_no_sha256),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Text(
                text = stringResource(R.string.file_transfer_offer_warning),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = onReject,
                    enabled = !actionInFlight,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.file_transfer_offer_reject))
                }
                Button(
                    onClick = { onAccept(selectedFileIds) },
                    enabled = selectedFileIds.isNotEmpty() && !actionInFlight,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.file_transfer_offer_accept_selected, selectedFileIds.size))
                }
            }
        }
    }
}

@Composable
private fun TransferStatusCard(state: FileTransferUiState) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (state.sending) {
                    CircularProgressIndicator(strokeWidth = 2.dp)
                } else {
                    Icon(
                        imageVector = Icons.Filled.FolderOpen,
                        contentDescription = null,
                        tint = if (state.canSend) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = when {
                        state.canSend -> stringResource(R.string.file_transfer_ready)
                        state.sending -> stringResource(R.string.file_transfer_working)
                        state.sessionActive && !state.wifiDirect -> stringResource(R.string.file_transfer_wifi_required)
                        else -> stringResource(R.string.file_transfer_not_ready)
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(start = 10.dp),
                )
            }
            val messageRes = when {
                state.sending -> R.string.file_transfer_sending_desc
                state.canSend -> R.string.file_transfer_ready_desc
                state.sessionActive && !state.wifiDirect -> R.string.file_transfer_connect_desc
                state.sessionActive && state.localServerReady -> R.string.file_transfer_waiting_peer
                else -> R.string.file_transfer_connect_desc
            }
            Text(
                text = stringResource(messageRes),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            state.error?.let { error ->
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun TransferRecordCard(
    record: FileTransferRecord,
    onOpen: () -> Unit,
) {
    val received = record.direction == TransferDirection.RECEIVED
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (received && record.uri != null) Modifier.clickable(onClick = onOpen) else Modifier),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Description, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Column(
                    modifier = Modifier.weight(1f).padding(start = 10.dp),
                ) {
                    Text(record.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                    Text(
                        text = "${if (received) stringResource(R.string.file_transfer_received) else stringResource(R.string.file_transfer_sent)} · ${formatTransferBytes(record.sizeBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = when (record.status) {
                        TransferStatus.PREPARING -> stringResource(R.string.file_transfer_preparing)
                        TransferStatus.TRANSFERRING -> stringResource(R.string.file_transfer_working)
                        TransferStatus.COMPLETE -> stringResource(R.string.file_transfer_complete)
                        TransferStatus.FAILED -> stringResource(R.string.file_transfer_failed)
                        TransferStatus.REJECTED -> stringResource(R.string.file_transfer_rejected)
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (record.status == TransferStatus.FAILED) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (record.status == TransferStatus.TRANSFERRING) {
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { record.progress },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            record.detail?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            if (received && record.uri != null) {
                OutlinedButton(onClick = onOpen, modifier = Modifier.padding(top = 8.dp)) {
                    Text(stringResource(R.string.file_transfer_open))
                }
            }
        }
    }
}

private fun formatTransferBytes(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format(java.util.Locale.ROOT, "%.1f KB", bytes / 1024.0)
    bytes < 1024L * 1024L * 1024L -> String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))
    else -> String.format(java.util.Locale.ROOT, "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0))
}
