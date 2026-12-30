package com.hamseda.walkie.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hamseda.walkie.R
import com.hamseda.walkie.session.SessionManager
import com.hamseda.walkie.transport.PeerDevice
import com.hamseda.walkie.transport.TransportType
import com.hamseda.walkie.ui.theme.HamSedaColors
import com.hamseda.walkie.util.toFaDigits

/** Connection status pill shown at the top of Home. */
@Composable
fun StatusHeader(
    phase: SessionManager.Phase,
    transportType: TransportType?,
    peerName: String,
    modifier: Modifier = Modifier,
    // Peer identity fingerprint: surfaced during the call so the skip-SAS
    // path (mutually pinned identities) still shows a cryptographic
    // identity — the peer name alone is spoofable (see SECURITY.md).
    peerFingerprint: String? = null,
    peerTrusted: Boolean = false,
    /** Stored peer profile photo (PROFILE exchange); null when unknown. */
    peerAvatarPath: String? = null,
    /** Per-peer profile revision used to refresh a replaced photo in-place. */
    peerAvatarRevision: Long = 0L,
) {
    val (text, color) = when (phase) {
        SessionManager.Phase.IDLE -> stringResource(R.string.status_idle) to HamSedaColors.NavySoft
        SessionManager.Phase.CONNECTING_TRANSPORT -> stringResource(R.string.status_connecting) to HamSedaColors.WarmAlert
        SessionManager.Phase.HANDSHAKE -> stringResource(R.string.status_handshake) to HamSedaColors.WarmAlert
        SessionManager.Phase.AWAITING_SAS_CONFIRM -> stringResource(R.string.status_verifying) to HamSedaColors.WarmAlert
        SessionManager.Phase.ENTERING_SESSION -> stringResource(R.string.status_starting_audio) to HamSedaColors.WarmAlert
        SessionManager.Phase.IN_SESSION -> stringResource(R.string.status_in_session) to HamSedaColors.SuccessGreen
        SessionManager.Phase.ENDED -> stringResource(R.string.status_idle) to HamSedaColors.NavySoft
    }
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(12.dp)
                    .clip(CircleShape)
                    .background(color),
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.home_connection),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = text,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                val transportLabel = when (transportType) {
                    TransportType.WIFI_DIRECT -> stringResource(R.string.transport_wifi_direct)
                    TransportType.BLUETOOTH -> stringResource(R.string.transport_bluetooth)
                    TransportType.BLUETOOTH_LE_LONG_RANGE -> stringResource(R.string.transport_bluetooth_le_long_range)
                    null -> null
                }
                if (transportLabel != null) {
                    Text(
                        text = transportLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (phase == SessionManager.Phase.IN_SESSION && peerName.isNotBlank()) {
                // Peer avatar from the PROFILE exchange (photo or initial).
                PeerAvatar(
                    name = peerName,
                    photoPath = peerAvatarPath,
                    photoRevision = peerAvatarRevision,
                    size = 46.dp,
                )
                Spacer(Modifier.width(10.dp))
                Column(
                    modifier = Modifier.widthIn(max = 132.dp),
                    horizontalAlignment = Alignment.End,
                ) {
                    Text(
                        text = stringResource(R.string.connected_to),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = peerName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.End,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    // Cryptographic peer identity. Always shown in-session
                    // when available — most importantly when SAS was skipped
                    // for mutually pinned peers, where this is the only
                    // identity evidence on screen.
                    peerFingerprint?.let { fp ->
                        Text(
                            text = stringResource(R.string.home_identity_fingerprint),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = (if (peerTrusted) stringResource(R.string.pairing_trusted_mark) else "") +
                                "\u2066" + fp.take(16).chunked(4).joinToString(" ").toFaDigits() + "\u2069", // LRI/PDI: keep group order in RTL
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.End,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/**
 * The large push-to-talk control. Press-and-hold with immediate release;
 * haptic tick on press; scales + glows while transmitting. [level] is the
 * real measured microphone amplitude (0..1).
 */
@Composable
fun PttButton(
    transmitting: Boolean,
    enabled: Boolean,
    level: Float,
    onPressDown: () -> Unit,
    onRelease: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    // Keep pointerInput alive while reading current callbacks and availability.
    val currentOnPressDown by rememberUpdatedState(onPressDown)
    val currentOnRelease by rememberUpdatedState(onRelease)
    val currentEnabled by rememberUpdatedState(enabled)
    val scale by animateFloatAsState(
        targetValue = if (transmitting) 1.08f else 1f,
        label = "ptt-scale",
    )
    val glowAlpha = if (transmitting) 0.25f + 0.35f * level else 0f
    // L2: localized accessibility labels, not hardcoded English. Hoisted
    // out of the semantics block (not a @Composable context).
    val cdTransmitting = stringResource(R.string.ptt_transmitting)
    val cdIdle = stringResource(R.string.ptt_label)
    val a11yStart = stringResource(R.string.ptt_a11y_start)
    val a11yStop = stringResource(R.string.ptt_a11y_stop)
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        // Real-time transmit glow driven by the measured voice level.
        Box(
            modifier = Modifier
                .size(196.dp)
                .scale(scale)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = glowAlpha)),
        )
        Surface(
            modifier = Modifier
                .size(168.dp)
                .scale(scale)
                .semantics {
                    contentDescription = if (transmitting) cdTransmitting else cdIdle
                    // A press-and-hold surface must still be operable
                    // without touch (round-7 L17): expose it as a button
                    // with explicit start/stop accessibility actions —
                    // a labeled graphic alone gives a TalkBack user no
                    // way to transmit at all.
                    role = Role.Button
                    customActions = listOf(
                        CustomAccessibilityAction(a11yStart) {
                            if (!currentEnabled) false else { currentOnPressDown(); true }
                        },
                        CustomAccessibilityAction(a11yStop) {
                            currentOnRelease()
                            true
                        },
                    )
                }
                .pointerInput(enabled) {
                    detectTapGestures(
                        onPress = {
                            if (!currentEnabled) return@detectTapGestures
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            currentOnPressDown()
                            try {
                                tryAwaitRelease()
                            } finally {
                                // Finally, not a sequential call
                                // (round-7 M7): if this coroutine is
                                // cancelled mid-press — navigation or
                                // rotation disposing the composition —
                                // tryAwaitRelease() throws and a plain
                                // trailing call would never run, latching
                                // the microphone open with no finger down.
                                currentOnRelease()
                            }
                        },
                    )
                },
            shape = CircleShape,
            color = if (transmitting) HamSedaColors.WarmAlert
            else MaterialTheme.colorScheme.primary,
            shadowElevation = if (transmitting) 12.dp else 6.dp,
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.Mic,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(44.dp),
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(
                        if (transmitting) R.string.ptt_transmitting else R.string.ptt_label,
                    ),
                    color = Color.White,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** Live waveform bars driven by the real voice [level] (0..1). */
@Composable
fun VoiceLevelBars(
    level: Float,
    transmitting: Boolean,
    modifier: Modifier = Modifier,
    barCount: Int = 24,
    maxBarHeight: Dp = 44.dp,
) {
    Row(
        modifier = modifier.height(maxBarHeight),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (i in 0 until barCount) {
            // Deterministic pseudo-variation per bar so the meter looks alive
            // while still being driven by the real measured level.
            val variation = 0.55f + 0.45f * ((i * 37 % 11) / 10f)
            val h = if (transmitting) {
                (0.12f + level * variation).coerceIn(0.08f, 1f)
            } else {
                0.08f
            }
            Box(
                modifier = Modifier
                    .width(5.dp)
                    .height(maxBarHeight * h)
                    .clip(RoundedCornerShape(3.dp))
                    .background(
                        if (transmitting) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.outline,
                    ),
            )
        }
    }
}

/** One discovered peer row. The name is display-only (never identity). */
@Composable
fun PeerCard(
    peer: PeerDevice,
    connecting: Boolean,
    onConnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .clickable(
                enabled = !connecting,
                role = Role.Button,
                onClick = onConnect,
            ),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(44.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Filled.Person,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = peer.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = when (peer.transport) {
                        TransportType.WIFI_DIRECT -> stringResource(R.string.transport_wifi_direct)
                        TransportType.BLUETOOTH -> stringResource(R.string.transport_bluetooth)
                        TransportType.BLUETOOTH_LE_LONG_RANGE -> stringResource(R.string.transport_bluetooth_le_long_range)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (connecting) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                )
            } else {
                Text(
                    text = stringResource(R.string.peer_connect),
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

/** Dismissible error banner reflecting a real session/transport error. */
@Composable
fun ErrorBanner(
    message: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
        ),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Filled.Error,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = message,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ok))
            }
        }
    }
}

/** Small status line with an icon (floor state, notices). */
@Composable
fun StatusLine(
    text: String,
    tone: StatusTone,
    modifier: Modifier = Modifier,
) {
    val (icon, color) = when (tone) {
        StatusTone.OK -> Icons.Filled.CheckCircle to HamSedaColors.SuccessGreen
        StatusTone.WARN -> Icons.Filled.Warning to HamSedaColors.WarmAlert
        StatusTone.INFO -> Icons.Filled.CheckCircle to MaterialTheme.colorScheme.primary
    }
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onBackground,
            fontSize = 15.sp,
        )
    }
}

enum class StatusTone { OK, WARN, INFO }

/**
 * Shared top app bar, replacing the six hand-built copies across screens.
 * Bold title, auto-mirrored back button (RTL-safe) when [onBack] is given,
 * optional [actions] slot (used by Home for the settings button).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HamSedaTopBar(
    title: String,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    TopAppBar(
        title = { Text(title, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        navigationIcon = {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.back),
                    )
                }
            }
        },
        actions = actions,
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.background,
        ),
    )
}
