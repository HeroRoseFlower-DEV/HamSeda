@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.hamseda.walkie.ui.screens

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.hamseda.walkie.BuildConfig
import com.hamseda.walkie.R
import com.hamseda.walkie.data.SettingsRepository
import com.hamseda.walkie.session.SessionManager
import com.hamseda.walkie.transport.TransportPreference
import com.hamseda.walkie.ui.SingleFlightGate
import com.hamseda.walkie.ui.components.HamSedaTopBar
import com.hamseda.walkie.ui.components.responsiveContentPadding
import com.hamseda.walkie.ui.settingsLoadTimedOut
import com.hamseda.walkie.ui.transportSwitchEnabled
import com.hamseda.walkie.ui.vm.SettingsViewModel
import com.hamseda.walkie.ui.vm.VmDeps
import com.hamseda.walkie.ui.vm.VmFactory
import com.hamseda.walkie.util.toFaDigits
import com.hamseda.walkie.util.toLocalizedDigits

/** How long the settings spinner may run before offering a retry. */
private const val SETTINGS_LOAD_TIMEOUT_MS = 5_000L

@Composable
fun SettingsScreen(
    deps: VmDeps,
    onBack: () -> Unit,
    onOpenProfile: () -> Unit,
    onOpenPrivacy: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onLanguageChanged: () -> Unit,
    modifier: Modifier = Modifier,
    vm: SettingsViewModel = viewModel(factory = VmFactory(deps)),
) {
    // Null until DataStore's first emit: show a loading indicator rather
    // than default values that are not the user's choices.
    val settings by vm.uiState.collectAsStateWithLifecycle()
    val phase by vm.phase.collectAsStateWithLifecycle()
    val sessionStarting by vm.sessionStarting.collectAsStateWithLifecycle()
    val transportSelectionEnabled = transportSwitchEnabled(
        phaseIsIdle = phase == SessionManager.Phase.IDLE,
        sessionStarting = sessionStarting,
    )
    // Fallbacks below are never rendered or tappable: the content is
    // gated on settings != null. They only satisfy the non-null types.
    val transportPref = settings?.transportPreference
    val speakerphone = settings?.speakerphone ?: false
    val vibration = settings?.vibration ?: false
    val readReceipts = settings?.readReceipts ?: false
    val theme = settings?.theme ?: SettingsRepository.ThemeMode.SYSTEM
    val language = settings?.language ?: ""
    val downloadTreeUri = settings?.downloadTreeUri
    val context = LocalContext.current
    val folderAccessFailedMessage = stringResource(R.string.settings_folder_access_failed)
    var previousFolderUriToRelease by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingForgetPeerId by rememberSaveable { mutableStateOf<String?>(null) }
    // Spinner timeout: settings normally emit immediately; if the first
    // emit never arrives the screen must offer a retry (which restarts
    // the VM collection) instead of spinning forever.
    var settingsRetryNonce by remember { mutableIntStateOf(0) }
    var settingsLoadTimedOutState by remember { mutableStateOf(false) }
    LaunchedEffect(settingsRetryNonce, settings == null) {
        settingsLoadTimedOutState = false
        if (settings == null) {
            val startedAt = System.currentTimeMillis()
            kotlinx.coroutines.delay(SETTINGS_LOAD_TIMEOUT_MS)
            settingsLoadTimedOutState = settingsLoadTimedOut(
                elapsedMs = System.currentTimeMillis() - startedAt,
                loaded = settings != null,
                timeoutMs = SETTINGS_LOAD_TIMEOUT_MS,
            )
        }
    }
    // One picker at a time: a double-tap before the system picker
    // appears used to launch it twice.
    val folderPickerGate = remember { SingleFlightGate() }
    val downloadFolderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        folderPickerGate.release()
        if (uri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching { context.contentResolver.takePersistableUriPermission(uri, flags) }
                .onSuccess {
                    val selected = uri.toString()
                    if (downloadTreeUri != selected) {
                        previousFolderUriToRelease = downloadTreeUri
                        vm.setDownloadTreeUri(selected)
                    }
                }
                .onFailure {
                    android.util.Log.w("SettingsScreen", "could not retain download folder access", it)
                    Toast.makeText(context, folderAccessFailedMessage, Toast.LENGTH_LONG).show()
                }
        }
    }
    val trustedPeers by vm.trustedPeers.collectAsStateWithLifecycle()
    val profileName = settings?.profileName ?: ""
    val profilePhotoPath by vm.profilePhotoPath.collectAsStateWithLifecycle()
    val profilePhotoRevision by vm.profilePhotoRevision.collectAsStateWithLifecycle()

    // Release the previous tree grant only after DataStore publishes its replacement.
    LaunchedEffect(downloadTreeUri, previousFolderUriToRelease) {
        val previous = previousFolderUriToRelease
        if (previous != null && previous != downloadTreeUri) {
            runCatching {
                context.contentResolver.releasePersistableUriPermission(
                    Uri.parse(previous),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }.onFailure {
                android.util.Log.w("SettingsScreen", "could not release previous download folder access", it)
            }
            previousFolderUriToRelease = null
        }
    }

    // Refresh photo & pinned peers both on Compose navigation back into Settings
    // (Activity never pauses during in-app screen switches) and on Activity resume.
    LaunchedEffect(Unit) {
        vm.refreshProfilePhoto()
        vm.refreshTrustedPeers()
    }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                vm.refreshProfilePhoto()
                vm.refreshTrustedPeers()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            HamSedaTopBar(title = stringResource(R.string.settings_title), onBack = onBack)
        },
    ) { padding ->
        if (settings == null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                if (settingsLoadTimedOutState) {
                    Column(
                        modifier = Modifier.padding(horizontal = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.settings_load_failed),
                            style = MaterialTheme.typography.bodyLarge,
                            textAlign = TextAlign.Center,
                        )
                        OutlinedButton(onClick = {
                            settingsRetryNonce++
                            vm.retrySettingsLoad()
                        }) {
                            Text(stringResource(R.string.retry))
                        }
                    }
                } else {
                    CircularProgressIndicator()
                }
            }
            return@Scaffold
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = responsiveContentPadding())
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Spacer(Modifier.height(4.dp))

            ProfileCard(
                name = profileName,
                photoPath = profilePhotoPath,
                photoRevision = profilePhotoRevision,
                onClick = onOpenProfile,
            )

            SettingSection(title = stringResource(R.string.settings_transport)) {
                RadioOption(
                    selected = transportPref == TransportPreference.AUTO_RECOMMEND,
                    title = stringResource(R.string.transport_auto),
                    subtitle = stringResource(R.string.transport_auto_desc),
                    onClick = { vm.setTransportPreference(TransportPreference.AUTO_RECOMMEND) },
                    enabled = transportSelectionEnabled,
                )
                RadioOption(
                    selected = transportPref == TransportPreference.WIFI_DIRECT,
                    title = stringResource(R.string.transport_wifi_direct),
                    subtitle = stringResource(R.string.transport_wifi_direct_desc),
                    onClick = { vm.setTransportPreference(TransportPreference.WIFI_DIRECT) },
                    enabled = transportSelectionEnabled,
                )
                RadioOption(
                    selected = transportPref == TransportPreference.BLUETOOTH,
                    title = stringResource(R.string.transport_bluetooth),
                    subtitle = stringResource(R.string.transport_bluetooth_desc),
                    onClick = { vm.setTransportPreference(TransportPreference.BLUETOOTH) },
                    enabled = transportSelectionEnabled,
                )
            }
            if (!transportSelectionEnabled) {
                Text(
                    text = stringResource(R.string.transport_locked_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            SettingSection(title = stringResource(R.string.settings_file_transfer)) {
                Text(
                    text = stringResource(R.string.settings_file_transfer_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
                Text(
                    text = if (downloadTreeUri.isNullOrBlank()) {
                        stringResource(R.string.settings_downloads_default)
                    } else {
                        stringResource(R.string.settings_downloads_custom)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(onClick = {
                        if (folderPickerGate.tryAcquire()) {
                            runCatching { downloadFolderPicker.launch(null) }
                                .onFailure { folderPickerGate.release() }
                        }
                    }) {
                        Text(stringResource(R.string.settings_choose_folder))
                    }
                    if (!downloadTreeUri.isNullOrBlank()) {
                        OutlinedButton(onClick = {
                            previousFolderUriToRelease = downloadTreeUri
                            vm.setDownloadTreeUri(null)
                        }) {
                            Text(stringResource(R.string.settings_reset_folder))
                        }
                    }
                }
            }

            SettingSection(title = stringResource(R.string.settings_voice_quality)) {
                Text(
                    text = stringResource(R.string.settings_voice_quality_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }

            SettingSection(title = "") {
                SwitchRow(
                    title = stringResource(R.string.settings_speakerphone),
                    checked = speakerphone,
                    onChecked = vm::setSpeakerphone,
                )
                SwitchRow(
                    title = stringResource(R.string.settings_vibration),
                    checked = vibration,
                    onChecked = vm::setVibration,
                )
                SwitchRow(
                    title = stringResource(R.string.settings_read_receipts),
                    subtitle = stringResource(R.string.settings_read_receipts_desc),
                    checked = readReceipts,
                    onChecked = vm::setReadReceipts,
                )
            }

            SettingSection(title = stringResource(R.string.settings_theme)) {
                RadioOption(
                    selected = theme == SettingsRepository.ThemeMode.SYSTEM,
                    title = stringResource(R.string.theme_system),
                    onClick = { vm.setTheme(SettingsRepository.ThemeMode.SYSTEM) },
                )
                RadioOption(
                    selected = theme == SettingsRepository.ThemeMode.LIGHT,
                    title = stringResource(R.string.theme_light),
                    onClick = { vm.setTheme(SettingsRepository.ThemeMode.LIGHT) },
                )
                RadioOption(
                    selected = theme == SettingsRepository.ThemeMode.DARK,
                    title = stringResource(R.string.theme_dark),
                    onClick = { vm.setTheme(SettingsRepository.ThemeMode.DARK) },
                )
            }

            SettingSection(title = stringResource(R.string.settings_language)) {
                RadioOption(
                    selected = language.isEmpty(),
                    title = stringResource(R.string.lang_system),
                    onClick = { vm.setLanguage("", onLanguageChanged) },
                )
                RadioOption(
                    selected = language == "fa",
                    title = stringResource(R.string.lang_fa),
                    onClick = { vm.setLanguage("fa", onLanguageChanged) },
                )
                RadioOption(
                    selected = language == "en",
                    title = stringResource(R.string.lang_en),
                    onClick = { vm.setLanguage("en", onLanguageChanged) },
                )
            }

            SettingSection(title = "") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button, onClick = onOpenPrivacy)
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.settings_privacy),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button, onClick = onOpenDiagnostics)
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.settings_diagnostics),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
                }
            }

            SettingSection(title = stringResource(R.string.settings_trusted_devices)) {
                Text(
                    text = stringResource(R.string.settings_trusted_devices_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
                if (trustedPeers == null) {
                    // Still loading: do not claim the list is empty.
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.height(24.dp))
                    }
                } else if (trustedPeers?.isEmpty() == true) {
                    Text(
                        text = stringResource(R.string.settings_trusted_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(16.dp),
                    )
                }
                trustedPeers.orEmpty().forEach { peer ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.settings_trusted_fingerprint),
                                style = MaterialTheme.typography.labelMedium,
                            )
                            Text(
                                // Show the identity-ID hex — the same value the
                                // user compares out-of-band on the pairing
                                // screen and during calls — so it can be
                                // cross-checked here. (fingerprintHex is the
                                // SHA-256 of the identity public key, a
                                // different value for the same peer.)
                                text = peer.identityIdHex.lowercase(java.util.Locale.ROOT)
                                    .chunked(4).joinToString(" ").toFaDigits().let { "\u2066$it\u2069" }, // LRI/PDI: match pairing screen order in RTL
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        OutlinedButton(
                            // Not while a session is starting either: the
                            // handshake may be pinning this very identity.
                            enabled = transportSelectionEnabled,
                            onClick = {
                                pendingForgetPeerId = peer.identityIdHex
                            },
                        ) {
                            Text(stringResource(R.string.settings_trusted_forget))
                        }
                    }
                }
            }

            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.settings_about),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.about_text),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        // Digits follow the UI locale like every other
                        // user-facing number (round-7 L15): the raw
                        // VERSION_NAME rendered Latin digits in the
                        // Persian UI.
                        text = "${stringResource(R.string.version_label)} " +
                            BuildConfig.VERSION_NAME.toLocalizedDigits(
                                androidx.compose.ui.text.intl.Locale.current.platformLocale,
                            ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    pendingForgetPeerId?.let { identityId ->
        AlertDialog(
            onDismissRequest = { pendingForgetPeerId = null },
            title = { Text(stringResource(R.string.settings_forget_peer_title)) },
            text = { Text(stringResource(R.string.settings_forget_peer_message)) },
            confirmButton = {
                TextButton(onClick = {
                    pendingForgetPeerId = null
                    vm.forgetPeer(identityId)
                }) {
                    Text(stringResource(R.string.settings_forget_peer_confirm), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingForgetPeerId = null }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }

}

@Composable
private fun SettingSection(
    title: String,
    content: @Composable () -> Unit,
) {
    Column {
        if (title.isNotEmpty()) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(bottom = 6.dp),
            )
        }
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(Modifier.padding(vertical = 4.dp)) {
                content()
            }
        }
    }
}

@Composable
private fun RadioOption(
    selected: Boolean,
    title: String,
    subtitle: String? = null,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, enabled = enabled, onClick = onClick, role = Role.RadioButton)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            )
            subtitle?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onChecked: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(
                value = checked,
                onValueChange = onChecked,
                role = Role.Switch,
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
            )
            subtitle?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null)
    }
}

/** Own profile entry card at the top of Settings. */
@Composable
private fun ProfileCard(
    name: String,
    photoPath: String?,
    photoRevision: Long,
    onClick: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            com.hamseda.walkie.ui.components.PeerAvatar(
                name = name,
                photoPath = photoPath,
                size = 56.dp,
                photoRevision = photoRevision,
            )
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = name.ifEmpty { stringResource(R.string.profile_title) },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                )
                Text(
                    text = stringResource(R.string.settings_profile_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                )
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
        }
    }
}
