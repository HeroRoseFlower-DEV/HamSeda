package com.hamseda.walkie.ui.screens

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.hamseda.walkie.telegrambridge.HamSedaTelegramUiDataSource
import com.hamseda.walkie.ui.vm.VmDeps
import org.telegram.ui.ActionBar.ActionBarLayout
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.ChatActivity

/**
 * Native ChatActivity host. The conversation renderer, composer and action bar
 * are Android Views; only the outer navigation state remains Compose-hosted
 * during the staged migration.
 */
@Composable
fun ChatScreen(
    deps: VmDeps,
    peerId: String,
    dark: Boolean,
    onBack: () -> Unit,
) {
    val dataSource = remember(deps.messaging) {
        HamSedaTelegramUiDataSource(deps.messaging)
    }
    val layoutState = remember { mutableStateOf<ActionBarLayout?>(null) }
    val backCallback = onBack
    val attachmentPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
        onResult = { uri ->
            if (uri != null) {
                (layoutState.value?.currentFragment as? ChatActivity)?.sendAttachment(uri)
            }
        },
    )

    DisposableEffect(dataSource) {
        onDispose {
            layoutState.value?.clearFragments()
            layoutState.value = null
            dataSource.close()
        }
    }

    BackHandler(enabled = true) {
        val consumed = layoutState.value?.onBackPressed() ?: false
        if (!consumed) backCallback()
    }

    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { context ->
            Theme.setDarkTheme(dark)
            ActionBarLayout(context).also { layout ->
                val chat = ChatActivity(
                    peerId,
                    dataSource,
                    object : ChatActivity.Callbacks {
                        override fun onBack() = backCallback()
                        override fun onPickAttachment() = attachmentPicker.launch(arrayOf("*/*"))
                    },
                )
                chat.setDarkTheme(dark)
                layout.presentFragment(chat, false, true)
                layoutState.value = layout
            }
        },
        update = { layout ->
            layoutState.value = layout
            Theme.setDarkTheme(dark)
            (layout.currentFragment as? ChatActivity)?.setDarkTheme(dark)
        },
    )
}
