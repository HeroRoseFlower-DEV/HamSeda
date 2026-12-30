package com.hamseda.walkie.transfer

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import com.hamseda.walkie.data.SettingsRepository
import com.hamseda.walkie.proto.MessageType
import com.hamseda.walkie.session.SessionManager
import com.hamseda.walkie.transport.TransportType
import com.hamseda.walkie.util.AppLog
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

enum class TransferDirection { SENT, RECEIVED }
enum class TransferStatus { PREPARING, TRANSFERRING, COMPLETE, FAILED, REJECTED }

data class IncomingFileOfferItem(
    val id: String,
    val fileName: String,
    val sizeBytes: Long,
    val mimeType: String,
    val sha256: String?,
)

data class IncomingFileOffer(
    val id: String,
    val senderAlias: String,
    val deviceModel: String?,
    val deviceType: String?,
    val certificateFingerprint: String?,
    val files: List<IncomingFileOfferItem>,
    val totalSizeBytes: Long,
    val receivedAt: Long = System.currentTimeMillis(),
)

data class FileTransferRecord(
    val id: String,
    val name: String,
    val mimeType: String,
    val sizeBytes: Long,
    val direction: TransferDirection,
    val status: TransferStatus,
    val progress: Float = 0f,
    val uri: String? = null,
    val detail: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
)

data class FileTransferUiState(
    val sessionActive: Boolean = false,
    val wifiDirect: Boolean = false,
    val localServerReady: Boolean = false,
    val peerReady: Boolean = false,
    val sending: Boolean = false,
    val error: String? = null,
    val message: String = "Connect to a trusted peer over Wi-Fi Direct to transfer files.",
) {
    val canSend: Boolean
        get() = sessionActive && wifiDirect && localServerReady && peerReady && !sending
}

private data class LocalSendEndpoint(
    val address: Inet4Address,
    val port: Int,
    val certificate: X509Certificate,
)

private object LocalSendEndpointCodec {
    private const val VERSION: Byte = 1
    private const val MAX_CERTIFICATE_BYTES = 2_048

    fun encode(address: InetAddress, port: Int, certificate: X509Certificate): ByteArray {
        require(address is Inet4Address && address.isSiteLocalAddress && !address.isLoopbackAddress) {
            "LocalSend requires a Wi-Fi Direct IPv4 address"
        }
        require(port in 1..65_535)
        val addressBytes = address.address
        val certificateBytes = certificate.encoded
        require(certificateBytes.size in 1..MAX_CERTIFICATE_BYTES)
        return ByteBuffer.allocate(1 + 4 + 2 + 2 + certificateBytes.size)
            .order(ByteOrder.BIG_ENDIAN)
            .put(VERSION)
            .put(addressBytes)
            .putShort(port.toShort())
            .putShort(certificateBytes.size.toShort())
            .put(certificateBytes)
            .array()
    }

    fun decode(payload: ByteArray): LocalSendEndpoint {
        require(payload.size in 10..(10 + MAX_CERTIFICATE_BYTES)) { "invalid file-transfer endpoint size" }
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        require(buffer.get() == VERSION) { "unsupported file-transfer endpoint version" }
        val addressBytes = ByteArray(4).also(buffer::get)
        val address = InetAddress.getByAddress(addressBytes) as? Inet4Address
            ?: throw IllegalArgumentException("endpoint is not IPv4")
        require(address.isSiteLocalAddress && !address.isLoopbackAddress && !address.isAnyLocalAddress) {
            "endpoint address is not a private Wi-Fi Direct address"
        }
        val port = buffer.short.toInt() and 0xFFFF
        require(port in 1..65_535)
        val certSize = buffer.short.toInt() and 0xFFFF
        require(certSize in 1..MAX_CERTIFICATE_BYTES && buffer.remaining() == certSize)
        val certificateBytes = ByteArray(certSize).also(buffer::get)
        val certificate = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certificateBytes)) as X509Certificate
        certificate.checkValidity()
        return LocalSendEndpoint(address, port, certificate)
    }
}

/**
 * Session-tagged holder for the peer's LocalSend endpoint.
 *
 * An endpoint frame can legitimately be dequeued before the phase
 * collector runs onSessionStarted for that same session, so an offer
 * arriving while no session is active is kept as *pending* and adopted
 * by [beginSession] only when it was tagged with the identical session
 * object (and peer id). An offer tagged with any other session while
 * one is active is stale and rejected, so a previous peer's address /
 * pinned TLS certificate can never carry into the next session.
 * [invalidate] (Bluetooth session, startup failure) and [clearAll]
 * (session end) drop the endpoint; after [invalidate], further offers
 * for that session are refused until the next [beginSession].
 *
 * All transitions are guarded by one lock; [currentFor] only ever
 * returns an endpoint that was adopted for the caller's exact session.
 */
internal class SessionTaggedEndpoint<T> {
    private val lock = Any()
    private var activeSession: Any? = null
    private var accepting: Boolean = false
    private var endpointSession: Any? = null
    private var endpointPeerId: String? = null
    private var endpoint: T? = null

    /**
     * Stores [value] tagged with ([session], [peerId]). Returns false
     * when a different session is already active (stale frame) or when
     * offers for [session] were invalidated (Bluetooth / start failure).
     */
    fun offer(session: Any, peerId: String, value: T): Boolean = synchronized(lock) {
        val active = activeSession
        if (active != null && active !== session) return@synchronized false
        if (active === session && !accepting) return@synchronized false
        endpointSession = session
        endpointPeerId = peerId
        endpoint = value
        true
    }

    /**
     * Marks [session] active and adopts a pending endpoint only if it
     * was tagged with this exact session object and [peerId]; anything
     * else is cleared. With [acceptEndpoint] false (Bluetooth) the
     * endpoint is always cleared and later offers are refused.
     * Returns the adopted endpoint, if any.
     */
    fun beginSession(session: Any, peerId: String, acceptEndpoint: Boolean): T? =
        synchronized(lock) {
            activeSession = session
            accepting = acceptEndpoint
            if (!acceptEndpoint || endpointSession !== session || endpointPeerId != peerId) {
                clearEndpointLocked()
            }
            endpoint
        }

    /** Drops the endpoint and refuses further offers for the active session. */
    fun invalidate() {
        synchronized(lock) {
            accepting = false
            clearEndpointLocked()
        }
    }

    /** Session ended: no active session, no endpoint. Next offer is pending. */
    fun clearAll() {
        synchronized(lock) {
            activeSession = null
            accepting = false
            clearEndpointLocked()
        }
    }

    /** Clears the endpoint only if it is still the one tagged [session]/[value]. */
    fun clearIfCurrent(session: Any, value: T) {
        synchronized(lock) {
            if (endpointSession === session && endpoint === value) clearEndpointLocked()
        }
    }

    /** The adopted endpoint for exactly [session], or null. Never a pending one. */
    fun currentFor(session: Any?): T? = synchronized(lock) {
        if (session != null && activeSession === session && endpointSession === session) {
            endpoint
        } else {
            null
        }
    }

    fun isActiveSession(session: Any): Boolean = synchronized(lock) {
        activeSession === session
    }

    /**
     * peerReady is true only for the endpoint adopted by the currently
     * active session while that session is up on Wi-Fi Direct with the
     * local listener running.
     */
    fun isReadyFor(
        session: Any?,
        sessionActive: Boolean,
        wifiDirect: Boolean,
        localServerReady: Boolean,
    ): Boolean = sessionActive && wifiDirect && localServerReady &&
        currentFor(session) != null

    private fun clearEndpointLocked() {
        endpointSession = null
        endpointPeerId = null
        endpoint = null
    }
}

/**
 * Lifecycle of one approved upload ticket. The COMMITTING/COMMITTED
 * states exist so a session close / sender cancel racing the final
 * publish cannot flip a saved file's record to FAILED: whoever wins
 * the CAS out of UPLOADING decides — [tryBeginCommit] (the upload
 * publishes) or [tryFail] (close/cancel reports failure and the upload
 * must then not publish). FAILED tickets may be claimed again while
 * their upload session still exists, preserving token-retry semantics.
 */
internal class UploadTicketState {
    enum class State { AVAILABLE, UPLOADING, COMMITTING, COMMITTED, FAILED }

    private val state = AtomicReference(State.AVAILABLE)

    val current: State get() = state.get()
    val isInFlight: Boolean
        get() = current == State.UPLOADING || current == State.COMMITTING
    val isCommittingOrCommitted: Boolean
        get() = current == State.COMMITTING || current == State.COMMITTED

    /** Claims the ticket for an upload attempt; false if already in flight/committed. */
    fun tryClaim(): Boolean =
        state.compareAndSet(State.AVAILABLE, State.UPLOADING) ||
            state.compareAndSet(State.FAILED, State.UPLOADING)

    /** UPLOADING -> COMMITTING. False means close/cancel already failed it. */
    fun tryBeginCommit(): Boolean =
        state.compareAndSet(State.UPLOADING, State.COMMITTING)

    fun markCommitted() {
        state.set(State.COMMITTED)
    }

    /**
     * Marks the ticket FAILED unless it is committing/committed (the
     * file is being / has been saved) or already failed. Returns true
     * only for the caller that should report the failure.
     */
    fun tryFail(): Boolean {
        while (true) {
            val current = state.get()
            if (current == State.COMMITTING || current == State.COMMITTED ||
                current == State.FAILED
            ) {
                return false
            }
            if (state.compareAndSet(current, State.FAILED)) return true
        }
    }

    /**
     * COMMITTING -> FAILED, for the upload that owns the commit when
     * publishing itself throws. External close/cancel must never use
     * this; they go through [tryFail] and skip committing tickets.
     */
    fun failAfterCommitError(): Boolean =
        state.compareAndSet(State.COMMITTING, State.FAILED)

    /** Releases a claim abandoned by coroutine cancellation before commit. */
    fun releaseClaim() {
        state.compareAndSet(State.UPLOADING, State.AVAILABLE)
    }
}

/**
 * LocalSend v2.2 upload engine for an already paired two-phone HamSeda
 * session. Endpoint details are signalled over the existing authenticated
 * HamSeda control channel; file bytes use LocalSend's HTTPS upload API over
 * the Wi-Fi Direct link. Bluetooth RFCOMM is deliberately not used here.
 */
class LocalSendTransferEngine internal constructor(
    context: Context,
    private val settings: SettingsRepository,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext
    // Key generation is deferred until a Wi-Fi Direct file-transfer session;
    // a Keystore failure must not prevent voice/chat from starting.
    private val identity by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { LocalSendTlsIdentity() }
    private val storage = LocalSendStorage(appContext, settings)
    // Atomic send claim: canSend's !sending check-then-set was not
    // atomic, so two concurrent sendFiles calls (engine scope is
    // multi-threaded) could both pass and interleave two offers.
    private val sendInFlight = AtomicBoolean(false)
    // Guards manager/server/localPort transitions against session
    // start/end races. Endpoint state itself is guarded by the lock
    // inside SessionTaggedEndpoint; this lock is always taken first.
    private val sessionLock = Any()
    @Volatile private var manager: SessionManager? = null
    @Volatile private var server: LocalSendHttpServer? = null
    @Volatile private var localPort: Int = 0
    // Incremented (under sessionLock) on every session start/end/failure
    // transition. An onSessionStarted that suspends in listener start
    // captures its generation and must not publish server/state, nor
    // report failure, once a newer transition has superseded it.
    @Volatile private var sessionGeneration: Long = 0
    @Volatile private var sendJob: Job? = null
    private val activeClientSockets = ConcurrentHashMap.newKeySet<SSLSocket>()
    private val peerEndpoint = SessionTaggedEndpoint<LocalSendEndpoint>()

    private val _state = MutableStateFlow(FileTransferUiState())
    val state: StateFlow<FileTransferUiState> = _state.asStateFlow()

    private val _records = MutableStateFlow<List<FileTransferRecord>>(emptyList())
    val records: StateFlow<List<FileTransferRecord>> = _records.asStateFlow()

    private val _pendingOffer = MutableStateFlow<IncomingFileOffer?>(null)
    val pendingOffer: StateFlow<IncomingFileOffer?> = _pendingOffer.asStateFlow()

    /** Approval is the only path that releases upload tokens to the sender. */
    fun approveIncomingOffer(offerId: String, selectedFileIds: Set<String>): Boolean =
        server?.approveIncomingOffer(offerId, selectedFileIds) ?: false

    fun rejectIncomingOffer(offerId: String): Boolean =
        server?.rejectIncomingOffer(offerId) ?: false

    private fun publishIncomingOffer(offer: IncomingFileOffer?) {
        _pendingOffer.value = offer
        if (offer == null) FileTransferNotification.cancel(appContext)
        else FileTransferNotification.show(appContext, offer)
    }

    suspend fun onSessionStarted(session: SessionManager) {
        val wifiDirect = session.transportType.value == TransportType.WIFI_DIRECT
        val adopted: LocalSendEndpoint?
        val generation: Long
        synchronized(sessionLock) {
            generation = ++sessionGeneration
            // A previous session's upload must not continue into this one.
            stopSendingLocked()
            stopServerLocked()
            localPort = 0
            manager = session
            // Adopt a pending endpoint only if it was tagged with this
            // exact session object and peer (legitimate early arrival:
            // the frame was dequeued before this phase collector ran).
            // Anything from a previous session/peer, and anything at
            // all on Bluetooth, is cleared here.
            adopted = peerEndpoint.beginSession(
                session = session,
                peerId = resolvedPeerId(session),
                acceptEndpoint = wifiDirect,
            )
            _state.value = if (wifiDirect) {
                FileTransferUiState(
                    sessionActive = true,
                    wifiDirect = true,
                    message = "Starting the secure file service…",
                )
            } else {
                FileTransferUiState(
                    sessionActive = true,
                    wifiDirect = false,
                    message = "File transfer requires Wi-Fi Direct. Bluetooth remains available for voice and chat.",
                )
            }
        }
        if (!wifiDirect) return

        var newServer: LocalSendHttpServer? = null
        try {
            val addressText = session.localTransportAddress
                ?: throw IOException("Wi-Fi Direct local address is unavailable")
            val address = InetAddress.getByName(addressText) as? Inet4Address
                ?: throw IOException("Wi-Fi Direct did not provide an IPv4 address")
            if (!address.isSiteLocalAddress || address.isLoopbackAddress) {
                throw IOException("Wi-Fi Direct returned an invalid local address")
            }
            // Revalidate an early-arriving endpoint now that the local P2P
            // interface is known. A mismatch drops only that endpoint; it
            // must not take the whole file service down with it.
            if (adopted != null) {
                runCatching { requireSameWifiDirectSubnet(address, adopted.address) }
                    .onFailure {
                        peerEndpoint.clearIfCurrent(session, adopted)
                        AppLog.log(
                            "HamSedaFileTransfer",
                            "early peer endpoint outside Wi-Fi Direct subnet; dropped",
                        )
                    }
            }

            val created = LocalSendHttpServer(
                identity = identity,
                storage = storage,
                scope = scope,
                // Pin only the endpoint adopted for THIS session object: a
                // pending/stale endpoint for another session is invisible.
                expectedPeerCertificate = { peerEndpoint.currentFor(session)?.certificate },
                expectedPeerAddress = { peerEndpoint.currentFor(session)?.address?.hostAddress },
                onReceived = ::onFileReceived,
                onPendingOfferChanged = ::publishIncomingOffer,
                onIncomingApproved = ::onIncomingFilesApproved,
                onTransferProgress = ::onIncomingTransferProgress,
                onTransferFailed = ::onIncomingTransferFailed,
            )
            newServer = created
            // Assign BEFORE start() suspends, so a concurrent
            // onSessionEnded/onSessionStartFailed closes this exact
            // listener instead of leaking a bound socket nobody owns.
            val supersededBeforeStart = synchronized(sessionLock) {
                if (generation != sessionGeneration || manager !== session) {
                    true
                } else {
                    server = created
                    false
                }
            }
            if (supersededBeforeStart) {
                created.close()
                return
            }
            val port = created.start(address)
            val supersededAfterStart = synchronized(sessionLock) {
                if (generation != sessionGeneration || manager !== session ||
                    server !== created
                ) {
                    if (server === created) {
                        server = null
                        localPort = 0
                    }
                    true
                } else {
                    localPort = port
                    _state.value = FileTransferUiState(
                        sessionActive = true,
                        wifiDirect = true,
                        localServerReady = true,
                        message = "Secure file service is ready. Waiting for the paired phone.",
                    )
                    false
                }
            }
            if (supersededAfterStart) {
                // Ended/superseded while the listener was starting; do
                // not resurrect its server or UI state.
                created.close()
                return
            }
            AppLog.log("HamSedaFileTransfer", "secure HTTPS listener ready on P2P interface (port=$port)")

            val endpointPayload = LocalSendEndpointCodec.encode(address, port, identity.certificate)
            try {
                if (!session.sendMessagingFrame(MessageType.FILE_TRANSFER_ENDPOINT, endpointPayload)) {
                    throw IOException("Could not publish the secure file endpoint")
                }
            } finally {
                endpointPayload.fill(0)
            }
            refreshReadyState()
        } catch (cancelled: CancellationException) {
            // Cleanup must run even though this coroutine is cancelled,
            // or the bound listener leaks with nobody owning it.
            withContext(NonCancellable) { cleanupStartedServer(newServer) }
            throw cancelled
        } catch (error: Exception) {
            val superseded = withContext(NonCancellable) {
                cleanupStartedServer(newServer)
                synchronized(sessionLock) {
                    generation != sessionGeneration || manager !== session
                }
            }
            if (superseded) {
                // A newer transition owns the UI state now; reporting
                // this failure would tear the new session down.
                AppLog.log(
                    "HamSedaFileTransfer",
                    "superseded file-service start failed; ignoring: ${error.javaClass.simpleName}",
                )
                return
            }
            throw error
        }
    }

    /** Closes a partially started listener and unpublishes it if still current. */
    private fun cleanupStartedServer(created: LocalSendHttpServer?) {
        if (created == null) return
        synchronized(sessionLock) {
            if (server === created) {
                server = null
                localPort = 0
            }
        }
        created.close()
    }

    /**
     * Cancels the tracked send job and closes in-flight client sockets
     * (cancellation alone cannot interrupt blocking socket I/O).
     * Caller must hold [sessionLock].
     */
    private fun stopSendingLocked() {
        sendJob?.cancel()
        sendJob = null
        activeClientSockets.forEach { runCatching { it.close() } }
        activeClientSockets.clear()
    }

    /**
     * Registers a client socket for session-end teardown. A socket
     * opened by a superseded generation closes itself immediately.
     */
    private fun trackClientSocket(socket: SSLSocket, generation: Long) {
        activeClientSockets += socket
        if (generation != sessionGeneration) {
            activeClientSockets -= socket
            runCatching { socket.close() }
        }
    }

    private fun untrackClientSocket(socket: SSLSocket) {
        activeClientSockets -= socket
    }

    /** Mirrors MessagingEngine's peer-id resolution for frame tagging. */
    private fun resolvedPeerId(session: SessionManager): String =
        session.peerIdentityFingerprint.value?.takeIf { it.isNotEmpty() }
            ?: session.peerName.value.takeIf { it.isNotEmpty() }
            ?: "peer"

    private fun requireSameWifiDirectSubnet(local: Inet4Address, peer: Inet4Address) {
        val localBytes = local.address
        val peerBytes = peer.address
        // Android Wi-Fi Direct uses a private /24 P2P subnet.
        require((0..2).all { localBytes[it] == peerBytes[it] }) {
            "peer file endpoint is outside the Wi-Fi Direct subnet"
        }
    }

    /**
     * Endpoint frame from the authenticated control channel, tagged by
     * MessagingEngine with the [session] object and [peerId] it was
     * delivered under. Frames that are stale (session already ended,
     * Bluetooth transport, different peer) are dropped without touching
     * current state; a frame for the live Wi-Fi Direct session may
     * arrive before onSessionStarted and is then held pending adoption
     * by that exact session object.
     */
    fun onPeerEndpointFrame(payload: ByteArray, session: SessionManager?, peerId: String) {
        if (session == null ||
            session.phase.value != SessionManager.Phase.IN_SESSION ||
            session.transportType.value != TransportType.WIFI_DIRECT ||
            peerId != resolvedPeerId(session)
        ) {
            AppLog.log("HamSedaFileTransfer", "stale/non-Wi-Fi-Direct peer endpoint frame dropped")
            return
        }
        try {
            val decoded = LocalSendEndpointCodec.decode(payload)
            val localAddress = session.localTransportAddress
                ?.let { runCatching { InetAddress.getByName(it) as? Inet4Address }.getOrNull() }
            if (localAddress != null) {
                requireSameWifiDirectSubnet(localAddress, decoded.address)
            }
            if (!peerEndpoint.offer(session, peerId, decoded)) {
                // A different session is already active (or this one was
                // invalidated by a startup failure): never overwrite the
                // live session's pinned endpoint with a stale frame.
                AppLog.log("HamSedaFileTransfer", "peer endpoint for non-active session dropped")
                return
            }
            AppLog.log("HamSedaFileTransfer", "peer endpoint accepted; mutual TLS identity pinned for this session")
            refreshReadyState()
        } catch (error: Exception) {
            AppLog.log("HamSedaFileTransfer", "peer endpoint rejected: ${error.javaClass.simpleName}")
            android.util.Log.w(TAG, "rejected file-transfer endpoint", error)
            // Keep any previously accepted endpoint for this session;
            // only surface the error when none is pinned.
            refreshReadyState()
            if (peerEndpoint.currentFor(session) == null && manager === session) {
                _state.update {
                    it.copy(message = "The peer sent an invalid file-transfer endpoint.")
                }
            }
        }
    }

    fun onSessionEnded() {
        synchronized(sessionLock) {
            // Invalidate any onSessionStarted still suspended in
            // listener start; it will close its server and not publish.
            sessionGeneration++
            manager = null
            peerEndpoint.clearAll()
            localPort = 0
            publishIncomingOffer(null)
            stopServerLocked()
            stopSendingLocked()
            _state.value = FileTransferUiState()
        }
    }

    /** Publish startup failures to the Files UI and release any partial listener. */
    fun onSessionStartFailed(error: Exception) {
        val current: SessionManager?
        synchronized(sessionLock) {
            if (_state.value.localServerReady && server != null) {
                // A newer session already started successfully; this
                // failure belongs to a superseded start and must not
                // tear the live listener down.
                AppLog.log(TAG, "ignoring stale file-service start failure")
                return
            }
            sessionGeneration++
            stopServerLocked()
            stopSendingLocked()
            localPort = 0
            // Clear the endpoint and refuse late offers for this session:
            // with no listener running, nothing may stay pinned.
            peerEndpoint.invalidate()
            publishIncomingOffer(null)
            current = manager
            val active = current?.phase?.value == SessionManager.Phase.IN_SESSION
            val isWifiDirect = current?.transportType?.value == TransportType.WIFI_DIRECT
            val detail = error.message?.takeIf { it.isNotBlank() } ?: "Secure file service failed to start"
            _state.value = FileTransferUiState(
                sessionActive = active,
                wifiDirect = isWifiDirect,
                error = detail,
                message = "Secure file service failed to start. Reconnect both phones and try again.",
            )
        }
        AppLog.log(TAG, "secure file service startup failed: ${error.javaClass.simpleName}")
        android.util.Log.w(TAG, "secure LocalSend startup failed", error)
    }

    /** Surfaces the per-offer file cap without taking any URI grants first. */
    fun rejectOversizedSelection() {
        _state.update { it.copy(error = "A single file offer can contain at most $MAX_FILES_PER_OFFER files.") }
    }

    /**
     * Starts a batch on the long-lived MessagingEngine scope rather than a screen scope.
     * Rotation or navigation away from the Files page therefore cannot cancel an upload.
     * Persistable SAF grants are released after the batch finishes or is cancelled.
     */
    fun sendFilesInBackground(uris: List<Uri>) {
        val job = scope.launch {
            try {
                sendFiles(uris)
            } finally {
                uris.forEach { uri ->
                    runCatching {
                        appContext.contentResolver.releasePersistableUriPermission(
                            uri,
                            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    }
                }
            }
        }
        synchronized(sessionLock) { sendJob = job }
        job.invokeOnCompletion {
            synchronized(sessionLock) {
                if (sendJob === job) sendJob = null
            }
        }
    }

    suspend fun sendFiles(uris: List<Uri>) {
        if (!sendInFlight.compareAndSet(false, true)) {
            _state.update { it.copy(message = "A file transfer is already in progress.") }
            return
        }
        try {
            sendFilesClaimed(uris)
        } finally {
            sendInFlight.set(false)
        }
    }

    private suspend fun sendFilesClaimed(uris: List<Uri>) {
        val session = manager
        // Only the endpoint adopted for this exact session may be used.
        val endpoint = peerEndpoint.currentFor(session)
        if (session == null || session.phase.value != SessionManager.Phase.IN_SESSION ||
            endpoint == null || !_state.value.canSend
        ) {
            _state.update { it.copy(message = "Connect both phones over Wi-Fi Direct before sending files.") }
            return
        }
        if (uris.isEmpty()) return
        if (uris.size > MAX_FILES_PER_OFFER) {
            rejectOversizedSelection()
            return
        }

        _state.update { it.copy(sending = true, error = null, message = "Preparing the complete file offer…") }
        android.util.Log.i(TAG, "document selection accepted: count=${uris.size}")
        AppLog.log("HamSedaFileTransfer", "document selection accepted: count=${uris.size}")
        val items = mutableListOf<LocalSendUploadItem>()

        try {
            // Inspect the entire selection first. One prepare-upload request then
            // presents the receiver with the complete batch before any byte moves.
            for (uri in uris) {
                if (manager !== session || session.phase.value != SessionManager.Phase.IN_SESSION) {
                    throw IOException("The secure session ended during file preparation")
                }
                val metadata = inspectUri(uri)
                items += LocalSendUploadItem(metadata, uri)
                upsertRecord(
                    FileTransferRecord(
                        id = metadata.id,
                        name = metadata.fileName,
                        mimeType = metadata.fileType,
                        sizeBytes = metadata.size,
                        direction = TransferDirection.SENT,
                        status = TransferStatus.PREPARING,
                    ),
                )
            }
            if (items.isEmpty()) return

            val generation = sessionGeneration
            val client = LocalSendHttpClient(
                context = appContext,
                identity = identity,
                endpoint = endpoint,
                localPort = localPort,
                alias = settings.profileNameFlow.first().ifBlank { "HamSeda" },
                trackSocket = { socket -> trackClientSocket(socket, generation) },
                untrackSocket = ::untrackClientSocket,
            )
            client.uploadBatch(
                items = items,
                onProgress = { id, sent, total ->
                    updateRecord(id) {
                        it.copy(
                            status = TransferStatus.TRANSFERRING,
                            progress = if (total == 0L) 1f
                            else (sent.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f),
                            updatedAt = System.currentTimeMillis(),
                        )
                    }
                },
                onFileComplete = { id ->
                    updateRecord(id) {
                        it.copy(status = TransferStatus.COMPLETE, progress = 1f, updatedAt = System.currentTimeMillis())
                    }
                    AppLog.log("HamSedaFileTransfer", "upload completed and receiver acknowledged file id=$id")
                },
                onFileRejected = { id ->
                    updateRecord(id) {
                        it.copy(
                            status = TransferStatus.REJECTED,
                            detail = "The receiver did not select this file",
                            updatedAt = System.currentTimeMillis(),
                        )
                    }
                },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            items.forEach { item ->
                updateRecord(item.metadata.id) { current ->
                    if (current.status == TransferStatus.COMPLETE || current.status == TransferStatus.REJECTED) current
                    else current.copy(
                        status = if (error.message?.contains("receiver rejected", ignoreCase = true) == true)
                            TransferStatus.REJECTED else TransferStatus.FAILED,
                        detail = error.message ?: "The receiver rejected or could not complete this offer",
                        updatedAt = System.currentTimeMillis(),
                    )
                }
            }
            _state.update { it.copy(error = error.message ?: "File transfer failed") }
            AppLog.log("HamSedaFileTransfer", "file offer failed: ${error.javaClass.simpleName}")
            android.util.Log.w(TAG, "LocalSend batch upload failed", error)
        } finally {
            _state.update { it.copy(sending = false) }
            refreshReadyState()
        }
    }

    private suspend fun inspectUri(uri: Uri): LocalSendFileMetadata = withContext(Dispatchers.IO) {
        var name = "shared-file"
        var declaredSize: Long? = null
        appContext.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0) name = cursor.getString(nameIndex) ?: name
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                    declaredSize = cursor.getLong(sizeIndex)
                }
            }
        }
        val mime = appContext.contentResolver.getType(uri)
            ?.takeIf { it.contains('/') }
            ?: "application/octet-stream"
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        val input = appContext.contentResolver.openInputStream(uri)
            ?: throw IOException("Could not open the selected file")
        input.use { stream ->
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            try {
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    count = Math.addExact(count, read.toLong())
                    digest.update(buffer, 0, read)
                }
            } finally {
                buffer.fill(0)
            }
        }
        // Some DocumentsProviders report -1 for unknown size; that is not
        // evidence the file changed (AttachmentStore treats it the same).
        if (declaredSize != null && declaredSize >= 0L && declaredSize != count) {
            throw IOException("The selected file changed while it was being inspected")
        }
        // Byte-wise truncation: a 180-char Persian name is ~360 UTF-8
        // bytes and cannot be saved under the receiver's filename limit.
        val safeName = truncateFileNameToUtf8Bytes(
            name.replace(Regex("[\\\\/\\u0000-\\u001F]"), "_").trim(),
        ).ifBlank { "shared-file" }
        LocalSendFileMetadata(
            id = UUID.randomUUID().toString(),
            fileName = safeName,
            size = count,
            fileType = mime.take(128),
            sha256 = digest.digest().toHex(),
        )
    }

    private fun onIncomingFilesApproved(files: List<LocalSendFileMetadata>) {
        files.forEach { metadata ->
            upsertRecord(
                FileTransferRecord(
                    id = metadata.id,
                    name = metadata.fileName,
                    mimeType = metadata.fileType,
                    sizeBytes = metadata.size,
                    direction = TransferDirection.RECEIVED,
                    status = TransferStatus.PREPARING,
                ),
            )
        }
    }

    private fun onIncomingTransferProgress(metadata: LocalSendFileMetadata, receivedBytes: Long) {
        updateRecord(metadata.id) {
            // A late progress tick must not resurrect a saved file.
            if (it.status == TransferStatus.COMPLETE) return@updateRecord it
            it.copy(
                status = TransferStatus.TRANSFERRING,
                progress = if (metadata.size == 0L) 1f
                else (receivedBytes.toDouble() / metadata.size.toDouble()).toFloat().coerceIn(0f, 1f),
                updatedAt = System.currentTimeMillis(),
            )
        }
    }

    private fun onIncomingTransferFailed(metadata: LocalSendFileMetadata, reason: String?) {
        updateRecord(metadata.id) {
            // Never flip a saved file to FAILED: close/cancel racing the
            // commit may report failure after onFileReceived landed.
            if (it.status == TransferStatus.COMPLETE) return@updateRecord it
            it.copy(
                status = TransferStatus.FAILED,
                detail = reason?.takeIf { value -> value.isNotBlank() } ?: "The incoming file could not be verified or saved",
                updatedAt = System.currentTimeMillis(),
            )
        }
    }

    private fun onFileReceived(metadata: LocalSendFileMetadata, uri: Uri) {
        upsertRecord(
            FileTransferRecord(
                id = metadata.id,
                name = metadata.fileName,
                mimeType = metadata.fileType,
                sizeBytes = metadata.size,
                direction = TransferDirection.RECEIVED,
                status = TransferStatus.COMPLETE,
                progress = 1f,
                uri = uri.toString(),
            ),
        )
    }

    private fun upsertRecord(record: FileTransferRecord) {
        _records.update { current ->
            (listOf(record) + current.filterNot { it.id == record.id }).take(MAX_HISTORY)
        }
    }

    private fun updateRecord(id: String, transform: (FileTransferRecord) -> FileTransferRecord) {
        _records.update { current -> current.map { if (it.id == id) transform(it) else it } }
    }

    private fun refreshReadyState() {
        val session = manager
        _state.update {
            // peerReady requires the endpoint adopted for the current
            // session object while it is active on Wi-Fi Direct with
            // the local listener up — a stale/pending endpoint is not
            // readiness.
            val endpointReady = peerEndpoint.isReadyFor(
                session = session,
                sessionActive = it.sessionActive,
                wifiDirect = it.wifiDirect,
                localServerReady = it.localServerReady,
            )
            it.copy(
                peerReady = endpointReady,
                message = when {
                    !it.sessionActive -> "Connect to a trusted peer over Wi-Fi Direct to transfer files."
                    !it.wifiDirect -> "File transfer requires Wi-Fi Direct. Bluetooth remains available for voice and chat."
                    !it.localServerReady -> "Starting the secure file service…"
                    !endpointReady -> "Waiting for the paired phone's secure file service."
                    else -> "End-to-end paired. Files are transferred over HTTPS and saved without at-rest encryption."
                },
            )
        }
    }

    /** Caller must hold [sessionLock]. */
    private fun stopServerLocked() {
        server?.close()
        server = null
    }

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it) }

    private suspend fun Flow<String>.valueOrDefault(default: String): String =
        first().ifBlank { default }

    companion object {
        const val MAX_FILES_PER_OFFER = 32
        private const val TAG = "LocalSendTransfer"
        private const val MAX_HISTORY = 100
        private const val COPY_BUFFER_BYTES = 64 * 1024
    }
}

private data class LocalSendUploadItem(
    val metadata: LocalSendFileMetadata,
    val uri: Uri,
)

private data class HttpRequest(
    val method: String,
    val target: String,
    val headers: Map<String, String>,
)

private data class HttpResponse(
    val status: Int,
    val body: ByteArray,
    val headers: Map<String, String>,
)

private object LocalSendHttp {
    const val MAX_HEADER_BYTES = 16 * 1024
    const val MAX_JSON_BYTES = 512 * 1024

    fun readRequest(input: java.io.InputStream): HttpRequest {
        val requestLine = readLine(input) ?: throw IOException("missing HTTP request line")
        val parts = requestLine.split(' ')
        if (parts.size != 3 || parts[2] != "HTTP/1.1") {
            throw IOException("unsupported HTTP request line")
        }
        val headers = readHeaders(input)
        return HttpRequest(parts[0].uppercase(), parts[1], headers)
    }

    fun readResponse(input: java.io.InputStream): HttpResponse {
        val statusLine = readLine(input) ?: throw IOException("missing HTTP response")
        val parts = statusLine.split(' ')
        if (parts.size < 2 || !parts[0].startsWith("HTTP/1.")) {
            throw IOException("invalid HTTP response")
        }
        val status = parts[1].toIntOrNull() ?: throw IOException("invalid HTTP status")
        val headers = readHeaders(input)
        val length = headers["content-length"]?.toLongOrNull() ?: 0L
        if (length !in 0..MAX_JSON_BYTES.toLong()) {
            throw IOException("unexpected HTTP response body length")
        }
        val body = ByteArray(length.toInt())
        readExactly(input, body)
        return HttpResponse(status, body, headers)
    }

    fun contentLength(headers: Map<String, String>): Long =
        headers["content-length"]?.toLongOrNull()
            ?.takeIf { it >= 0L }
            ?: throw IOException("Content-Length is required")

    fun readBody(input: java.io.InputStream, length: Long, limit: Int = MAX_JSON_BYTES): ByteArray {
        if (length !in 0..limit.toLong()) throw IOException("HTTP request body is too large")
        return ByteArray(length.toInt()).also { readExactly(input, it) }
    }

    fun readExactly(input: java.io.InputStream, target: ByteArray) {
        var offset = 0
        while (offset < target.size) {
            val count = input.read(target, offset, target.size - offset)
            if (count < 0) throw IOException("truncated HTTP body")
            if (count == 0) continue
            offset += count
        }
    }

    fun writeResponse(
        output: java.io.OutputStream,
        status: Int,
        body: ByteArray = ByteArray(0),
        contentType: String = "application/json; charset=utf-8",
    ) {
        val reason = when (status) {
            200 -> "OK"
            204 -> "No Content"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            409 -> "Conflict"
            411 -> "Length Required"
            413 -> "Content Too Large"
            415 -> "Unsupported Media Type"
            422 -> "Unprocessable Content"
            500 -> "Internal Server Error"
            507 -> "Insufficient Storage"
            else -> "Error"
        }
        val header = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(StandardCharsets.US_ASCII))
        if (body.isNotEmpty()) output.write(body)
        output.flush()
    }

    fun query(target: String): Pair<String, Map<String, String>> {
        val uri = URI(target)
        val query = mutableMapOf<String, String>()
        uri.rawQuery.orEmpty().split('&').filter { it.isNotBlank() }.forEach { pair ->
            val index = pair.indexOf('=')
            val key = URLDecoder.decode(if (index < 0) pair else pair.substring(0, index), "UTF-8")
            val value = URLDecoder.decode(if (index < 0) "" else pair.substring(index + 1), "UTF-8")
            query[key] = value
        }
        return uri.rawPath to query
    }

    fun encodeQuery(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun readHeaders(input: java.io.InputStream): Map<String, String> {
        val headers = linkedMapOf<String, String>()
        var consumed = 0
        while (true) {
            val line = readLine(input) ?: throw IOException("truncated HTTP headers")
            consumed += line.length + 2
            if (consumed > MAX_HEADER_BYTES) throw IOException("HTTP headers are too large")
            if (line.isEmpty()) break
            val separator = line.indexOf(':')
            if (separator <= 0) throw IOException("malformed HTTP header")
            val name = line.substring(0, separator).trim().lowercase()
            val value = line.substring(separator + 1).trim()
            if (name == "content-length" && headers.containsKey(name)) {
                throw IOException("duplicate Content-Length")
            }
            headers[name] = value
        }
        if (headers.containsKey("transfer-encoding")) {
            throw IOException("chunked HTTP requests are not supported")
        }
        return headers
    }

    private fun readLine(input: java.io.InputStream): String? {
        val bytes = ByteArrayOutputStream()
        while (bytes.size() <= 8 * 1024) {
            val next = input.read()
            if (next < 0) {
                if (bytes.size() == 0) return null
                throw IOException("truncated HTTP line")
            }
            if (next == '\n'.code) {
                val value = bytes.toByteArray()
                val length = if (value.isNotEmpty() && value.last() == '\r'.code.toByte()) value.size - 1 else value.size
                return String(value, 0, length, StandardCharsets.ISO_8859_1)
            }
            bytes.write(next)
        }
        throw IOException("HTTP line is too long")
    }
}

private class LocalSendHttpServer(
    private val identity: LocalSendTlsIdentity,
    private val storage: LocalSendStorage,
    private val scope: CoroutineScope,
    private val expectedPeerCertificate: () -> X509Certificate?,
    private val expectedPeerAddress: () -> String?,
    private val onReceived: (LocalSendFileMetadata, Uri) -> Unit,
    private val onPendingOfferChanged: (IncomingFileOffer?) -> Unit,
    private val onIncomingApproved: (List<LocalSendFileMetadata>) -> Unit,
    private val onTransferProgress: (LocalSendFileMetadata, Long) -> Unit,
    private val onTransferFailed: (LocalSendFileMetadata, String?) -> Unit,
) {
    private data class UploadTicket(
        val metadata: LocalSendFileMetadata,
        val token: String,
        val state: UploadTicketState = UploadTicketState(),
    )
    private data class UploadSession(
        val createdAt: Long,
        val files: ConcurrentHashMap<String, UploadTicket>,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
    ) {
        /** Last upload activity; an approved session the sender abandons
         *  expires on inactivity instead of blocking new offers for an hour. */
        @Volatile var lastActivityAt: Long = createdAt
    }
    private sealed interface UploadOfferDecision {
        data class Accepted(val sessionId: String, val tokens: Map<String, String>) : UploadOfferDecision
        data object Rejected : UploadOfferDecision
    }
    private data class WaitingUploadOffer(
        val offer: IncomingFileOffer,
        val metadata: List<LocalSendFileMetadata>,
        val decision: CompletableDeferred<UploadOfferDecision>,
    )

    private val pendingOfferLock = Any()
    private var waitingOffer: WaitingUploadOffer? = null
    private val sessions = ConcurrentHashMap<String, UploadSession>()
    private val activeSockets = ConcurrentHashMap.newKeySet<SSLSocket>()
    private val concurrentRequests = Semaphore(MAX_CONCURRENT_REQUESTS)
    @Volatile private var listener: SSLServerSocket? = null
    @Volatile private var acceptJob: Job? = null
    // Set first thing in close(). start()/accept re-check it after
    // publishing the listener / registering a socket, so a close that
    // races startup or accept cannot leak a bound listener or a
    // registered-but-never-closed client socket.
    private val stopping = AtomicBoolean(false)

    suspend fun start(bindAddress: Inet4Address): Int = withContext(Dispatchers.IO) {
        if (stopping.get()) throw IOException("LocalSend listener closed before start")
        val sslContext = identity.createContext(expectedPeerCertificate)
        val serverSocket = sslContext.serverSocketFactory.createServerSocket(
            0,
            MAX_BACKLOG,
            bindAddress,
        ) as SSLServerSocket
        try {
            serverSocket.needClientAuth = true
            serverSocket.enabledProtocols = serverSocket.supportedProtocols.filter {
                it == "TLSv1.2" || it == "TLSv1.3"
            }.toTypedArray()
            if (serverSocket.enabledProtocols.isEmpty()) {
                throw IOException("This Android device does not support TLS 1.2")
            }
            // Publish, then re-check stopping: if close() ran before
            // this assignment it saw no listener to close, so this
            // start must close the socket itself (and vice versa).
            listener = serverSocket
            if (stopping.get()) throw IOException("LocalSend listener closed during start")
            acceptJob = scope.launch(Dispatchers.IO) {
                while (true) {
                    val socket = try {
                        serverSocket.accept() as SSLSocket
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (closed: Exception) {
                        if (stopping.get() || listener !== serverSocket) break
                        android.util.Log.w(TAG, "LocalSend listener stopped", closed)
                        break
                    }
                    // Accept raced close(): never register a socket
                    // that close() has already swept past.
                    if (stopping.get() || listener !== serverSocket) {
                        runCatching { socket.close() }
                        break
                    }
                    activeSockets += socket
                    if (stopping.get() || listener !== serverSocket) {
                        activeSockets -= socket
                        runCatching { socket.close() }
                        break
                    }
                    scope.launch(Dispatchers.IO) {
                        try {
                            concurrentRequests.withPermit {
                                handle(socket)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            // A failed TLS handshake or malformed/aborted HTTP request is
                            // a per-connection failure, never an uncaught coroutine crash.
                            android.util.Log.w(TAG, "LocalSend client connection failed", error)
                        } finally {
                            activeSockets -= socket
                            runCatching { socket.close() }
                        }
                    }
                }
            }
            if (stopping.get()) {
                acceptJob?.cancel()
                throw IOException("LocalSend listener closed during start")
            }
            serverSocket.localPort
        } catch (error: Throwable) {
            // Any throw after bind (protocol setup, close race,
            // cancellation) closes the socket: no bound listener may
            // outlive a failed start.
            if (listener === serverSocket) listener = null
            runCatching { serverSocket.close() }
            throw error
        }
    }

    fun approveIncomingOffer(offerId: String, selectedFileIds: Set<String>): Boolean =
        synchronized(pendingOfferLock) {
            val pending = waitingOffer ?: return@synchronized false
            if (pending.offer.id != offerId || pending.decision.isCompleted || sessions.isNotEmpty() ||
                System.currentTimeMillis() - pending.offer.receivedAt >= OFFER_DECISION_TIMEOUT_MS
            ) {
                return@synchronized false
            }
            val selected = pending.metadata.filter { it.id in selectedFileIds }
            if (selected.isEmpty() || selected.size != selectedFileIds.size) return@synchronized false

            val tickets = ConcurrentHashMap<String, UploadTicket>()
            val tokens = linkedMapOf<String, String>()
            selected.forEach { metadata ->
                val token = randomToken()
                tickets[metadata.id] = UploadTicket(metadata, token)
                tokens[metadata.id] = token
            }
            val sessionId = UUID.randomUUID().toString()
            val uploadSession = UploadSession(System.currentTimeMillis(), tickets)
            sessions[sessionId] = uploadSession
            onIncomingApproved(selected)
            if (!pending.decision.complete(UploadOfferDecision.Accepted(sessionId, tokens))) {
                sessions.remove(sessionId, uploadSession)
                tickets.values.forEach { ticket ->
                    failTicket(ticket, "The file offer expired before approval could be completed")
                }
                return@synchronized false
            }
            true
        }

    fun rejectIncomingOffer(offerId: String): Boolean = synchronized(pendingOfferLock) {
        val pending = waitingOffer ?: return@synchronized false
        if (pending.offer.id != offerId || pending.decision.isCompleted) return@synchronized false
        pending.decision.complete(UploadOfferDecision.Rejected)
    }

    fun close() {
        // First, so a racing start()/accept re-check sees it and
        // closes its own socket instead of leaking it.
        stopping.set(true)
        synchronized(pendingOfferLock) {
            waitingOffer?.decision?.complete(UploadOfferDecision.Rejected)
            waitingOffer = null
            onPendingOfferChanged(null)
        }
        val current = listener
        listener = null
        acceptJob?.cancel()
        acceptJob = null
        runCatching { current?.close() }
        activeSockets.forEach { runCatching { it.close() } }
        activeSockets.clear()
        sessions.values.forEach { transfer ->
            transfer.cancelled.set(true)
            transfer.files.values.forEach { ticket ->
                // Skips COMMITTING/COMMITTED: a file mid-publish when the
                // session ends is still saved and reported COMPLETE.
                failTicket(ticket, "The secure connection ended before this file was received")
            }
        }
        sessions.clear()
    }

    /**
     * Reports [ticket] failed only if this call wins the transition to
     * FAILED. Committing/committed tickets (file being saved / saved)
     * and already-failed tickets are skipped, so close/cancel/prune
     * can never flip a saved file's record to FAILED.
     */
    private fun failTicket(ticket: UploadTicket, reason: String?) {
        if (ticket.state.tryFail()) onTransferFailed(ticket.metadata, reason)
    }

    /** Like [failTicket], plus the committing owner's own commit error. */
    private fun failOwnTicket(ticket: UploadTicket, reason: String?) {
        if (ticket.state.tryFail() || ticket.state.failAfterCommitError()) {
            onTransferFailed(ticket.metadata, reason)
        }
    }

    private suspend fun handle(socket: SSLSocket) {
        try {
            socket.soTimeout = SOCKET_TIMEOUT_MS
            socket.startHandshake()
            val expectedAddress = expectedPeerAddress()
            if (expectedAddress != null && socket.inetAddress.hostAddress != expectedAddress) {
                throw IOException("TLS peer IP does not match the paired Wi-Fi Direct endpoint")
            }
            val peerCert = socket.session.peerCertificates.firstOrNull() as? X509Certificate
                ?: throw IOException("TLS client certificate is missing")
            val pinned = expectedPeerCertificate()
                ?: throw IOException("No paired TLS identity has been received")
            if (!MessageDigest.isEqual(peerCert.encoded, pinned.encoded)) {
                throw IOException("TLS client certificate does not match the paired device")
            }

            val input = socket.inputStream
            val output = socket.outputStream
            val request = LocalSendHttp.readRequest(input)
            val (path, query) = LocalSendHttp.query(request.target)
            AppLog.log(TAG, "authenticated TLS request received: ${request.method} $path")
            when {
                request.method == "GET" && path == INFO_PATH -> {
                    LocalSendHttp.writeResponse(output, 200, infoJson().toByteArray(StandardCharsets.UTF_8))
                }
                request.method == "POST" && path == REGISTER_PATH -> {
                    val length = LocalSendHttp.contentLength(request.headers)
                    LocalSendHttp.readBody(input, length)
                    LocalSendHttp.writeResponse(output, 200, infoJson().toByteArray(StandardCharsets.UTF_8))
                }
                request.method == "POST" && path == PREPARE_UPLOAD_PATH -> {
                    val length = LocalSendHttp.contentLength(request.headers)
                    val body = LocalSendHttp.readBody(input, length)
                    val result = prepareUpload(body, peerCert)
                    LocalSendHttp.writeResponse(output, 200, result.toByteArray(StandardCharsets.UTF_8))
                }
                request.method == "POST" && path == UPLOAD_PATH -> {
                    handleUpload(query, request.headers, input, output)
                }
                request.method == "POST" && path == CANCEL_PATH -> {
                    val sessionId = query["sessionId"] ?: throw HttpStatusException(400)
                    val cancelledTransfer = sessions.remove(sessionId)
                    if (cancelledTransfer != null) {
                        cancelledTransfer.cancelled.set(true)
                        cancelledTransfer.files.values.forEach { ticket ->
                            failTicket(ticket, "The sender cancelled the file batch")
                        }
                    }
                    LocalSendHttp.writeResponse(output, 200)
                }
                else -> LocalSendHttp.writeResponse(output, 404)
            }
        } catch (_: org.json.JSONException) {
            runCatching {
                if (socket.isConnected && !socket.isClosed) {
                    LocalSendHttp.writeResponse(socket.outputStream, 400)
                }
            }
        } catch (_: IllegalArgumentException) {
            // Malformed request target / query encoding (URI parsing,
            // URLDecoder): client error, not 500.
            runCatching {
                if (socket.isConnected && !socket.isClosed) {
                    LocalSendHttp.writeResponse(socket.outputStream, 400)
                }
            }
        } catch (failure: HttpStatusException) {
            runCatching {
                if (socket.isConnected && !socket.isClosed) {
                    LocalSendHttp.writeResponse(socket.outputStream, failure.status)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // TLS handshake and request parsing used to happen before the
            // HTTP error boundary. On Android this could escape the IO launch
            // when the other phone closed a socket or rejected mutual TLS.
            AppLog.log(TAG, "TLS/HTTP request failed: ${error.javaClass.simpleName}")
            android.util.Log.w(TAG, "LocalSend TLS/HTTP connection rejected", error)
            runCatching {
                if (socket.isConnected && !socket.isClosed) {
                    LocalSendHttp.writeResponse(socket.outputStream, 500)
                }
            }
        }
    }

    private suspend fun prepareUpload(body: ByteArray, peerCertificate: X509Certificate): String {
        pruneSessions()
        // Malformed JSON / missing fields are the sender's error (400),
        // not a server fault (500): the sender UI reports them
        // differently, and a 500 invited pointless retries.
        val root = try {
            JSONObject(String(body, StandardCharsets.UTF_8))
        } catch (error: org.json.JSONException) {
            throw HttpStatusException(400)
        }
        val info = root.getJSONObject("info")
        if (info.optString("protocol") != "https" ||
            !info.optString("version").startsWith("2.")
        ) throw HttpStatusException(415)
        val filesJson = root.getJSONObject("files")
        if (filesJson.length() !in 1..MAX_FILES_PER_SESSION) throw HttpStatusException(400)

        val metadata = mutableListOf<LocalSendFileMetadata>()
        val offerFiles = mutableListOf<IncomingFileOfferItem>()
        var totalSize = 0L
        val keys = filesJson.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val dto = filesJson.getJSONObject(key)
            val id = dto.getString("id")
            if (id != key || id.isBlank() || id.length > 128) throw HttpStatusException(400)
            val size = dto.getLong("size")
            if (size < 0L) throw HttpStatusException(400)
            totalSize = try {
                Math.addExact(totalSize, size)
            } catch (_: ArithmeticException) {
                throw HttpStatusException(400)
            }
            val rawName = dto.getString("fileName")
            // Generous char cap, then byte-wise truncation below: a long
            // Persian name from a standard LocalSend client must be
            // shortened to fit Android's filename limit, not rejected.
            if (rawName.isBlank() || rawName.length > 1024) throw HttpStatusException(400)
            val name = truncateFileNameToUtf8Bytes(
                rawName.replace(Regex("[\\\\/\\u0000-\\u001F]"), "_").trim(),
            ).ifBlank { "received-file" }
            val mime = dto.optString("fileType", "application/octet-stream")
                .takeIf { it.length in 3..128 && it.contains('/') && it.none { ch -> ch.isWhitespace() } }
                ?: "application/octet-stream"
            val hash = dto.optString("sha256").takeIf { it.isNotBlank() }
            if (hash != null && !hash.matches(Regex("[0-9a-fA-F]{64}"))) {
                throw HttpStatusException(400)
            }
            val safeHash = hash?.lowercase()
            metadata += LocalSendFileMetadata(id, name, size, mime, safeHash)
            offerFiles += IncomingFileOfferItem(id, name, size, mime, safeHash)
        }

        // Reject before the receiver is even asked when the declared batch
        // cannot fit in free space (with margin); accepting it would only
        // fail mid-upload after filling the volume.
        val availableBytes = storage.availableSpaceBytes()
        if (availableBytes != null && !transferFitsInAvailableSpace(totalSize, availableBytes)) {
            AppLog.log(
                TAG,
                "prepare-upload rejected: declaredBytes=$totalSize, availableBytes=$availableBytes",
            )
            throw HttpStatusException(507)
        }

        val senderAlias = info.optString("alias", "Nearby device")
            .replace(Regex("[\\u0000-\\u001F]"), " ")
            .trim().take(64).ifBlank { "Nearby device" }
        val deviceModel = info.optString("deviceModel")
            .replace(Regex("[\\u0000-\\u001F]"), " ")
            .trim()
            .takeIf { it.isNotBlank() }?.take(128)
        val deviceType = info.optString("deviceType")
            .takeIf { it in setOf("mobile", "desktop", "web", "headless", "server") }
        val fingerprint = MessageDigest.getInstance("SHA-256")
            .digest(peerCertificate.encoded)
            .toHex()
        val offer = IncomingFileOffer(
            id = UUID.randomUUID().toString(),
            senderAlias = senderAlias,
            deviceModel = deviceModel,
            deviceType = deviceType,
            certificateFingerprint = fingerprint,
            files = offerFiles,
            totalSizeBytes = totalSize,
        )
        val pending = WaitingUploadOffer(offer, metadata, CompletableDeferred())

        synchronized(pendingOfferLock) {
            if (stopping.get() || listener == null || waitingOffer != null || sessions.isNotEmpty()) {
                throw HttpStatusException(409)
            }
            waitingOffer = pending
            onPendingOfferChanged(offer)
        }

        try {
            // LocalSend's prepare-upload response is deliberately withheld until
            // the human receiver approves. No session or per-file token exists
            // before this decision; a rejected or expired offer receives 403.
            val decision = withTimeoutOrNull(OFFER_DECISION_TIMEOUT_MS) {
                pending.decision.await()
            } ?: throw HttpStatusException(403)

            return when (decision) {
                is UploadOfferDecision.Accepted -> JSONObject()
                    .put("sessionId", decision.sessionId)
                    .put("files", JSONObject().apply {
                        decision.tokens.forEach { (id, token) -> put(id, token) }
                    })
                    .toString()
                UploadOfferDecision.Rejected -> throw HttpStatusException(403)
            }
        } finally {
            synchronized(pendingOfferLock) {
                if (waitingOffer === pending) {
                    waitingOffer = null
                    onPendingOfferChanged(null)
                }
            }
        }
    }

    private suspend fun handleUpload(
        query: Map<String, String>,
        headers: Map<String, String>,
        input: java.io.InputStream,
        output: java.io.OutputStream,
    ) {
        val sessionId = query["sessionId"] ?: throw HttpStatusException(400)
        val fileId = query["fileId"] ?: throw HttpStatusException(400)
        val token = query["token"] ?: throw HttpStatusException(400)
        val transfer = sessions[sessionId] ?: throw HttpStatusException(403)
        val ticket = transfer.files[fileId] ?: throw HttpStatusException(403)
        if (!constantTimeEquals(ticket.token, token)) throw HttpStatusException(403)
        if (!ticket.state.tryClaim()) throw HttpStatusException(409)
        transfer.lastActivityAt = System.currentTimeMillis()

        var pending: PendingDownload? = null
        var committed = false
        var receivedBytes = 0L
        try {
            val contentLength = try {
                LocalSendHttp.contentLength(headers)
            } catch (error: Exception) {
                failOwnTicket(ticket, "The upload did not include a valid Content-Length")
                throw error
            }
            if (contentLength != ticket.metadata.size) {
                failOwnTicket(ticket, "The announced file size does not match the upload")
                throw HttpStatusException(400)
            }

            // Free space may have shrunk since the offer was approved; recheck
            // this file before creating its destination.
            val availableBytes = storage.availableSpaceBytes()
            if (availableBytes != null &&
                !transferFitsInAvailableSpace(ticket.metadata.size, availableBytes)
            ) {
                failOwnTicket(ticket, "Not enough free space to save this file")
                throw HttpStatusException(507)
            }

            pending = try {
                storage.createPending(ticket.metadata)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                throw HttpStatusException(507)
            }
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            var remaining = contentLength
            try {
                while (remaining > 0L) {
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (read < 0) throw IOException("truncated LocalSend upload")
                    if (read == 0) continue
                    pending.output.write(buffer, 0, read)
                    digest.update(buffer, 0, read)
                    receivedBytes += read
                    remaining -= read
                    transfer.lastActivityAt = System.currentTimeMillis()
                    onTransferProgress(ticket.metadata, receivedBytes)
                }
            } finally {
                buffer.fill(0)
            }
            if (transfer.cancelled.get() || sessions[sessionId] !== transfer) {
                throw HttpStatusException(403)
            }
            val actualHash = digest.digest().toHex()
            val expectedHash = ticket.metadata.sha256
            if (expectedHash != null && !constantTimeEquals(expectedHash, actualHash)) {
                throw HttpStatusException(422)
            }
            // Committing (e.g. copying out of SAF staging) can take a
            // while for a large file; it is activity, not abandonment.
            transfer.lastActivityAt = System.currentTimeMillis()
            // Claim the commit: if close/cancel already failed this
            // ticket, publishing must not happen; if this CAS wins,
            // close/cancel skip the ticket and the saved file stands.
            if (!ticket.state.tryBeginCommit()) throw HttpStatusException(403)
            val publishedUri = pending.commit()
            ticket.state.markCommitted()
            committed = true
            transfer.files.remove(fileId)
            if (transfer.files.isEmpty()) sessions.remove(sessionId, transfer)
            // Post-commit steps are best-effort: the file is saved, so a
            // broken response socket must never flip it to FAILED.
            runCatching { onReceived(ticket.metadata.copy(sha256 = actualHash), publishedUri) }
                .onFailure {
                    AppLog.log(TAG, "post-commit receive callback failed: ${it.javaClass.simpleName}")
                }
            runCatching { LocalSendHttp.writeResponse(output, 200) }
                .onFailure {
                    AppLog.log(TAG, "post-commit upload response failed: ${it.javaClass.simpleName}")
                }
        } catch (cancelled: CancellationException) {
            if (committed) {
                AppLog.log(TAG, "upload cancelled after commit; saved file stands")
            } else {
                if (ticket.state.failAfterCommitError()) {
                    onTransferFailed(ticket.metadata, "The incoming file transfer was cancelled")
                } else {
                    ticket.state.releaseClaim()
                }
                throw cancelled
            }
        } catch (failure: HttpStatusException) {
            if (committed) {
                AppLog.log(TAG, "upload failed after commit; saved file stands")
            } else {
                failOwnTicket(
                    ticket,
                    "The incoming file was rejected or failed verification",
                )
                throw failure
            }
        } catch (error: Exception) {
            if (committed) {
                AppLog.log(
                    TAG,
                    "upload failed after commit (${error.javaClass.simpleName}); saved file stands",
                )
            } else {
                failOwnTicket(ticket, error.message)
                throw error
            }
        } finally {
            if (!committed) pending?.abort()
        }
    }

    private fun infoJson(): String = JSONObject()
        .put("alias", "HamSeda")
        .put("version", "2.2")
        .put("deviceModel", Build.MANUFACTURER + " " + Build.MODEL)
        .put("deviceType", "mobile")
        .put("fingerprint", identity.fingerprintHex)
        .put("port", listener?.localPort ?: 0)
        .put("protocol", "https")
        .put("download", false)
        .toString()

    /**
     * Expires sessions with no upload activity for
     * [SESSION_INACTIVITY_TIMEOUT_MS]. Runs when a new offer arrives, so an
     * approved-but-abandoned session (sender vanished before uploading)
     * stops blocking new offers within minutes instead of an hour, while
     * a genuinely active long transfer is never expired mid-flight.
     */
    private fun pruneSessions() {
        val cutoff = System.currentTimeMillis() - SESSION_INACTIVITY_TIMEOUT_MS
        sessions.entries.forEach { (sessionId, transfer) ->
            // An uploading/committing ticket means a transfer is in
            // flight right now; never expire that out from under it.
            val uploadInFlight = transfer.files.values.any { it.state.isInFlight }
            if (!uploadInFlight && transfer.lastActivityAt < cutoff &&
                sessions.remove(sessionId, transfer)
            ) {
                transfer.cancelled.set(true)
                AppLog.log(TAG, "expired abandoned upload session after inactivity")
                transfer.files.values.forEach { ticket ->
                    failTicket(
                        ticket,
                        "The sender did not upload this file; the offer expired",
                    )
                }
            }
        }
    }

    private fun randomToken(): String {
        val bytes = ByteArray(TOKEN_BYTES)
        SecureRandom().nextBytes(bytes)
        return android.util.Base64.encodeToString(
            bytes,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING,
        ).also { bytes.fill(0) }
    }

    private fun constantTimeEquals(left: String, right: String): Boolean =
        MessageDigest.isEqual(
            left.toByteArray(StandardCharsets.UTF_8),
            right.toByteArray(StandardCharsets.UTF_8),
        )

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private class HttpStatusException(val status: Int) : Exception()

    private companion object {
        const val TAG = "LocalSendHttpServer"
        const val SOCKET_TIMEOUT_MS = 180_000
        const val MAX_BACKLOG = 4
        const val MAX_CONCURRENT_REQUESTS = 2
        const val MAX_FILES_PER_SESSION = 32
        const val TOKEN_BYTES = 32
        const val OFFER_DECISION_TIMEOUT_MS = 120_000L
        const val SESSION_INACTIVITY_TIMEOUT_MS = 5 * 60 * 1000L
        const val COPY_BUFFER_BYTES = 64 * 1024
        const val INFO_PATH = "/api/localsend/v2/info"
        const val REGISTER_PATH = "/api/localsend/v2/register"
        const val PREPARE_UPLOAD_PATH = "/api/localsend/v2/prepare-upload"
        const val UPLOAD_PATH = "/api/localsend/v2/upload"
        const val CANCEL_PATH = "/api/localsend/v2/cancel"
    }
}

private class LocalSendHttpClient(
    private val context: Context,
    private val identity: LocalSendTlsIdentity,
    private val endpoint: LocalSendEndpoint,
    private val localPort: Int,
    private val alias: String,
    // Session-end teardown closes tracked sockets: cancelling the
    // send job alone cannot interrupt blocking socket I/O.
    private val trackSocket: (SSLSocket) -> Unit,
    private val untrackSocket: (SSLSocket) -> Unit,
) {
    suspend fun uploadBatch(
        items: List<LocalSendUploadItem>,
        onProgress: (String, Long, Long) -> Unit,
        onFileComplete: (String) -> Unit,
        onFileRejected: (String) -> Unit,
    ) = withContext(Dispatchers.IO) {
        require(items.isNotEmpty()) { "at least one file is required" }
        require(items.size <= 32) { "a single offer may contain at most 32 files" }

        val info = JSONObject()
            .put("alias", alias.ifBlank { "HamSeda" })
            .put("version", "2.2")
            .put("deviceModel", Build.MANUFACTURER + " " + Build.MODEL)
            .put("deviceType", "mobile")
            .put("fingerprint", identity.fingerprintHex)
            .put("port", localPort)
            .put("protocol", "https")
            .put("download", false)
        val files = JSONObject()
        items.forEach { item ->
            val metadata = item.metadata
            files.put(
                metadata.id,
                JSONObject()
                    .put("id", metadata.id)
                    .put("fileName", metadata.fileName)
                    .put("size", metadata.size)
                    .put("fileType", metadata.fileType)
                    .put("sha256", metadata.sha256),
            )
        }
        val request = JSONObject()
            .put("info", info)
            .put("files", files)
            .toString()
            .toByteArray(StandardCharsets.UTF_8)

        AppLog.log(TAG, "sending one prepare-upload offer for ${items.size} file(s)")
        val prepare = execute("POST", "/api/localsend/v2/prepare-upload", request)
        if (prepare.status != 200) {
            val detail = when (prepare.status) {
                403 -> "The receiver rejected the file offer or did not respond in time"
                409 -> "The receiver is handling another file-transfer request"
                else -> "LocalSend prepare-upload returned HTTP ${prepare.status}"
            }
            throw IOException(detail)
        }
        val prepared = JSONObject(String(prepare.body, StandardCharsets.UTF_8))
        val sessionId = prepared.getString("sessionId")
        val tokens = prepared.getJSONObject("files")

        try {
            // The sender cannot start the first upload until the receiver has
            // accepted the entire manifest and returned all file-specific tokens.
            items.forEach { item ->
                val metadata = item.metadata
                val token = tokens.optString(metadata.id).takeIf { it.isNotBlank() }
                if (token == null) {
                    onFileRejected(metadata.id)
                } else {
                    uploadBody(metadata, item.uri, sessionId, token) { sent ->
                        onProgress(metadata.id, sent, metadata.size)
                    }
                    onFileComplete(metadata.id)
                }
            }
        } catch (cancelled: CancellationException) {
            // Do not block cancellation on a best-effort network cancel;
            // the receiver expires the abandoned session on inactivity.
            throw cancelled
        } catch (error: Exception) {
            runCatching {
                val cancel = "/api/localsend/v2/cancel?sessionId=${LocalSendHttp.encodeQuery(sessionId)}"
                // Bounded: with the normal 180s socket timeout, a cancel
                // to an unreachable receiver kept `sending` stuck for
                // minutes after the real failure was already known.
                execute("POST", cancel, ByteArray(0), connectTimeoutMs = 3_000, socketTimeoutMs = 3_000)
            }
            throw error
        }
    }

    private fun uploadBody(
        metadata: LocalSendFileMetadata,
        uri: Uri,
        sessionId: String,
        token: String,
        onProgress: (Long) -> Unit,
    ) {
        val path = "/api/localsend/v2/upload" +
            "?sessionId=${LocalSendHttp.encodeQuery(sessionId)}" +
            "&fileId=${LocalSendHttp.encodeQuery(metadata.id)}" +
            "&token=${LocalSendHttp.encodeQuery(token)}"
        val socket = openSocket()
        try {
            socket.use {
                val output = socket.outputStream
                val header = "POST $path HTTP/1.1\r\n" +
                    "Host: ${endpoint.address.hostAddress}:${endpoint.port}\r\n" +
                    "Content-Type: application/octet-stream\r\n" +
                    "Content-Length: ${metadata.size}\r\n" +
                    "Connection: close\r\n\r\n"
                output.write(header.toByteArray(StandardCharsets.US_ASCII))
                val source = context.contentResolver.openInputStream(uri)
                    ?: throw IOException("Could not reopen the selected file")
                source.use { input ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    var sent = 0L
                    try {
                        while (sent < metadata.size) {
                            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), metadata.size - sent).toInt())
                            if (read < 0) throw IOException("The selected file ended before its announced size")
                            if (read == 0) continue
                            output.write(buffer, 0, read)
                            sent += read
                            onProgress(sent)
                        }
                        if (input.read() != -1) throw IOException("The selected file changed during transfer")
                        output.flush()
                    } finally {
                        buffer.fill(0)
                    }
                }
                val response = LocalSendHttp.readResponse(socket.inputStream)
                if (response.status != 200) {
                    throw IOException("LocalSend upload returned HTTP ${response.status}")
                }
            }
        } finally {
            untrackSocket(socket)
        }
    }

    private fun execute(
        method: String,
        path: String,
        body: ByteArray,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        socketTimeoutMs: Int = SOCKET_TIMEOUT_MS,
    ): HttpResponse {
        val socket = openSocket(connectTimeoutMs, socketTimeoutMs)
        try {
            socket.use {
                val output = socket.outputStream
                val header = "$method $path HTTP/1.1\r\n" +
                    "Host: ${endpoint.address.hostAddress}:${endpoint.port}\r\n" +
                    "Content-Type: application/json; charset=utf-8\r\n" +
                    "Content-Length: ${body.size}\r\n" +
                    "Connection: close\r\n\r\n"
                output.write(header.toByteArray(StandardCharsets.US_ASCII))
                if (body.isNotEmpty()) output.write(body)
                output.flush()
                return LocalSendHttp.readResponse(socket.inputStream)
            }
        } finally {
            untrackSocket(socket)
        }
    }

    private fun openSocket(
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        socketTimeoutMs: Int = SOCKET_TIMEOUT_MS,
    ): SSLSocket {
        val sslContext = identity.createContext { endpoint.certificate }
        val socket = sslContext.socketFactory.createSocket() as SSLSocket
        // Track before connect so session end can close it mid-connect;
        // a superseded generation's socket is closed by the tracker.
        trackSocket(socket)
        try {
            socket.connect(
                java.net.InetSocketAddress(endpoint.address, endpoint.port),
                connectTimeoutMs,
            )
            socket.soTimeout = socketTimeoutMs
            socket.enabledProtocols = socket.supportedProtocols.filter {
                it == "TLSv1.2" || it == "TLSv1.3"
            }.toTypedArray()
            socket.startHandshake()
            return socket
        } catch (error: Exception) {
            AppLog.log("HamSedaFileTransfer", "client TLS connection failed: ${error.javaClass.simpleName}")
            untrackSocket(socket)
            runCatching { socket.close() }
            throw error
        }
    }

    private companion object {
        const val TAG = "HamSedaFileTransfer"
        const val COPY_BUFFER_BYTES = 64 * 1024
        const val CONNECT_TIMEOUT_MS = 12_000
        const val SOCKET_TIMEOUT_MS = 180_000
    }
}
