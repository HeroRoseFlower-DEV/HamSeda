package com.hamseda.walkie

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Badge
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.width
import androidx.compose.ui.graphics.Color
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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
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
    // Keep the navigation surface behind Android's system controls while
    // laying out every tab above them. Material NavigationBar normally owns
    // this inset, but splitting it into an explicit bottom spacer avoids
    // Samsung three-button/gesture-navigation edge cases and makes the
    // content height deterministic (80dp row + one system inset).
    val itemColors = NavigationBarItemDefaults.colors(
        selectedIconColor = MaterialTheme.colorScheme.primary,
        selectedTextColor = MaterialTheme.colorScheme.primary,
        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
        indicatorColor = Color.Transparent,
    )
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
        shadowElevation = 1.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(
                    WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal),
                ),
        ) {
            NavigationBar(
                modifier = Modifier.fillMaxWidth(),
                containerColor = Color.Transparent,
                tonalElevation = 0.dp,
                windowInsets = WindowInsets(0, 0, 0, 0),
            ) {
                NavigationBarItem(
                    selected = screen == Screen.HOME,
                    onClick = { onSelect(Screen.HOME) },
                    icon = {
                        Icon(
                            imageVector = Icons.Filled.Mic,
                            contentDescription = stringResource(R.string.tab_walkie),
                        )
                    },
                    label = { Text(stringResource(R.string.tab_walkie)) },
                    alwaysShowLabel = true,
                    colors = itemColors,
                )
                NavigationBarItem(
                    selected = screen == Screen.MESSAGES,
                    onClick = { onSelect(Screen.MESSAGES) },
                    icon = {
                        if (unreadTotal > 0) {
                            BadgedBox(
                                badge = {
                                    Badge {
                                        Text(
                                            text = unreadTotal.coerceAtMost(99).toString().toLocalizedDigits(
                                                androidx.compose.ui.text.intl.Locale.current.platformLocale,
                                            ),
                                        )
                                    }
                                },
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.Chat,
                                    contentDescription = stringResource(R.string.tab_messages),
                                )
                            }
                        } else {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Chat,
                                contentDescription = stringResource(R.string.tab_messages),
                            )
                        }
                    },
                    label = { Text(stringResource(R.string.tab_messages)) },
                    alwaysShowLabel = true,
                    colors = itemColors,
                )
                NavigationBarItem(
                    selected = screen == Screen.FILES,
                    onClick = { onSelect(Screen.FILES) },
                    icon = {
                        Icon(
                            imageVector = Icons.Filled.FolderOpen,
                            contentDescription = stringResource(R.string.tab_files),
                        )
                    },
                    label = { Text(stringResource(R.string.tab_files)) },
                    alwaysShowLabel = true,
                    colors = itemColors,
                )
            }
            // Deliberately outside NavigationBar: the Surface paints the
            // system-navigation region, but tab hit targets never enter it.
            Spacer(
                Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars),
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

