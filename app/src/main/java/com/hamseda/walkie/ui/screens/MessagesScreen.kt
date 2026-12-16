package com.hamseda.walkie.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.hamseda.walkie.ui.vm.VmDeps
import com.hamseda.walkie.telegrambridge.HamSedaTelegramUiDataSource
import org.telegram.ui.DialogsActivity
import org.telegram.ui.ActionBar.ActionBarLayout
import org.telegram.ui.ActionBar.Theme

/**
 * Native Telegram-derived dialogs host.
 *
 * The Activity shell and the other HamSeda destinations remain in the existing
 * app navigation. This page now enters the native ActionBarLayout/BaseFragment
 * stack and renders a DialogsActivity adapted to HamSeda's local data source.
 */
@Composable
fun MessagesScreen(
    deps: VmDeps,
    dark: Boolean,
    onOpenChat: (peerId: String) -> Unit,
    onOpenDiscovery: () -> Unit,
    onOpenSettings: () -> Unit,
    onBack: () -> Unit,
) {
    val dataSource = remember(deps.messaging) {
        HamSedaTelegramUiDataSource(deps.messaging)
    }
    val layoutState = remember { mutableStateOf<ActionBarLayout?>(null) }

    DisposableEffect(dataSource) {
        onDispose {
            layoutState.value?.clearFragments()
            dataSource.close()
            layoutState.value = null
        }
    }

    BackHandler(enabled = true) {
        val consumed = layoutState.value?.onBackPressed() ?: false
        if (!consumed) onBack()
    }

    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { context ->
            Theme.setDarkTheme(dark)
            ActionBarLayout(context).also { layout ->
                layout.presentFragment(
                    DialogsActivity(
                        dataSource,
                        object : DialogsActivity.Callbacks {
                            override fun onOpenChat(peerId: String) = onOpenChat(peerId)
                            override fun onOpenDiscovery() = onOpenDiscovery()
                            override fun onOpenSettings() = onOpenSettings()
                        },
                    ).also { it.setDarkTheme(dark) },
                    false,
                    true,
                )
                layoutState.value = layout
            }
        },
        update = { layout ->
            layoutState.value = layout
            Theme.setDarkTheme(dark)
            // setDarkTheme refreshes the active Fragment only when the palette
            // actually changes. Do not refresh the whole stack on every
            // Compose recomposition; it would rebind the dialogs list and
            // disturb ListView's scroll position.
            (layout.currentFragment as? DialogsActivity)?.apply {
                updateCallbacks(
                    object : DialogsActivity.Callbacks {
                        override fun onOpenChat(peerId: String) = onOpenChat(peerId)
                        override fun onOpenDiscovery() = onOpenDiscovery()
                        override fun onOpenSettings() = onOpenSettings()
                    },
                )
                setDarkTheme(dark)
            }
        },
    )
}
