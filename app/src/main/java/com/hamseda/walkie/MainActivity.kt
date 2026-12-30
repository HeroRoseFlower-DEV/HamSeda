package com.hamseda.walkie

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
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
import com.hamseda.walkie.ui.loadTimedOut
import com.hamseda.walkie.ui.shouldOpenFileRequests
import com.hamseda.walkie.ui.vm.VmDeps
import com.hamseda.walkie.util.toLocalizedDigits
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.util.Locale

class MainActivity : ComponentActivity() {

    private val app get() = application as HamSedaApp
    private val managerState = mutableStateOf<SessionManager?>(null)
    private val messagingState = mutableStateOf<MessagingEngine?>(null)
    private val openFileRequests = mutableStateOf(false)

    /**
     * True when bindService() itself refused the bind (returned false:
     * the service could not be found/started). That failure is known
     * immediately, so the UI shows the retry state at once instead of
     * spinning until the load timeout.
     */
    private val serviceBindFailedState = mutableStateOf(false)

    /**
     * Theme read synchronously in [attachBaseContext] (same bounded
     * DataStore read as the language), used as the flow's initial value.
     * Defaulting the initial value to SYSTEM flashed the system theme
     * for a frame on every cold start for users who explicitly chose
     * LIGHT or DARK opposite to the system.
     */
    private var initialThemeMode = SettingsRepository.ThemeMode.SYSTEM

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            // Safe cast: a null/foreign binder must not crash startup;
            // the loading state stays until a real binder arrives.
            val local = binder as? VoiceService.LocalBinder ?: return
            serviceBindFailedState.value = false
            managerState.value = local.getManager()
            messagingState.value = local.getMessaging()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            // The connection stays registered and the system rebinds
            // when the service restarts, so this is not yet a failure:
            // the UI spins, and only if the rebind does not land within
            // the load timeout does it offer a retry (recreate, which
            // unbinds and binds afresh).
            managerState.value = null
            messagingState.value = null
        }
    }

    private fun bindVoiceService() {
        val bound = bindService(
            Intent(this, VoiceService::class.java),
            connection,
            Context.BIND_AUTO_CREATE,
        )
        if (!bound) {
            // Ignoring this used to strand the user on the startup
            // spinner forever: no binder was ever going to arrive.
            Log.w(TAG, "bindService(VoiceService) returned false")
        }
        serviceBindFailedState.value = !bound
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
        // Same bounded read for the theme, so the first composed frame
        // already uses the user's explicit LIGHT/DARK choice instead of
        // flashing SYSTEM until the flow's first emit. The DataStore
        // file was just read above, so this normally returns from cache.
        // A failed/timed-out read falls back to SYSTEM for this launch
        // only; the flow corrects it as soon as it emits.
        initialThemeMode = runCatching {
            runBlocking {
                kotlinx.coroutines.withTimeout(2000) { repo.themeFlow.first() }
            }
        }.getOrDefault(SettingsRepository.ThemeMode.SYSTEM)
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
        bindVoiceService()
        setContent {
            val themeMode by app.settings.themeFlow
                .collectAsStateWithLifecycle(initialValue = initialThemeMode)
            val darkTheme = when (themeMode) {
                SettingsRepository.ThemeMode.LIGHT -> false
                SettingsRepository.ThemeMode.DARK -> true
                SettingsRepository.ThemeMode.SYSTEM ->
                    androidx.compose.foundation.isSystemInDarkTheme()
            }
            // The Activity's edge-to-edge defaults follow the device theme.
            // HamSeda also supports an app-only light/dark override, so keep
            // status/navigation icon contrast synchronized with the rendered
            // app surfaces rather than the system-wide theme.
            val view = LocalView.current
            SideEffect {
                val insetsController = WindowCompat.getInsetsController(window, view)
                insetsController.isAppearanceLightStatusBars = !darkTheme
                insetsController.isAppearanceLightNavigationBars = !darkTheme
            }

            HamSedaTheme(darkTheme = darkTheme) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    StartupPermissionGate {
                        val manager = managerState.value
                        val messaging = messagingState.value
                        val serviceReady = manager != null && messaging != null
                        // Bound the spinner: the binder normally arrives
                        // immediately, so still-null after the timeout
                        // (service never connected, or a disconnect the
                        // system did not rebind) must offer a retry
                        // instead of spinning forever. Retry recreates
                        // the Activity (the language-change pattern),
                        // which unbinds and binds afresh; if the binder
                        // lands meanwhile, serviceReady flips and the
                        // retry state leaves on its own.
                        var serviceLoadTimedOut by remember { mutableStateOf(false) }
                        LaunchedEffect(serviceReady) {
                            serviceLoadTimedOut = false
                            if (!serviceReady) {
                                val startedAt = System.currentTimeMillis()
                                delay(APP_LOAD_TIMEOUT_MS)
                                serviceLoadTimedOut = loadTimedOut(
                                    elapsedMs = System.currentTimeMillis() - startedAt,
                                    loaded = serviceReady,
                                    timeoutMs = APP_LOAD_TIMEOUT_MS,
                                )
                            }
                        }
                        if (manager == null || messaging == null) {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (serviceLoadTimedOut || serviceBindFailedState.value) {
                                    LoadFailedContent(onRetry = { recreate() })
                                } else {
                                    CircularProgressIndicator()
                                }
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
                                onRetryLoad = { recreate() },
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
        private const val TAG = "MainActivity"
    }
}

/** How long a startup spinner may run before offering a retry. */
private const val APP_LOAD_TIMEOUT_MS = 5_000L

/**
 * Explanatory text + Retry shown when a startup load (service bind,
 * profile read) does not land within [APP_LOAD_TIMEOUT_MS], or the
 * bind is refused outright. Replaces the unbounded spinner that used
 * to strand the user with no way forward.
 */
@Composable
private fun LoadFailedContent(onRetry: () -> Unit) {
    Column(
        modifier = Modifier.padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(R.string.app_load_failed),
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
        )
        OutlinedButton(onClick = onRetry) {
            Text(stringResource(R.string.retry))
        }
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
    onRetryLoad: () -> Unit,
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
    // Bound the LOADING spinner the same way: it exits only on the
    // profile flow's first emit and Back is swallowed on this gate, so
    // a hung read used to strand the user. After the timeout offer a
    // retry (Activity recreate, recollecting the flow from scratch);
    // a late emit still navigates away on its own via the effect above.
    var profileLoadTimedOut by remember { mutableStateOf(false) }
    LaunchedEffect(screen == Screen.LOADING, ownProfileName == null) {
        profileLoadTimedOut = false
        if (screen == Screen.LOADING && ownProfileName == null) {
            val startedAt = System.currentTimeMillis()
            delay(APP_LOAD_TIMEOUT_MS)
            profileLoadTimedOut = loadTimedOut(
                elapsedMs = System.currentTimeMillis() - startedAt,
                loaded = ownProfileName != null,
                timeoutMs = APP_LOAD_TIMEOUT_MS,
            )
        }
    }
    val phase by deps.manager.phase.collectAsStateWithLifecycle()
    val sasCode by deps.manager.sasCode.collectAsStateWithLifecycle()
    val peerIdentityTrusted by deps.manager.peerIdentityTrusted.collectAsStateWithLifecycle()
    val unreadTotal by deps.messaging.unreadTotal.collectAsStateWithLifecycle()
    val pendingFileOffer by deps.messaging.fileTransfers.pendingOffer.collectAsStateWithLifecycle()

    // Incoming file offers interrupt the current content screen so the
    // receiver sees the sender and full manifest before any bytes are sent.
    // Keyed on the offer id and only on whether navigation is currently
    // blocked (profile gate / SAS pairing): keying on `screen` itself would
    // re-fire on every manual navigation and trap the user in FILES until
    // the offer resolves, and yanking the user out of PAIRING would make
    // SAS confirmation unreachable. When a blocking screen resolves, the
    // boolean flips and the pending offer navigates then.
    val offerNavBlocked = screen == Screen.LOADING ||
        screen == Screen.PROFILE_SETUP ||
        screen == Screen.PAIRING
    LaunchedEffect(pendingFileOffer?.id, offerNavBlocked) {
        if (pendingFileOffer != null && !offerNavBlocked && screen != Screen.FILES) {
            screen = Screen.FILES
        }
    }
    // Same blocking rule as incoming offers: a notification tap must not
    // yank the user out of the profile gate or SAS pairing. The request
    // stays pending (not handled) until navigation unblocks, then the
    // effect re-fires on the boolean flip and navigates.
    LaunchedEffect(openFileRequests, offerNavBlocked) {
        if (shouldOpenFileRequests(openFileRequests, offerNavBlocked)) {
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

    // Animate only the incoming page. Unlike AnimatedContent/Crossfade this
    // does not keep the previous screen composed during the transition, so
    // screen-owned work (notably PTT and discovery) is disposed immediately.
    // The animation is a single graphics-layer translation: no extra bitmap,
    // cross-screen composition, or per-frame recomposition is required.
    val enterProgress = remember { Animatable(1f) }
    val enterOffsetPx = with(LocalDensity.current) { 12.dp.toPx() }
    LaunchedEffect(screen) {
        enterProgress.snapTo(0f)
        enterProgress.animateTo(
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = 160,
                easing = FastOutSlowInEasing,
            ),
        )
    }

    Scaffold(
        bottomBar = {
            if (screen == Screen.HOME || screen == Screen.MESSAGES || screen == Screen.FILES) {
                MainBottomBar(
                    screen = screen,
                    unreadTotal = unreadTotal,
                    dark = darkTheme,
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
                .consumeWindowInsets(appliedPadding)
                .graphicsLayer {
                    translationY = enterOffsetPx * (1f - enterProgress.value)
                },
        ) {
            when (screen) {
                Screen.LOADING -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    if (profileLoadTimedOut) {
                        LoadFailedContent(onRetry = onRetryLoad)
                    } else {
                        CircularProgressIndicator()
                    }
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

@Composable
private fun MainBottomBar(
    screen: Screen,
    unreadTotal: Int,
    dark: Boolean,
    onSelect: (Screen) -> Unit,
) {
    MainNavigationBarContainer {
        NavigationBar(
            modifier = Modifier.fillMaxWidth(),
            // The parent owns and paints the complete system-navigation safe
            // area. Disable NavigationBar's implicit inset handling here so
            // the system inset is applied exactly once and stays predictable
            // across Material 3 versions and gesture / three-button modes.
            windowInsets = WindowInsets(0, 0, 0, 0),
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 2.dp,
        ) {
        NavigationBarItem(
            selected = screen == Screen.HOME,
            onClick = { onSelect(Screen.HOME) },
            icon = {
                Icon(Icons.Filled.Mic, contentDescription = null)
            },
            label = { Text(stringResource(R.string.tab_walkie)) },
        )
        NavigationBarItem(
            selected = screen == Screen.MESSAGES,
            onClick = { onSelect(Screen.MESSAGES) },
            icon = {
                BadgedBox(
                    badge = {
                        if (unreadTotal > 0) {
                            Badge(
                                containerColor = if (dark) TelegramColors.UnreadBadgeDark
                                else TelegramColors.UnreadBadgeLight,
                            ) {
                                Text(
                                    unreadTotal.toString().toLocalizedDigits(
                                        androidx.compose.ui.text.intl.Locale.current.platformLocale,
                                    ),
                                )
                            }
                        }
                    },
                ) {
                    Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = null)
                }
            },
            label = { Text(stringResource(R.string.tab_messages)) },
        )
        NavigationBarItem(
            selected = screen == Screen.FILES,
            onClick = { onSelect(Screen.FILES) },
            icon = {
                Icon(Icons.Filled.FolderOpen, contentDescription = null)
            },
            label = { Text(stringResource(R.string.tab_files)) },
        )
        }
    }
}

/**
 * Owns the system navigation safe area for the app's bottom navigation.
 *
 * The background is deliberately outside windowInsetsPadding so it continues
 * behind transparent Android navigation controls while the interactive
 * NavigationBar content is measured above them. This is shared with the
 * Compose UI test to verify inset placement independently of device mode.
 */
@Composable
internal fun MainNavigationBarContainer(
    modifier: Modifier = Modifier,
    windowInsets: WindowInsets = WindowInsets.navigationBars,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .windowInsetsPadding(windowInsets),
    ) {
        content()
    }
}
