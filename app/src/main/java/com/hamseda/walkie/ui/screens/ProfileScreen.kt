package com.hamseda.walkie.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.hamseda.walkie.R
import com.hamseda.walkie.proto.Protocol
import com.hamseda.walkie.ui.SingleFlightGate
import com.hamseda.walkie.ui.components.PeerAvatar
import com.hamseda.walkie.ui.components.responsiveContentPadding
import com.hamseda.walkie.ui.theme.TelegramColors
import com.hamseda.walkie.ui.vm.ProfileViewModel
import com.hamseda.walkie.ui.vm.VmDeps
import com.hamseda.walkie.ui.vm.VmFactory
import com.hamseda.walkie.util.takeUtf8Bytes
import kotlinx.coroutines.delay

/**
 * User profile: display name + photo. Both are exchanged with the peer
 * over the sealed control channel when a session comes up — never in
 * plaintext, never uploaded anywhere.
 */
@Composable
fun ProfileScreen(
    deps: VmDeps,
    dark: Boolean,
    onBack: () -> Unit,
    onboarding: Boolean = false,
    onComplete: (() -> Unit)? = null,
    vm: ProfileViewModel = viewModel(factory = VmFactory(deps)),
) {
    val savedName by vm.profileName.collectAsStateWithLifecycle()
    val photoPath by vm.photoPath.collectAsStateWithLifecycle()
    val photoRevision by vm.photoRevision.collectAsStateWithLifecycle()
    val savingName by vm.savingName.collectAsStateWithLifecycle()
    val nameSaveFailed by vm.nameSaveFailed.collectAsStateWithLifecycle()
    val nameSavedTick by vm.nameSavedTick.collectAsStateWithLifecycle()
    val photoBusy by vm.photoBusy.collectAsStateWithLifecycle()
    val photoActionFailed by vm.photoActionFailed.collectAsStateWithLifecycle()
    // Resolved theme passed from MainActivity (honors the user's ThemeMode
    // override) — not isSystemInDarkTheme().
    val headerBg = if (dark) TelegramColors.InputBarDark else Color.White

    // rememberSaveable: rotation must not lose an unsaved name edit.
    var name by rememberSaveable { mutableStateOf<String?>(null) }
    // Success feedback is transient, unlike the unsaved name draft. Reset it
    // on recreation so "Saved" cannot remain visible indefinitely after a
    // rotation that happened during the 1.8-second flash.
    var savedFlash by remember { mutableStateOf(false) }
    var confirmRemovePhoto by rememberSaveable { mutableStateOf(false) }
    // The ViewModel owns the operation and its monotonic completion tick,
    // so rotation cannot show "Saved" before DataStore has actually committed.
    var handledSavedTick by rememberSaveable { mutableLongStateOf(nameSavedTick) }

    // Seed the editor from the persisted name once it loads. The ViewModel's
    // stateIn initial value ("") always wins the race against the DataStore
    // read, so only a non-empty stored name may seed — otherwise tapping
    // Save would persist "" and destroy the user's name.
    LaunchedEffect(savedName) {
        if (name == null && savedName.isNotEmpty()) name = savedName
    }
    LaunchedEffect(savedName, onboarding) {
        if (onboarding && savedName.isNotBlank()) onComplete?.invoke()
    }

    // THE save path — both triggers (IME Done, Save button) go through here.
    // While the editor is unseeded (name == null: the stored name hasn't
    // loaded yet, or the stored name is genuinely empty) Save must be a
    // no-op: writing orEmpty() here would persist "" over a stored name
    // that simply hasn't arrived yet. A DELIBERATE clear still works:
    // once seeded, clearing the field produces "" (non-null), which saves.
    val saveName: () -> Unit = {
        val candidate = name
        if (candidate != null && !savingName && (!onboarding || candidate.isNotBlank())) {
            savedFlash = false
            vm.setName(candidate)
        }
    }
    LaunchedEffect(nameSavedTick) {
        if (nameSavedTick > handledSavedTick) {
            handledSavedTick = nameSavedTick
            savedFlash = true
            delay(1800)
            savedFlash = false
        }
    }

    // One picker at a time (double-tap launched it twice).
    val pickPhotoGate = remember { SingleFlightGate() }
    val pickPhoto = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        pickPhotoGate.release()
        if (uri != null) vm.setPhoto(uri)
    }

    Scaffold(
        topBar = {
            Surface(color = headerBg, shadowElevation = 2.dp) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!onboarding) {
                        IconButton(onClick = onBack) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.back),
                                tint = if (dark) Color.White else Color(0xFF222222),
                            )
                        }
                    }
                    Text(
                        text = stringResource(
                            if (onboarding) R.string.profile_setup_title else R.string.profile_title,
                        ),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = if (dark) Color.White else Color(0xFF222222),
                    )
                }
            }
        },
        containerColor = if (dark) TelegramColors.ChatBackgroundDark else Color.White,
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                // Edge-to-edge + adjustResize no longer shrinks the window,
                // so without imePadding the Save/Continue button hides
                // under the keyboard while typing the profile name.
                .imePadding()
                .padding(horizontal = responsiveContentPadding())
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Spacer(Modifier.height(12.dp))

            if (onboarding) {
                Text(
                    text = stringResource(R.string.profile_setup_heading),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Text(
                    text = stringResource(R.string.profile_setup_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
            }

            // Avatar with camera badge.
            Box(contentAlignment = Alignment.BottomEnd) {
                val currentName = name ?: savedName
                if (photoPath != null) {
                    PeerAvatar(name = currentName, photoPath = photoPath, size = 110.dp, photoRevision = photoRevision)
                } else {
                    Box(
                        modifier = Modifier
                            .size(110.dp)
                            .clip(CircleShape)
                            .background(TelegramColors.SendButton.copy(alpha = 0.15f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Filled.Person,
                            contentDescription = null,
                            tint = TelegramColors.SendButton,
                            modifier = Modifier.size(52.dp),
                        )
                    }
                }
                IconButton(
                    onClick = {
                        if (pickPhotoGate.tryAcquire()) {
                            runCatching {
                                pickPhoto.launch(
                                    PickVisualMediaRequest(
                                        ActivityResultContracts.PickVisualMedia.ImageOnly,
                                    ),
                                )
                            }.onFailure { pickPhotoGate.release() }
                        }
                    },
                    enabled = !photoBusy,
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(TelegramColors.SendButton),
                ) {
                    Icon(
                        Icons.Filled.CameraAlt,
                        contentDescription = stringResource(R.string.profile_pick_photo),
                        tint = Color.White,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            if (photoBusy) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(8.dp))
                    Text(
                        text = stringResource(R.string.profile_photo_working),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (photoActionFailed) {
                Text(
                    text = stringResource(R.string.profile_photo_failed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                )
            }

            if (photoPath != null) {
                OutlinedButton(
                    onClick = { confirmRemovePhoto = true },
                    enabled = !photoBusy,
                ) {
                    Icon(Icons.Filled.Delete, contentDescription = null)
                    Spacer(Modifier.size(6.dp))
                    Text(stringResource(R.string.profile_remove_photo))
                }
            }

            // Display name editor.
            TextField(
                value = name ?: "",
                // Byte-based cap: the wire limit is 64 UTF-8 bytes, and a
                // 64-char Persian name is 128 bytes.
                onValueChange = {
                    name = it.takeUtf8Bytes(Protocol.PROFILE_MAX_NAME_BYTES)
                    savedFlash = false
                    vm.clearNameSaveError()
                },
                label = { Text(stringResource(R.string.profile_name_label)) },
                placeholder = { Text(stringResource(R.string.profile_name_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = TextFieldDefaults.colors(
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(
                    onDone = { saveName() },
                ),
                enabled = !savingName,
            )

            Button(
                onClick = { saveName() },
                enabled = name != null && !savingName && (!onboarding || !name.isNullOrBlank()),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = TelegramColors.SendButton,
                ),
            ) {
                if (savingName) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                } else {
                    Icon(Icons.Filled.Check, contentDescription = null)
                }
                Spacer(Modifier.size(8.dp))
                Text(
                    text = when {
                        savingName -> stringResource(R.string.profile_saving)
                        savedFlash -> stringResource(R.string.profile_saved)
                        onboarding -> stringResource(R.string.profile_setup_continue)
                        else -> stringResource(R.string.profile_save)
                    },
                    fontWeight = FontWeight.Bold,
                )
            }
            if (nameSaveFailed) {
                Text(
                    text = stringResource(R.string.profile_save_failed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                )
            }

            Text(
                text = stringResource(R.string.profile_desc),
                style = MaterialTheme.typography.bodySmall,
                color = if (dark) TelegramColors.DialogMessageDark else TelegramColors.DialogMessageLight,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
        }
    }

    if (confirmRemovePhoto) {
        AlertDialog(
            onDismissRequest = { confirmRemovePhoto = false },
            title = { Text(stringResource(R.string.profile_remove_photo_title)) },
            text = { Text(stringResource(R.string.profile_remove_photo_message)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmRemovePhoto = false
                    vm.removePhoto()
                }) {
                    Text(stringResource(R.string.profile_remove_photo_confirm), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemovePhoto = false }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }

}
