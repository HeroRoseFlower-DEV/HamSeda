@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.hamseda.walkie.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.hamseda.walkie.R
import com.hamseda.walkie.session.SessionManager
import com.hamseda.walkie.ui.components.HamSedaTopBar
import com.hamseda.walkie.ui.components.responsiveContentPadding
import com.hamseda.walkie.ui.vm.PairingViewModel
import com.hamseda.walkie.ui.vm.VmDeps
import com.hamseda.walkie.ui.vm.VmFactory
import com.hamseda.walkie.util.toFaDigits

/**
 * Short-Authentication-String comparison screen.
 *
 * The 6-digit code is derived from the ECDH session transcript on both
 * devices. The users must compare it out-of-band (read aloud / side by
 * side) and each confirm the match before any audio flows. A mismatch
 * aborts the session — this is what defeats an active MITM.
 */
@Composable
fun PairingScreen(
    deps: VmDeps,
    modifier: Modifier = Modifier,
    vm: PairingViewModel = viewModel(factory = VmFactory(deps)),
) {
    val sasCode by vm.sasCode.collectAsStateWithLifecycle()
    val peerConfirmed by vm.peerConfirmed.collectAsStateWithLifecycle()
    val peerFingerprint by vm.peerIdentityFingerprint.collectAsStateWithLifecycle()
    val peerTrusted by vm.peerIdentityTrusted.collectAsStateWithLifecycle()
    val phase by deps.manager.phase.collectAsStateWithLifecycle()
    // Disable both verdict buttons after the first tap: confirming shows
    // the waiting row and shifts the buttons, so the second half of a
    // double-tap could land on "mismatch" and abort the approved session.
    // Keyed by code so a new pairing starts enabled. (The ViewModel also
    // guards, in case a tap races recomposition.)
    var verdictTapped by remember(sasCode) { mutableStateOf(false) }

    // Hide the one-time authentication string from screenshots and task snapshots.
    val context = LocalContext.current
    val window = remember(context) { findActivity(context)?.window }
    DisposableEffect(window) {
        val wasSecure = window?.let {
            it.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
        } ?: false
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            if (!wasSecure) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            HamSedaTopBar(title = stringResource(R.string.pairing_title))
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
            Spacer(Modifier.height(16.dp))
            Icon(
                imageVector = Icons.Filled.Shield,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(56.dp),
            )
            Spacer(Modifier.height(16.dp))
            Text(
                text = stringResource(R.string.pairing_explain),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(24.dp))
            Text(
                text = stringResource(R.string.pairing_code_label),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            // Base the one-time code typography on the actual available
            // pane width. screenWidthDp can be wider than a split-screen or
            // resizable window and previously caused the code card to clip.
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val availableWidth = maxWidth
                val codeSize = when {
                    availableWidth < 320.dp -> 28.sp
                    availableWidth < 360.dp -> 32.sp
                    availableWidth < 400.dp -> 38.sp
                    else -> 44.sp
                }
                val codeSpacing = when {
                    availableWidth < 360.dp -> 2.sp
                    availableWidth < 400.dp -> 4.sp
                    else -> 6.sp
                }
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                    ),
                    elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
                ) {
                    // Force LTR: in the Persian RTL layout the bidi
                    // algorithm would display the space-separated digit
                    // groups in reverse order, so the two phones would
                    // not show the code in the same reading order.
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Text(
                            text = sasCode?.chunked(3)?.joinToString(" ")?.toFaDigits()
                                ?: stringResource(R.string.pairing_code_placeholder),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    horizontal = if (availableWidth < 360.dp) 12.dp else 20.dp,
                                    vertical = 20.dp,
                                ),
                            fontSize = codeSize,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = codeSpacing,
                            maxLines = 2,
                            softWrap = true,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            // Long-term peer identity fingerprint. The SAS above authenticates
            // this session; this fingerprint pins the peer across sessions.
            // Compare it once via a trusted channel, then trust the pin.
            peerFingerprint?.let { fp ->
                // Same LTR forcing as the SAS code above: hex groups
                // must read in the same order on both phones.
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Text(
                        text = (if (peerTrusted) stringResource(R.string.pairing_trusted_mark) else "") +
                            fp.chunked(8).joinToString(" ").toFaDigits(),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 24.dp),
                    )
                }
                Spacer(Modifier.height(16.dp))
            }
            if (phase == SessionManager.Phase.ENTERING_SESSION) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.size(8.dp))
                    Text(
                        text = stringResource(R.string.status_starting_audio),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(16.dp))
            }
            if (peerConfirmed && phase != SessionManager.Phase.ENTERING_SESSION) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.size(8.dp))
                    Text(
                        text = stringResource(R.string.pairing_waiting_peer),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(16.dp))
            }
            Button(
                onClick = {
                    verdictTapped = true
                    vm.confirm(true)
                },
                enabled = !verdictTapped && sasCode != null &&
                    phase == SessionManager.Phase.AWAITING_SAS_CONFIRM,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
            ) {
                Text(
                    text = stringResource(R.string.pairing_match),
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(vertical = 6.dp),
                )
            }
            Spacer(Modifier.height(10.dp))
            OutlinedButton(
                onClick = {
                    verdictTapped = true
                    vm.confirm(false)
                },
                enabled = !verdictTapped &&
                    phase == SessionManager.Phase.AWAITING_SAS_CONFIRM,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
            ) {
                Text(
                    text = stringResource(R.string.pairing_mismatch),
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(vertical = 6.dp),
                )
            }
            Spacer(Modifier.height(10.dp))
            OutlinedButton(
                onClick = vm::cancel,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
            ) {
                Text(stringResource(R.string.pairing_cancel))
            }
            Spacer(Modifier.height(20.dp))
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
