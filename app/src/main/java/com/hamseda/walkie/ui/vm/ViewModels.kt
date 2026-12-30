package com.hamseda.walkie.ui.vm

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.hamseda.walkie.crypto.PeerIdentityStore
import com.hamseda.walkie.crypto.TrustedPeerIdentity
import com.hamseda.walkie.data.ProfilePhotoStore
import com.hamseda.walkie.data.SettingsRepository
import com.hamseda.walkie.messaging.MessagingEngine
import com.hamseda.walkie.proto.CodecId
import com.hamseda.walkie.service.VoiceService
import com.hamseda.walkie.session.SessionManager
import com.hamseda.walkie.transport.PeerDevice
import com.hamseda.walkie.transport.Transport
import com.hamseda.walkie.transport.TransportManager
import com.hamseda.walkie.transport.TransportPreference
import com.hamseda.walkie.transport.TransportState
import com.hamseda.walkie.transport.TransportType
import com.hamseda.walkie.ui.SasConfirmGuard
import com.hamseda.walkie.ui.StartGeneration
import com.hamseda.walkie.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** Dependencies every screen ViewModel needs. */
data class VmDeps(
    val appContext: Context,
    val manager: SessionManager,
    val transports: TransportManager,
    val settings: SettingsRepository,
    val messaging: MessagingEngine,
    /**
     * True while a connect/listen attempt is starting (previous session
     * winding down, service starting, phase still IDLE). Shared through
     * deps because the transport selector exists on two screens
     * (Discovery and Settings) backed by different ViewModels, and both
     * must lock while a start is in flight.
     */
    val sessionStarting: MutableStateFlow<Boolean> = MutableStateFlow(false),
)

class HomeViewModel(private val deps: VmDeps) : ViewModel() {
    val phase = deps.manager.phase
    val peerName = deps.manager.peerName
    val transportType = deps.manager.transportType
    val isTransmitting = deps.manager.isTransmitting
    val floorHolder = deps.manager.floorHolder
    val voiceLevel = deps.manager.voiceLevel
    val error = deps.manager.error
    /** Peer identity fingerprint, shown in the header during a call so the
     * skip-SAS path still surfaces a cryptographic identity (finding 7). */
    val peerIdentityFingerprint = deps.manager.peerIdentityFingerprint
    val peerIdentityTrusted = deps.manager.peerIdentityTrusted
    /** Stored peer profile (name + photo from PROFILE exchange), if any. */
    val livePeerProfile: StateFlow<MessagingEngine.PeerProfile?> =
        deps.messaging.livePeerProfile
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    /** Exposed so the screen does not reach past the VM into SettingsRepository. */
    val vibrationEnabled: StateFlow<Boolean> = deps.settings.vibrationFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    fun setPtt(pressed: Boolean) = deps.manager.setPttPressed(pressed)
    fun endSession() {
        deps.manager.endSession()
        VoiceService.stop(deps.appContext)
    }
    fun clearError() = deps.manager.clearError()
}

@OptIn(ExperimentalCoroutinesApi::class)
class DiscoveryViewModel(private val deps: VmDeps) : ViewModel() {
    val preference = deps.transports.preference
    val activeType = deps.transports.activeType
    val choiceExplanation = deps.transports.choiceExplanation
    val phase = deps.manager.phase
    val sessionRole = deps.manager.role

    private val _starting = deps.sessionStarting
    val starting: StateFlow<Boolean> = _starting.asStateFlow()
    private val startGeneration = StartGeneration()

    val peers: StateFlow<List<PeerDevice>> =
        deps.transports.activeType.flatMapLatest { type ->
            deps.transports.transportOf(type).peers
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val transportState: StateFlow<TransportState> =
        deps.transports.activeType.flatMapLatest { type ->
            deps.transports.transportOf(type).state
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TransportState.IDLE)

    val transportError =
        deps.transports.activeType.flatMapLatest { type ->
            deps.transports.transportOf(type).error
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** True when this phone can currently be found by the peer's scan. */
    val discoverable: StateFlow<Boolean> =
        deps.transports.activeType.flatMapLatest { type ->
            deps.transports.transportOf(type).discoverable
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun clearTransportError() {
        deps.transports.active.clearError()
    }

    /**
     * Brings any lingering session back to IDLE first. Without this, tapping
     * "connect" while a previous listen/connect is still winding down hits
     * SessionManager's `if (phase != IDLE) return` guard and *silently does
     * nothing* — the button looks dead.
     */
    private suspend fun restartIdle(): Boolean {
        if (deps.manager.phase.value == SessionManager.Phase.IDLE) return true
        deps.manager.endSession()
        return try {
            // Wi-Fi Direct disconnect (mode stop + removeGroup retries) can take up to ~10 s.
            withTimeout(12_000) {
                deps.manager.phase.first { it == SessionManager.Phase.IDLE }
            }
            true
        } catch (_: TimeoutCancellationException) {
            android.widget.Toast.makeText(
                deps.appContext,
                deps.appContext.getString(com.hamseda.walkie.R.string.err_restart_timeout),
                android.widget.Toast.LENGTH_LONG,
            ).show()
            false
        }
    }

    // L1: manual refresh trigger — the availability flow below only
    // recomputes when activeType changes, so Retry must nudge it too.
    private val availabilityRefresh = MutableStateFlow(0)

    val availability: StateFlow<com.hamseda.walkie.transport.Availability?> =
        combine(deps.transports.activeType, availabilityRefresh) { type, _ -> type }
            .flatMapLatest { type ->
                flowOf(deps.transports.transportOf(type).availability())
            }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun setPreference(p: TransportPreference) {
        viewModelScope.launch {
            // Not while a session is starting either: the phase is still
            // IDLE then, and switching would move the pending session to
            // a radio the user did not pick for it.
            if (_starting.value) return@launch
            if (deps.manager.phase.value != SessionManager.Phase.IDLE) return@launch
            // Switch synchronously before the first suspension so a session
            // started concurrently always captures the selected transport.
            deps.transports.setPreference(p)
            try {
                deps.settings.setTransportPreference(p)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // The live switch already happened; a failed persist must
                // not crash the app from viewModelScope.
                AppLog.log("DiscoveryVM", "transport preference persist failed: ${error.javaClass.simpleName}")
            }
        }
    }

    fun startScan() {
        // Never scan over a live/waiting session: discovery would tear
        // down the listener (hybrid refuses too, this keeps the UI honest).
        if (deps.manager.phase.value != SessionManager.Phase.IDLE || _starting.value) return
        viewModelScope.launch {
            // A permission revoked between the UI check and this call makes
            // startDiscovery throw SecurityException; uncaught in
            // viewModelScope that crashes the app instead of failing the scan.
            try {
                activeTransport().startDiscovery()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.log("DiscoveryVM", "startScan failed: ${e.javaClass.simpleName}")
            }
        }
    }

    fun stopScan() {
        viewModelScope.launch {
            try {
                activeTransport().stopDiscovery()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.log("DiscoveryVM", "stopScan failed: ${e.javaClass.simpleName}")
            }
        }
    }

    /**
     * Session start can fail after the up-to-12s [restartIdle] wait — most
     * notably ForegroundServiceStartNotAllowedException if the user
     * backgrounded the app meanwhile (API 31+). Surface it as a toast
     * instead of an uncaught crash in viewModelScope.
     */
    private fun onSessionStartFailed(where: String, e: Exception) {
        AppLog.log("DiscoveryVM", "$where failed: ${e.javaClass.simpleName}")
        // VoiceService.start() already foregrounded the service with an
        // "active" notification; if the session itself never started,
        // nothing else would ever take it down (no phase change comes),
        // leaving a phantom ongoing notification. Tear both down.
        runCatching { deps.manager.endSession() }
        VoiceService.stop(deps.appContext)
        android.widget.Toast.makeText(
            deps.appContext,
            deps.appContext.getString(com.hamseda.walkie.R.string.err_connect_failed),
            android.widget.Toast.LENGTH_LONG,
        ).show()
    }

    /** Outgoing secure session to [peer]. Starts the foreground service first. */
    fun connectPeer(peer: PeerDevice) {
        if (_starting.value) return
        _starting.value = true
        val generation = startGeneration.begin()
        viewModelScope.launch {
            try {
                if (!restartIdle()) return@launch
                // Cancelled while the previous session wound down: do not
                // start a session the user already called off.
                if (!startGeneration.isCurrent(generation)) return@launch
                val transport = activeTransport()
                // Reset transport state before the session collector attaches.
                // Wi-Fi Direct overrides this without sending asynchronous
                // stopPeerDiscovery(), which can race connect() and yield ERROR(0).
                transport.prepareForConnect()
                VoiceService.start(deps.appContext)
                deps.manager.startOutgoing(transport, peer, CodecId.OPUS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onSessionStartFailed("connectPeer", e)
            } finally {
                // Only the current attempt owns the flag: a cancelled
                // attempt finishing late must not clear a newer start's.
                if (startGeneration.isCurrent(generation)) _starting.value = false
            }
        }
    }

    /** Listen for an incoming connection on the active transport. */
    fun listenForIncoming(onListeningReady: (() -> Unit)? = null) {
        // Already waiting for an incoming peer: do not restart the session
        // (restartIdle would end the wait). Just re-fire the ready
        // callback so the caller can re-request discoverability.
        if (deps.manager.phase.value == SessionManager.Phase.CONNECTING_TRANSPORT &&
            deps.manager.role.value == SessionManager.Role.INCOMING &&
            deps.transports.active.state.value ==
                TransportState.IDLE
        ) {
            onListeningReady?.invoke()
            return
        }
        if (_starting.value) return
        _starting.value = true
        val generation = startGeneration.begin()
        viewModelScope.launch {
            try {
                // Do not present a new listening attempt as active if the prior
                // session failed to finish teardown and the manager is not IDLE.
                if (!restartIdle()) return@launch
                if (!startGeneration.isCurrent(generation)) return@launch

                val transport = activeTransport()
                // Switch roles before starting the receiver. Wi-Fi Direct overrides
                // this so modern startListening() cannot race stopPeerDiscovery().
                transport.prepareForListen()
                VoiceService.start(deps.appContext)
                deps.manager.acceptIncoming(transport, CodecId.OPUS) {
                    onListeningReady?.let { ready ->
                        // Activity-result launchers must be invoked on the UI thread.
                        viewModelScope.launch(Dispatchers.Main.immediate) {
                            // Not after a cancel: popping the Bluetooth
                            // discoverability dialog for a listen the user
                            // already stopped would be a surprise prompt.
                            if (startGeneration.isCurrent(generation)) ready()
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onSessionStartFailed("listenForIncoming", e)
            } finally {
                if (startGeneration.isCurrent(generation)) _starting.value = false
            }
        }
    }

    /** Stops waiting/connecting and returns everything to idle. */
    fun cancelSession() {
        // Invalidate any start still waiting in restartIdle so it cannot
        // resurrect a session after this cancel, and free the starting
        // flag so the user can immediately try the other role.
        startGeneration.invalidate()
        _starting.value = false
        deps.manager.endSession()
        VoiceService.stop(deps.appContext)
    }

    fun refreshAvailability() {
        // Retrying availability must not change the selected radio beneath an
        // active session; only recompute AUTO_RECOMMEND while idle.
        if (deps.manager.phase.value == SessionManager.Phase.IDLE) {
            deps.transports.refreshRecommendation()
        }
        availabilityRefresh.value += 1
    }

    private fun activeTransport(): Transport = deps.transports.active
}

class PairingViewModel(private val deps: VmDeps) : ViewModel() {
    val sasCode = deps.manager.sasCode
    val peerConfirmed = deps.manager.peerSasConfirmed
    val phase = deps.manager.phase
    val peerIdentityFingerprint = deps.manager.peerIdentityFingerprint
    val peerIdentityTrusted = deps.manager.peerIdentityTrusted

    // One confirmation per code: after "match" the waiting row shifts the
    // buttons, and the second half of a double-tap must not land on
    // "mismatch" and abort the session just approved.
    private val confirmGuard = SasConfirmGuard()

    init {
        viewModelScope.launch {
            sasCode.collect { code -> if (code == null) confirmGuard.reset() }
        }
    }

    fun confirm(match: Boolean) {
        if (!confirmGuard.tryConfirm(sasCode.value)) return
        deps.manager.confirmSas(match)
    }
    fun cancel() {
        deps.manager.endSession()
        VoiceService.stop(deps.appContext)
    }
}

/** One consistent snapshot of every persisted setting the screen shows. */
data class SettingsUiState(
    val transportPreference: TransportPreference,
    val speakerphone: Boolean,
    val vibration: Boolean,
    val readReceipts: Boolean,
    val profileName: String,
    val theme: SettingsRepository.ThemeMode,
    val language: String,
    val downloadTreeUri: String?,
)

class SettingsViewModel(private val deps: VmDeps) : ViewModel() {
    // Bumped by retrySettingsLoad() to restart the settings collection
    // when the first emit never arrives (hung DataStore read / dead
    // collector): without it the screen's spinner — and a retry button
    // that only re-rendered — could never recover.
    private val settingsLoadRetry = MutableStateFlow(0)

    fun retrySettingsLoad() {
        settingsLoadRetry.value += 1
    }

    /**
     * Null until DataStore's first emit. The previous per-setting
     * stateIn defaults (AUTO / all-on / SYSTEM / system language / no
     * custom folder) were shown as if they were the user's choices for
     * the first frames — and a fast tap in that window wrote a value
     * based on a state that was never real. The screen shows a loading
     * indicator instead of lying defaults. One combined snapshot also
     * keeps downloadTreeUri's genuine null (no custom folder)
     * distinguishable from "not loaded yet".
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val uiState: StateFlow<SettingsUiState?> = settingsLoadRetry.flatMapLatest {
        combineSettings()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private fun combineSettings() = combine(
        deps.settings.transportPreferenceFlow,
        deps.settings.speakerphoneFlow,
        deps.settings.vibrationFlow,
        deps.settings.readReceiptsFlow,
        deps.settings.profileNameFlow,
    ) { transport, speaker, vibrate, receipts, name ->
        PartialSettings(transport, speaker, vibrate, receipts, name)
    }.combine(deps.settings.themeFlow) { partial, theme -> partial to theme }
        .combine(deps.settings.languageFlow) { (partial, theme), language ->
            Triple(partial, theme, language)
        }
        .combine(deps.settings.downloadTreeUriFlow) { (partial, theme, language), treeUri ->
            SettingsUiState(
                transportPreference = partial.transportPreference,
                speakerphone = partial.speakerphone,
                vibration = partial.vibration,
                readReceipts = partial.readReceipts,
                profileName = partial.profileName,
                theme = theme,
                language = language,
                downloadTreeUri = treeUri,
            )
        }

    private data class PartialSettings(
        val transportPreference: TransportPreference,
        val speakerphone: Boolean,
        val vibration: Boolean,
        val readReceipts: Boolean,
        val profileName: String,
    )

    private val photoStore = ProfilePhotoStore(deps.appContext)
    private val _photoTick = MutableStateFlow(0L)
    val profilePhotoRevision: StateFlow<Long> = _photoTick.asStateFlow()
    val profilePhotoPath: StateFlow<String?> = _photoTick
        .map { photoStore.ownPhotoFile()?.absolutePath }
        .flowOn(Dispatchers.IO) // disk stat off the main thread
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun refreshProfilePhoto() {
        // Increment, not wall-clock: two refreshes inside one millisecond
        // produced the same value, StateFlow conflated it, and the photo
        // path was never re-stated.
        _photoTick.value += 1L
    }

    val phase = deps.manager.phase

    /** A connect/listen attempt is starting; transport switching locks. */
    val sessionStarting: StateFlow<Boolean> = deps.sessionStarting.asStateFlow()

    /** Active radio type; exposed so the screen does not reach into TransportManager directly. */
    val activeTransportType: StateFlow<TransportType> = deps.transports.activeType

    // Single shared instance via the session manager (created by the
    // service), not a second store: both are SharedPreferences-backed, but
    // one instance keeps the DI graph consistent.
    private val identityStore: PeerIdentityStore = deps.manager.peerIdentityStore
    // Null until the first load finishes: an empty-list initial value
    // rendered "no trusted devices" before the store was even read.
    private val _trustedPeers = MutableStateFlow<List<TrustedPeerIdentity>?>(null)
    /** Trusted peer identities, loaded off the main thread (SharedPreferences I/O). */
    val trustedPeers: StateFlow<List<TrustedPeerIdentity>?> = _trustedPeers.asStateFlow()

    init {
        refreshTrustedPeers()
    }

    fun refreshTrustedPeers() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                _trustedPeers.value = identityStore.listTrustedPeers()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Uncaught here crashed the app; leaving the value null
                // spun the section forever. Empty is the degraded state
                // (next resume retries the load).
                AppLog.log("SettingsVM", "trusted peers load failed: ${error.javaClass.simpleName}")
                if (_trustedPeers.value == null) _trustedPeers.value = emptyList()
            }
        }
    }

    fun forgetPeer(identityIdHex: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (identityStore.forgetPeer(identityIdHex)) {
                    _trustedPeers.value = identityStore.listTrustedPeers()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.log("SettingsVM", "forget peer failed: ${error.javaClass.simpleName}")
            }
        }
    }

    /**
     * Settings writes are fire-and-forget from the UI, but a DataStore
     * I/O failure must not escape viewModelScope and crash the app; the
     * combined uiState simply keeps showing the last persisted value.
     */
    private fun launchSettingsWrite(operation: String, write: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                write()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.log("SettingsVM", "$operation failed: ${error.javaClass.simpleName}")
            }
        }
    }

    fun setTransportPreference(p: TransportPreference) {
        launchSettingsWrite("transport preference") {
            if (deps.sessionStarting.value) return@launchSettingsWrite
            if (deps.manager.phase.value != SessionManager.Phase.IDLE) return@launchSettingsWrite
            // Transport changes are immediate; persist after selection so the
            // currently active session cannot be silently moved to another radio.
            deps.transports.setPreference(p)
            deps.settings.setTransportPreference(p)
        }
    }

    fun setSpeakerphone(on: Boolean) =
        launchSettingsWrite("speakerphone") { deps.settings.setSpeakerphone(on) }

    fun setVibration(on: Boolean) =
        launchSettingsWrite("vibration") { deps.settings.setVibration(on) }

    fun setReadReceipts(on: Boolean) =
        launchSettingsWrite("read receipts") { deps.settings.setReadReceipts(on) }

    fun setDownloadTreeUri(uri: String?) =
        launchSettingsWrite("download folder") { deps.settings.setDownloadTreeUri(uri) }

    fun setTheme(mode: SettingsRepository.ThemeMode) =
        launchSettingsWrite("theme") { deps.settings.setTheme(mode) }

    fun setLanguage(code: String, onChanged: () -> Unit) {
        launchSettingsWrite("language") {
            // No-op when the tapped option is already the active
            // language (round-7 L13): Material's selectable fires
            // onClick even for the selected row, and the unconditional
            // write + onChanged() used to recreate the whole activity
            // for a tap that changed nothing.
            if (deps.settings.languageFlow.first() == code) return@launchSettingsWrite
            deps.settings.setLanguage(code)
            // Only recreate once the write actually landed; recreating
            // after a failed write would reload the old language.
            onChanged()
        }
    }
}

@Suppress("UNCHECKED_CAST")
class VmFactory(private val deps: VmDeps) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T = when {
        modelClass.isAssignableFrom(HomeViewModel::class.java) -> HomeViewModel(deps)
        modelClass.isAssignableFrom(DiscoveryViewModel::class.java) -> DiscoveryViewModel(deps)
        modelClass.isAssignableFrom(PairingViewModel::class.java) -> PairingViewModel(deps)
        modelClass.isAssignableFrom(SettingsViewModel::class.java) -> SettingsViewModel(deps)
        modelClass.isAssignableFrom(MessagesViewModel::class.java) -> MessagesViewModel(deps)
        modelClass.isAssignableFrom(ProfileViewModel::class.java) -> ProfileViewModel(deps)
        else -> throw IllegalArgumentException("unknown VM ${modelClass.name}")
    } as T
}
