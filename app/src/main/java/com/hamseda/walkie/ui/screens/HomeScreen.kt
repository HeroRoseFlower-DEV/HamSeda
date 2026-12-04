@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.hamseda.walkie.ui.screens

import android.Manifest
import android.os.VibrationEffect
import android.os.Vibrator
import android.widget.Toast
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PhoneDisabled
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.hamseda.walkie.R
import com.hamseda.walkie.audio.ConnectionQuality
import com.hamseda.walkie.audio.ConnectionQualityLevel
import com.hamseda.walkie.session.FloorController
import com.hamseda.walkie.session.SessionManager
import com.hamseda.walkie.ui.components.ErrorBanner
import com.hamseda.walkie.ui.components.HamSedaTopBar
import com.hamseda.walkie.ui.components.PttButton
import com.hamseda.walkie.ui.components.responsiveContentPadding
import com.hamseda.walkie.ui.components.StatusHeader
import com.hamseda.walkie.ui.components.StatusLine
import com.hamseda.walkie.ui.components.StatusTone
import com.hamseda.walkie.ui.components.VoiceLevelBars
import com.hamseda.walkie.ui.vm.HomeViewModel
import com.hamseda.walkie.util.toLocalizedDigits
import com.hamseda.walkie.ui.vm.VmDeps
import com.hamseda.walkie.ui.vm.VmFactory

@Composable
fun HomeScreen(
    deps: VmDeps,
    onOpenDiscovery: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    vm: HomeViewModel = viewModel(factory = VmFactory(deps)),
) {
    val phase by vm.phase.collectAsStateWithLifecycle()
    val peerName by vm.peerName.collectAsStateWithLifecycle()
    val peerFingerprint by vm.peerIdentityFingerprint.collectAsStateWithLifecycle()
    val peerTrusted by vm.peerIdentityTrusted.collectAsStateWithLifecycle()
    val livePeerProfile by vm.livePeerProfile.collectAsStateWithLifecycle()
    // Prefer the stored profile name from the PROFILE exchange; fall back
    // to the transport name, then the short fingerprint.
    val displayPeerName = livePeerProfile?.displayName?.takeIf { it.isNotEmpty() }
        ?: peerName.ifEmpty {
            peerFingerprint?.let { com.hamseda.walkie.messaging.MessagingEngine.shortId(it) } ?: ""
        }
    val transportType by vm.transportType.collectAsStateWithLifecycle()
    val connectionQuality by vm.connectionQuality.collectAsStateWithLifecycle()
    val transmitting by vm.isTransmitting.collectAsStateWithLifecycle()
    val floorHolder by vm.floorHolder.collectAsStateWithLifecycle()
    val level by vm.voiceLevel.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val vibrationEnabled by vm.vibrationEnabled.collectAsStateWithLifecycle()
    val vibrator = rememberVibrator()
    // Whether the user's finger is physically on the PTT button right now.
    // The permission dialog interrupts the touch (the release fires
    // immediately), so by the time the grant callback runs the press is
    // over: enabling PTT there would latch the microphone open with no
    // finger down and no future release event — the mic must never be open
    // outside a live press.
    var pttHeld by remember { mutableStateOf(false) }
    // Backstop for the PTT latch (round-7 M7): PttButton already releases
    // in a finally, but if this whole screen is disposed mid-press the
    // press may be gone before that runs — never leave the microphone
    // latched open with no finger down and no future release event.
    // setPtt(false) is a no-op when not transmitting.
    DisposableEffect(Unit) {
        onDispose { vm.setPtt(false) }
    }
    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            // Engage only if the press somehow survived the dialog; the
            // normal path is that the user presses again (permission now
            // granted, straight to setPtt(true)).
            if (pttHeld) vm.setPtt(true)
        } else {
            // Denying the mic on the PTT button must not fail silently: the
            // user pressed the big button and got zero feedback.
            Toast.makeText(context, R.string.perm_denied_hint, Toast.LENGTH_LONG).show()
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            HamSedaTopBar(
                title = stringResource(R.string.app_name),
                actions = {
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Filled.Settings, contentDescription = stringResource(R.string.settings_title))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = responsiveContentPadding())
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(8.dp))
            StatusHeader(
                phase = phase,
                transportType = transportType,
                peerName = displayPeerName,
                peerFingerprint = peerFingerprint,
                peerTrusted = peerTrusted,
                peerAvatarPath = livePeerProfile?.photoPath,
            )
            if (phase == SessionManager.Phase.IN_SESSION) {
                Spacer(Modifier.height(10.dp))
                ConnectionQualityPanel(quality = connectionQuality)
            }

            Spacer(Modifier.height(16.dp))
            error?.let { e ->
                ErrorBanner(
                    message = stringResource(errorStringRes(e)),
                    onDismiss = vm::clearError,
                )
                Spacer(Modifier.height(12.dp))
            }

            val inSession = phase == SessionManager.Phase.IN_SESSION
            if (!inSession) {
                EmptyPeerCard(onOpenDiscovery)
                Spacer(Modifier.height(24.dp))
                Text(
                    text = stringResource(R.string.ptt_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            } else {
                // Floor status — never color-only: icon + text.
                when (floorHolder) {
                    FloorController.Holder.SELF -> StatusLine(
                        stringResource(R.string.floor_you), StatusTone.OK,
                    )
                    FloorController.Holder.PEER -> StatusLine(
                        stringResource(R.string.floor_peer), StatusTone.WARN,
                    )
                    FloorController.Holder.NONE -> StatusLine(
                        stringResource(R.string.floor_free), StatusTone.INFO,
                    )
                }
                Spacer(Modifier.height(12.dp))
                VoiceLevelBars(level = level, transmitting = transmitting || floorHolder == FloorController.Holder.PEER)
                if (floorHolder == FloorController.Holder.PEER) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.receiving_label),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(20.dp))
                PttButton(
                    transmitting = transmitting,
                    enabled = true,
                    level = level,
                    onPressDown = {
                        pttHeld = true
                        val granted = ContextCompat.checkSelfPermission(
                            context, Manifest.permission.RECORD_AUDIO,
                        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                        if (granted) {
                            if (vibrationEnabled) {
                                vibrator?.vibrate(
                                    VibrationEffect.createOneShot(
                                        40, VibrationEffect.DEFAULT_AMPLITUDE,
                                    ),
                                )
                            }
                            vm.setPtt(true)
                        } else micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    },
                    onRelease = {
                        pttHeld = false
                        vm.setPtt(false)
                    },
                )
                Spacer(Modifier.height(20.dp))
                OutlinedButton(
                    onClick = vm::endSession,
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Icon(Icons.Filled.PhoneDisabled, contentDescription = null)
                    Spacer(Modifier.size(8.dp))
                    Text(stringResource(R.string.btn_end_session))
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun ConnectionQualityPanel(quality: ConnectionQuality) {
    val numberLocale = androidx.compose.ui.text.intl.Locale.current.platformLocale
    val (label, tint) = when (quality.level) {
        ConnectionQualityLevel.MEASURING ->
            stringResource(R.string.connection_quality_measuring) to MaterialTheme.colorScheme.onSurfaceVariant
        ConnectionQualityLevel.EXCELLENT ->
            stringResource(R.string.connection_quality_excellent) to MaterialTheme.colorScheme.primary
        ConnectionQualityLevel.GOOD ->
            stringResource(R.string.connection_quality_good) to MaterialTheme.colorScheme.primary
        ConnectionQualityLevel.FAIR ->
            stringResource(R.string.connection_quality_fair) to MaterialTheme.colorScheme.tertiary
        ConnectionQualityLevel.POOR ->
            stringResource(R.string.connection_quality_poor) to MaterialTheme.colorScheme.error
    }
    val latencyText = quality.roundTripMs?.let {
        stringResource(R.string.connection_value_ms, it.toString().toLocalizedDigits(numberLocale))
    } ?: stringResource(R.string.connection_metric_unavailable)
    val jitterText = quality.jitterMs?.let {
        stringResource(R.string.connection_value_ms, it.toString().toLocalizedDigits(numberLocale))
    } ?: stringResource(R.string.connection_metric_unavailable)

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.connection_quality_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    color = tint,
                    fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.connection_latency),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = latencyText,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.connection_jitter),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = jitterText,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(
                    if (quality.adaptiveEnabled) R.string.connection_auto_audio
                    else R.string.connection_opus_required,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun rememberVibrator(): Vibrator? {
    val context = LocalContext.current
    return remember(context) {
        context.getSystemService(Vibrator::class.java)
    }
}

@Composable
private fun EmptyPeerCard(onOpenDiscovery: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                imageVector = Icons.Filled.Radar,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(44.dp),
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.no_peer_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.no_peer_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = onOpenDiscovery,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(),
            ) {
                Icon(Icons.Filled.Person, contentDescription = null)
                Spacer(Modifier.size(8.dp))
                Text(stringResource(R.string.btn_find_peer), fontWeight = FontWeight.Bold)
            }
        }
    }
}

private fun errorStringRes(e: SessionManager.SessionError): Int = when (e) {
    SessionManager.SessionError.AUTH_MISMATCH -> R.string.err_auth_mismatch
    SessionManager.SessionError.PEER_BUSY -> R.string.err_peer_busy
    SessionManager.SessionError.TRANSPORT_LOST -> R.string.err_transport_lost
    SessionManager.SessionError.PEER_TIMEOUT -> R.string.err_peer_timeout
    SessionManager.SessionError.PROTOCOL_ERROR -> R.string.err_protocol
    SessionManager.SessionError.MIC_UNAVAILABLE -> R.string.err_mic
    SessionManager.SessionError.PLAYBACK_UNAVAILABLE -> R.string.err_playback
    SessionManager.SessionError.PEER_REJECTED -> R.string.err_peer_rejected
}
