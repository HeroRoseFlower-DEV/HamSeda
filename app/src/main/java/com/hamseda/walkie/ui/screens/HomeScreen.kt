@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.hamseda.walkie.ui.screens

import androidx.compose.runtime.LaunchedEffect

import com.hamseda.walkie.ui.components.ScreenBackdrop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import com.hamseda.walkie.ui.theme.HamSedaColors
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
import com.hamseda.walkie.ui.vm.VmDeps
import com.hamseda.walkie.ui.vm.VmFactory

@Composable
fun HomeScreen(
    deps: VmDeps,
    onOpenDiscovery: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    screenActive: Boolean = true,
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
    LaunchedEffect(screenActive) {
        if (!screenActive) {
            pttHeld = false
            vm.setPtt(false)
        }
    }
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
        containerColor = Color.Transparent,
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
        ScreenBackdrop(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = responsiveContentPadding())
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(8.dp))
            HomeIntroCard()
            Spacer(Modifier.height(14.dp))
            StatusHeader(
                phase = phase,
                transportType = transportType,
                peerName = displayPeerName,
                peerFingerprint = peerFingerprint,
                peerTrusted = peerTrusted,
                peerAvatarPath = livePeerProfile?.photoPath,
            )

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
                    enabled = screenActive,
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
}

@Composable
private fun HomeIntroCard() {
    // Restrained gradient and geometric accents: richer visual hierarchy
    // without bitmaps, blur shaders, or continuous work on older devices.
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(
                Brush.linearGradient(
                    listOf(
                        HamSedaColors.TealDeep,
                        HamSedaColors.TealPrimary,
                        Color(0xFF246E80),
                    ),
                ),
            ),
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .size(116.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.065f)),
        )
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 22.dp, bottom = 10.dp)
                .size(42.dp)
                .border(1.dp, Color.White.copy(alpha = 0.12f), CircleShape),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.Radar,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(30.dp),
                )
            }
            Spacer(Modifier.size(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.home_intro_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                )
                Spacer(Modifier.height(5.dp))
                Text(
                    text = stringResource(R.string.home_intro_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.88f),
                )
            }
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
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Static radar rings add depth while keeping the idle screen at zero
            // animation cost until the user actually starts a discovery scan.
            Box(
                modifier = Modifier.size(92.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(92.dp)
                        .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.14f), CircleShape),
                )
                Box(
                    Modifier
                        .size(66.dp)
                        .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.20f), CircleShape),
                )
                Box(
                    Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Radar,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(25.dp),
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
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
            Spacer(Modifier.height(18.dp))
            Button(
                onClick = onOpenDiscovery,
                shape = RoundedCornerShape(15.dp),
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
