package com.hamseda.walkie.ui.components

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hamseda.walkie.R
import com.hamseda.walkie.data.msg.MessageDatabase
import com.hamseda.walkie.data.security.ContentKeyHealth
import com.hamseda.walkie.ui.SingleFlightGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Process-wide "later" dismissal for the content-key recovery prompt.
 * Kept outside composition so dismissing the dialog on one screen does
 * not re-prompt on the next screen in the same process; a fresh process
 * (next app launch) prompts again, because the stored messages are
 * still unreadable until the user runs the recovery.
 */
private object ContentKeyPromptDismissal {
    @Volatile
    var dismissedFor: ContentKeyHealth.State? = null
}

/**
 * Whether the recovery prompt should show: only for a missing/mismatched
 * key (UNKNOWN = database not opened yet, HEALTHY = nothing to fix),
 * and not again for the exact state the user already dismissed with
 * "Later" in this process. Internal for the unit test.
 */
internal fun contentKeyPromptVisible(
    state: ContentKeyHealth.State,
    dismissedFor: ContentKeyHealth.State?,
): Boolean =
    (state == ContentKeyHealth.State.KEY_MISSING ||
        state == ContentKeyHealth.State.KEY_MISMATCH) &&
        dismissedFor != state

/**
 * Recovery prompt for a lost/wrong at-rest content key
 * ([ContentKeyHealth]). Without this the chats would just look empty or
 * full of placeholders with no way forward.
 *
 * Two steps, never automatic: first an explanation with a "Later"
 * option, then an explicit confirmation before
 * [MessageDatabase.quarantineEncryptedStore] moves (never deletes) the
 * unreadable store aside. The process is restarted afterwards because
 * the messaging engine and ViewModels hold DAO references to the closed
 * database (see the quarantine KDoc).
 *
 * Self-contained (observes the [ContentKeyHealth] singleton directly),
 * so any screen can host it; only one screen is composed at a time and
 * the dismissal above is process-wide, so hosting it on several screens
 * cannot stack dialogs.
 */
@Composable
fun ContentKeyHealthGate() {
    val context = LocalContext.current
    val health by ContentKeyHealth.state.collectAsStateWithLifecycle()
    var dismissedFor by remember { mutableStateOf(ContentKeyPromptDismissal.dismissedFor) }
    var confirming by remember { mutableStateOf(false) }
    var recovering by remember { mutableStateOf(false) }
    var recoveryFailed by remember { mutableStateOf(false) }
    // Synchronous claim: `recovering` state alone does not stop a
    // double-tap in the same frame from launching quarantine twice.
    val recoveryGate = remember { SingleFlightGate() }
    val scope = rememberCoroutineScope()

    if (!contentKeyPromptVisible(health, dismissedFor)) return

    fun dismissLater() {
        ContentKeyPromptDismissal.dismissedFor = health
        dismissedFor = health
        confirming = false
    }

    if (!confirming) {
        AlertDialog(
            onDismissRequest = { dismissLater() },
            title = { Text(stringResource(R.string.content_key_title)) },
            text = {
                Column {
                    Text(
                        stringResource(
                            if (health == ContentKeyHealth.State.KEY_MISSING) {
                                R.string.content_key_missing_message
                            } else {
                                R.string.content_key_mismatch_message
                            },
                        ),
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(stringResource(R.string.content_key_recovery_message))
                }
            },
            confirmButton = {
                TextButton(onClick = { confirming = true }) {
                    Text(stringResource(R.string.content_key_recover_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { dismissLater() }) {
                    Text(stringResource(R.string.content_key_later))
                }
            },
        )
        return
    }

    AlertDialog(
        // While the quarantine is running the dialog must not be
        // dismissible: the store is mid-move and the process is about
        // to restart.
        onDismissRequest = { if (!recovering) confirming = false },
        title = { Text(stringResource(R.string.content_key_confirm_title)) },
        text = {
            Column {
                Text(stringResource(R.string.content_key_confirm_message))
                if (recoveryFailed) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.content_key_recovery_failed),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !recovering,
                onClick = {
                    if (!recoveryGate.tryAcquire()) return@TextButton
                    recovering = true
                    recoveryFailed = false
                    scope.launch {
                        // NonCancellable: navigating away disposes this
                        // composition and cancels rememberCoroutineScope,
                        // but the quarantine move itself is blocking and
                        // would complete anyway — leaving the store moved
                        // aside with the process never restarted and the
                        // engine holding the closed database.
                        val quarantined = try {
                            withContext(NonCancellable + Dispatchers.IO) {
                                MessageDatabase.quarantineEncryptedStore(context)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            android.util.Log.w(
                                "ContentKeyHealthGate",
                                "quarantine failed",
                                error,
                            )
                            null
                        }
                        if (quarantined != null) {
                            restartProcess(context)
                        } else {
                            recoveryGate.release()
                            // Nothing moved (health changed under us, or
                            // the move failed): stay in the dialog and
                            // say so instead of restarting into the
                            // same unreadable store.
                            recovering = false
                            recoveryFailed = true
                        }
                    }
                },
            ) {
                if (recovering) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.size(8.dp))
                    Text(stringResource(R.string.content_key_recovering))
                } else {
                    Text(
                        stringResource(R.string.content_key_confirm_action),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        dismissButton = {
            TextButton(
                enabled = !recovering,
                onClick = { confirming = false },
            ) {
                Text(stringResource(R.string.btn_cancel))
            }
        },
    )
}

/**
 * Restarts the app process after a quarantine. The launch intent is
 * handed to the system first, then this process dies so the fresh
 * process builds a new engine/ViewModels against the new empty store.
 * If the relaunch intent is unavailable the process still exits and
 * reopening the app manually lands on the same fresh store.
 */
private fun restartProcess(context: Context) {
    context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { intent ->
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        context.startActivity(intent)
    }
    android.os.Process.killProcess(android.os.Process.myPid())
    // killProcess is not expected to return; this is only a backstop.
    kotlin.system.exitProcess(0)
}
