package com.hamseda.walkie

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.scale
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import android.content.ComponentName
import android.os.Build
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.view.WindowCompat
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hamseda.walkie.data.SettingsRepository
import com.hamseda.walkie.data.normalizeLanguageCode
import com.hamseda.walkie.messaging.MessagingEngine
import com.hamseda.walkie.service.VoiceService
import com.hamseda.walkie.session.SessionManager
import com.hamseda.walkie.ui.screens.ChatScreen
import com.hamseda.walkie.ui.screens.DiagnosticsScreen
import com.hamseda.walkie.ui.screens.FileTransferScreen
import com.hamseda.walkie.ui.screens.DiscoveryScreen
import com.hamseda.walkie.ui.screens.HomeScreen
import com.hamseda.walkie.ui.screens.MessagesScreen
import com.hamseda.walkie.ui.screens.PairingScreen
import com.hamseda.walkie.ui.screens.PrivacyScreen
import com.hamseda.walkie.ui.screens.ProfileScreen
import com.hamseda.walkie.ui.screens.SettingsScreen
import com.hamseda.walkie.ui.theme.HamSedaTheme
import com.hamseda.walkie.ui.theme.TelegramColors
import com.hamseda.walkie.ui.screens.StartupPermissionGate
import com.hamseda.walkie.ui.vm.VmDeps
import com.hamseda.walkie.util.toLocalizedDigits
import kotlinx.coroutines.runBlocking
import java.util.Locale

class MainActivity : ComponentActivity() {

    private val app get() = application as HamSedaApp
    private val managerState = mutableStateOf<SessionManager?>(null)
    private val messagingState = mutableStateOf<MessagingEngine?>(null)
    private val openFileRequests = mutableStateOf(false)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val local = binder as VoiceService.LocalBinder
            managerState.value = local.getManager()
            messagingState.value = local.getMessaging()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            managerState.value = null
            messagingState.value = null
        }
    }

    override fun attachBaseContext(newBase: Context) {
        // Apply the saved language before resources are loaded. Note: the
        // Application object exists here but its onCreate has not run yet,
        // so a standalone SettingsRepository is used (same DataStore file).
        // L9: runBlocking is unavoidable here (must run before super), but
        // bounded with a timeout so a stuck DataStore can't ANR startup.
        // Fresh installs default to Persian (HamSeda is a Persian-first
        // app) and the choice is persisted so the settings UI reflects it.
        // An explicit user choice (fa / en / System) is always respected,
        // and a failed read never overwrites anything (falls back to
        // system for that launch only).
        val repo = SettingsRepository(newBase)
        val read: Result<String?> = runCatching {
            runBlocking {
                kotlinx.coroutines.withTimeout(2000) { repo.rawLanguageCode() }
            }
        }
        val code = when {
            read.isFailure -> ""
            read.getOrNull() == null -> {
                runCatching {
                    runBlocking {
                        kotlinx.coroutines.withTimeout(2000) { repo.setLanguage("fa") }
                    }
                }
                "fa"
            }
            else -> normalizeLanguageCode(read.getOrNull())
        }
        if (code.isNotEmpty()) {
            val locale = Locale(code)
            Locale.setDefault(locale)
            val config = newBase.resources.configuration
            config.setLocale(locale)
            super.attachBaseContext(newBase.createConfigurationContext(config))
        } else {
            // System language: undo any Locale.setDefault() an earlier
            // explicit-language attach performed in this same process
            // (round-7 L12). Resources already follow the system
            // configuration here, but without this the process default
            // would stay on the previously chosen language until death
            // for anything that reads Locale.getDefault().
            val systemLocale = newBase.resources.configuration.locales[0]
            Locale.setDefault(systemLocale)
            super.attachBaseContext(newBase)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        openFileRequests.value = intent.getBooleanExtra(EXTRA_OPEN_FILE_REQUESTS, false)
        if (openFileRequests.value) intent.removeExtra(EXTRA_OPEN_FILE_REQUESTS)
        enableEdgeToEdge()
        // We draw the navigation-bar protection ourselves in MainBottomBar.
        // Disabling Android's extra contrast scrim avoids a second translucent
        // layer over the Samsung three-button navigation area (API 29+).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        bindService(
            Intent(this, VoiceService::class.java),
            connection,
            Context.BIND_AUTO_CREATE,
        )
        setContent {
            val themeMode by app.settings.themeFlow
                .collectAsStateWithLifecycle(initialValue = SettingsRepository.ThemeMode.SYSTEM)
            val darkTheme = when (themeMode) {
                SettingsRepository.ThemeMode.LIGHT -> false
                SettingsRepository.ThemeMode.DARK -> true
                SettingsRepository.ThemeMode.SYSTEM ->
                    androidx.compose.foundation.isSystemInDarkTheme()
            }
            HamSedaTheme(darkTheme = darkTheme) {
                // Keep system-button contrast in sync with the app's selected
                // theme, not only the device's system theme.
                SideEffect {
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !darkTheme
                        isAppearanceLightNavigationBars = !darkTheme
                    }
                }
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    StartupPermissionGate {
                        val manager = managerState.value
                        val messaging = messagingState.value
                        if (manager == null || messaging == null) {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator()
                            }
                        } else {
                            val deps = remember(manager, messaging) {
                                VmDeps(
                                    appContext = applicationContext,
                                    manager = manager,
                                    transports = app.transportManager,
                                    settings = app.settings,
                                    messaging = messaging,
                                )
                            }
                            HamSedaRoot(
                                deps = deps,
                                darkTheme = darkTheme,
                                onLanguageChanged = { recreate() },
                                openFileRequests = openFileRequests.value,
                                onOpenFileRequestsHandled = { openFileRequests.value = false },
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openFileRequests.value = intent.getBooleanExtra(EXTRA_OPEN_FILE_REQUESTS, false)
        if (openFileRequests.value) intent.removeExtra(EXTRA_OPEN_FILE_REQUESTS)
    }

    override fun onDestroy() {
        try {
            unbindService(connection)
        } catch (_: IllegalArgumentException) {}
        super.onDestroy()
    }

    companion object {
        const val EXTRA_OPEN_FILE_REQUESTS = "com.hamseda.walkie.OPEN_FILE_REQUESTS"
    }
}

private enum class Screen {
    LOADING, PROFILE_SETUP, HOME, DISCOVERY, PAIRING, SETTINGS, PRIVACY, DIAGNOSTICS,
    MESSAGES, CHAT, FILES, PROFILE,
}

@Composable
private fun HamSedaRoot(
    deps: VmDeps,
    darkTheme: Boolean,
    onLanguageChanged: () -> Unit,
    openFileRequests: Boolean,
    onOpenFileRequestsHandled: () -> Unit,
) {
    // Saveable: rotating the phone on the Settings screen must not kick the
    // user back to Home.
    var screen by rememberSaveable { mutableStateOf(Screen.LOADING) }
    var chatPeerId by rememberSaveable { mutableStateOf<String?>(null) }
    val ownProfileName by deps.settings.profileNameFlow
        .collectAsStateWithLifecycle(initialValue = null as String?)
    LaunchedEffect(ownProfileName) {
        if (ownProfileName != null && screen == Screen.LOADING) {
            screen = if (ownProfileName.isNullOrBlank()) Screen.PROFILE_SETUP else Screen.HOME
        }
    }
    val phase by deps.manager.phase.collectAsStateWithLifecycle()
    val sasCode by deps.manager.sasCode.collectAsStateWithLifecycle()
    val peerIdentityTrusted by deps.manager.peerIdentityTrusted.collectAsStateWithLifecycle()
    val unreadTotal by deps.messaging.unreadTotal.collectAsStateWithLifecycle()
    val pendingFileOffer by deps.messaging.fileTransfers.pendingOffer.collectAsStateWithLifecycle()

    // Incoming file offers interrupt the current content screen so the
    // receiver sees the sender and full manifest before any bytes are sent.
    LaunchedEffect(pendingFileOffer?.id, screen) {
        if (pendingFileOffer != null &&
            screen != Screen.LOADING &&
            screen != Screen.PROFILE_SETUP &&
            screen != Screen.FILES
        ) {
            screen = Screen.FILES
        }
    }
    LaunchedEffect(openFileRequests) {
        if (openFileRequests) {
            screen = Screen.FILES
            onOpenFileRequestsHandled()
        }
    }

    // Consume system Back for Compose's state-driven navigation so a secondary
    // screen does not finish the Activity. Keep SAS confirmation visible.
    BackHandler(enabled = screen != Screen.HOME) {
        when (screen) {
            Screen.DISCOVERY, Screen.SETTINGS, Screen.MESSAGES, Screen.FILES -> screen = Screen.HOME
            Screen.PRIVACY, Screen.DIAGNOSTICS, Screen.PROFILE -> screen = Screen.SETTINGS
            Screen.CHAT -> screen = Screen.MESSAGES
            Screen.PAIRING, Screen.PROFILE_SETUP, Screen.LOADING -> Unit
            Screen.HOME -> Unit
        }
    }

    // Genuine state-driven navigation: the SAS screen appears exactly while
    // the session waits for code comparison, and leaves when it resolves.
    // Messaging screens are never yanked away: a live chat survives session
    // changes (messages queue in the outbox).
    //
    // inChat is a key (not just read inside): if AWAITING_SAS_CONFIRM
    // arrives while the user is in chat, navigation is correctly deferred —
    // but the effect must re-fire when the user LEAVES the chat, otherwise
    // the PAIRING screen is never shown and the session strands. Keying on
    // the boolean (rather than screen) avoids re-firing on every unrelated
    // navigation, e.g. opening Settings during IN_SESSION must not bounce
    // back to HOME.
    val inChat = screen == Screen.MESSAGES || screen == Screen.CHAT || screen == Screen.FILES
    val isProfileGate = screen == Screen.LOADING || screen == Screen.PROFILE_SETUP
    LaunchedEffect(phase, sasCode, peerIdentityTrusted, inChat, isProfileGate) {
        if (isProfileGate) return@LaunchedEffect
        when (phase) {
            SessionManager.Phase.AWAITING_SAS_CONFIRM -> {
                if (sasCode != null && !inChat) screen = Screen.PAIRING
                else if (peerIdentityTrusted && !inChat) screen = Screen.HOME
            }
            SessionManager.Phase.IN_SESSION ->
                if (!inChat && screen != Screen.HOME) screen = Screen.HOME
            SessionManager.Phase.IDLE ->
                if (screen == Screen.PAIRING) screen = Screen.HOME
            else -> Unit
        }
    }

    Scaffold(
        bottomBar = {
            if (screen == Screen.HOME || screen == Screen.MESSAGES || screen == Screen.FILES) {
                MainBottomBar(
                    screen = screen,
                    unreadTotal = unreadTotal,
                    onSelect = { screen = it },
                )
            }
        },
    ) { padding ->
        // ChatScreen owns its bottom inset entirely (max of IME / nav bars):
        // applying the root padding's bottom here too would stack a second
        // nav-bar inset under the chat's own (nested-Scaffold double inset).
        // absolutePadding with the absolute values is identical to
        // padding(padding) for top/sides; only the bottom differs.
        val layoutDir = LocalLayoutDirection.current
        val appliedPadding = PaddingValues(
            start = padding.calculateStartPadding(layoutDir),
            top = padding.calculateTopPadding(),
            end = padding.calculateEndPadding(layoutDir),
            bottom = if (screen == Screen.CHAT) 0.dp else padding.calculateBottomPadding(),
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(appliedPadding)
                .consumeWindowInsets(appliedPadding),
        ) {
            val isRtl = LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
            AnimatedContent(
                modifier = Modifier.fillMaxSize(),
                targetState = screen,
                transitionSpec = {
                    val goingBack = isBackNavigation(initialState, targetState)
                    val forwardSign = if (isRtl) -1 else 1
                    val enterSign = if (goingBack) -forwardSign else forwardSign
                    // Keep the visual direction cue but avoid scaling/compositing
                    // the full screen on every route change.
                    val enter = slideInHorizontally(
                        animationSpec = tween(durationMillis = 230, easing = FastOutSlowInEasing),
                    ) { width -> width * enterSign / 4 } +
                        fadeIn(animationSpec = tween(durationMillis = 180))
                    val exit = slideOutHorizontally(
                        animationSpec = tween(durationMillis = 190, easing = FastOutSlowInEasing),
                    ) { width -> -width * enterSign / 8 } +
                        fadeOut(animationSpec = tween(durationMillis = 150))
                    enter togetherWith exit
                },
                label = "hamseda-route-transition",
            ) { targetScreen ->
                Box(Modifier.fillMaxSize()) {
                    when (targetScreen) {
                Screen.LOADING -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
                Screen.PROFILE_SETUP -> ProfileScreen(
                    deps = deps,
                    dark = darkTheme,
                    onBack = {},
                    onboarding = true,
                    onComplete = { screen = Screen.HOME },
                )
                Screen.HOME -> HomeScreen(
                    deps = deps,
                    screenActive = targetScreen == screen,
                    onOpenDiscovery = { screen = Screen.DISCOVERY },
                    onOpenSettings = { screen = Screen.SETTINGS },
                )
                Screen.DISCOVERY -> DiscoveryScreen(
                    deps = deps,
                    onBack = { screen = Screen.HOME },
                )
                Screen.PAIRING -> PairingScreen(deps = deps)
                Screen.SETTINGS -> SettingsScreen(
                    deps = deps,
                    onBack = { screen = Screen.HOME },
                    onOpenProfile = { screen = Screen.PROFILE },
                    onOpenPrivacy = { screen = Screen.PRIVACY },
                    onOpenDiagnostics = { screen = Screen.DIAGNOSTICS },
                    onLanguageChanged = onLanguageChanged,
                )
                Screen.PROFILE -> {
                    // Refresh the Settings card photo when coming back.
                    ProfileScreen(
                        deps = deps,
                        dark = darkTheme,
                        onBack = { screen = Screen.SETTINGS },
                    )
                }
                Screen.PRIVACY -> PrivacyScreen(onBack = { screen = Screen.SETTINGS })
                Screen.DIAGNOSTICS -> DiagnosticsScreen(onBack = { screen = Screen.SETTINGS })
                Screen.FILES -> FileTransferScreen(deps = deps)
                Screen.MESSAGES -> MessagesScreen(
                    deps = deps,
                    dark = darkTheme,
                    onOpenChat = { peerId ->
                        chatPeerId = peerId
                        screen = Screen.CHAT
                    },
                    onOpenDiscovery = { screen = Screen.DISCOVERY },
                )
                Screen.CHAT -> {
                    val peerId = chatPeerId
                    if (peerId != null) {
                        // Keyed by peer: switching conversations must fully
                        // reset ChatScreen's remembered state — above all
                        // the input draft, which must never leak from one
                        // conversation into another.
                        key(peerId) {
                            ChatScreen(
                                deps = deps,
                                peerId = peerId,
                                dark = darkTheme,
                                onBack = { screen = Screen.MESSAGES },
                            )
                        }
                    } else {
                        // Defer: assigning state during composition is a side effect.
                        LaunchedEffect(Unit) { screen = Screen.MESSAGES }
                    }
                    }
                }
            }
        }
    }
}
}

@Composable
private fun MainBottomBar(
    screen: Screen,
    unreadTotal: Int,
    onSelect: (Screen) -> Unit,
) {
    // The full-width background deliberately extends behind the transparent
    // system navigation bar. navigationBarsPadding reserves that real inset
    // before positioning the floating dock, for both 3-button and gesture mode.
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding()
            .padding(horizontal = 14.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(26.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 5.dp,
            shadowElevation = 2.dp,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 7.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                BottomDockItem(
                    selected = screen == Screen.HOME, icon = Icons.Filled.Mic,
                    label = stringResource(R.string.tab_walkie),
                    onClick = { onSelect(Screen.HOME) }, modifier = Modifier.weight(1f),
                )
                BottomDockItem(
                    selected = screen == Screen.MESSAGES, icon = Icons.AutoMirrored.Filled.Chat,
                    label = stringResource(R.string.tab_messages), badge = unreadTotal,
                    onClick = { onSelect(Screen.MESSAGES) }, modifier = Modifier.weight(1f),
                )
                BottomDockItem(
                    selected = screen == Screen.FILES, icon = Icons.Filled.FolderOpen,
                    label = stringResource(R.string.tab_files),
                    onClick = { onSelect(Screen.FILES) }, modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun BottomDockItem(
    selected: Boolean,
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    badge: Int = 0,
    onClick: () -> Unit,
) {
    val capsuleColor by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
        label = "dock-capsule",
    )
    val iconTint by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
            else MaterialTheme.colorScheme.onSurfaceVariant,
        animationSpec = tween(durationMillis = 180),
        label = "dock-icon-tint",
    )
    val iconScale by animateFloatAsState(
        targetValue = if (selected) 1.12f else 1f,
        animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
        label = "dock-icon-scale",
    )
    Column(
        modifier = modifier.clip(RoundedCornerShape(19.dp)).clickable(onClick = onClick)
            .padding(vertical = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier.width(58.dp).height(34.dp)
                .clip(RoundedCornerShape(14.dp)).background(capsuleColor),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = label, tint = iconTint, modifier = Modifier.scale(iconScale))
            if (badge > 0) {
                Box(
                    modifier = Modifier.align(Alignment.TopEnd).offset(x = 4.dp, y = (-3).dp)
                        .size(17.dp).clip(CircleShape).background(MaterialTheme.colorScheme.tertiary),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = badge.coerceAtMost(99).toString().toLocalizedDigits(
                            androidx.compose.ui.text.intl.Locale.current.platformLocale,
                        ),
                        color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
        Spacer(Modifier.height(3.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
        )
        androidx.compose.animation.AnimatedVisibility(
            visible = selected,
            enter = fadeIn(tween(160)) + androidx.compose.animation.expandHorizontally(tween(160)),
            exit = fadeOut(tween(110)) + androidx.compose.animation.shrinkHorizontally(tween(110)),
        ) {
            Box(
                modifier = Modifier.padding(top = 3.dp).width(16.dp).height(2.dp)
                    .clip(CircleShape).background(MaterialTheme.colorScheme.primary),
            )
        }
    }
}

private fun isBackNavigation(from: Screen, to: Screen): Boolean = when (to) {
    Screen.HOME -> from in setOf(Screen.DISCOVERY, Screen.SETTINGS, Screen.MESSAGES, Screen.FILES, Screen.PAIRING)
    Screen.SETTINGS -> from in setOf(Screen.PROFILE, Screen.PRIVACY, Screen.DIAGNOSTICS)
    Screen.MESSAGES -> from == Screen.CHAT
    else -> false
}

