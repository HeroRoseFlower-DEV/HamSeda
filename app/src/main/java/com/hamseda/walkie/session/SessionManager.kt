package com.hamseda.walkie.session

import android.util.Log
import com.hamseda.walkie.audio.AudioCodec
import com.hamseda.walkie.audio.AudioPipeline
import com.hamseda.walkie.audio.JitterBuffer
import com.hamseda.walkie.audio.OpusCodec
import com.hamseda.walkie.crypto.HandshakeReplayGuard
import com.hamseda.walkie.crypto.MemoryPeerIdentityStore
import com.hamseda.walkie.crypto.PeerIdentityStore
import com.hamseda.walkie.crypto.ReplayProtection
import com.hamseda.walkie.crypto.SessionCrypto
import com.hamseda.walkie.crypto.SessionKeys
import com.hamseda.walkie.proto.CodecId
import com.hamseda.walkie.proto.DenyReason
import com.hamseda.walkie.proto.DisconnectReason
import com.hamseda.walkie.proto.Frame
import com.hamseda.walkie.proto.FrameException
import com.hamseda.walkie.proto.MessageType
import com.hamseda.walkie.proto.Protocol
import com.hamseda.walkie.transport.PeerDevice
import com.hamseda.walkie.transport.Transport
import com.hamseda.walkie.transport.TransportError
import com.hamseda.walkie.transport.TransportState
import com.hamseda.walkie.transport.TransportType
import com.hamseda.walkie.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * Authenticated one-to-one voice session over an attached [Transport].
 *
 * Session establishment (both sides run the same symmetric logic):
 * 1. Each endpoint generates ephemeral P-256 hs.keys, a nonce and a random salt,
 *    then sends HELLO.
 * 2. Each sends KEY_COMMIT over its public key, nonce, HELLO and salt before
 *    either endpoint reveals its key share.
 * 3. After receiving the peer commitment, KEY_EXCHANGE reveals the committed
 *    values. A mismatch aborts as AUTH_MISMATCH before ECDH or SAS display.
 * 4. Valid reveals feed ECDH/HKDF; sealed KEY_CONFIRM authenticates the transcript.
 *    Both endpoints prove local TOFU state inside KEY_CONFIRM. If both pins exist,
 *    SAS is skipped; otherwise both users compare the six-digit SAS before audio.
 * 5. ENTERING_SESSION: both SAS confirmations are complete; audio devices initialize
 *    while incoming session frames are buffered in a bounded FIFO.
 * 6. IN_SESSION: half-duplex PTT, AES-256-GCM audio, replay protection, liveness.
 *
 * Codec negotiation: each HELLO carries a codec preference; the session
 * uses min(preferenceA, preferenceB) — Opus (0x00) wins unless both sides
 * prefer PCM. Deterministic, no extra round trips.
 *
 * All coroutines run in the caller-provided [scope] (the foreground
 * service's scope in production). [close] is idempotent.
 */
class SessionManager(
    private val scope: CoroutineScope,
    private val audio: AudioPipeline,
    /** Wall clock is used only for wire timestamps; elapsed durations use a monotonic clock. */
    private val clock: () -> Long = System::currentTimeMillis,
    private val elapsedClock: () -> Long = { System.nanoTime() / 1_000_000L },
    /** Shared identity store (single instance with the service's); exposed for UI layers. */
    val peerIdentityStore: PeerIdentityStore = MemoryPeerIdentityStore(),
) : FloorController.Listener, AudioPipeline.PipelineListener {

    enum class Phase {
        IDLE, CONNECTING_TRANSPORT, HANDSHAKE, AWAITING_SAS_CONFIRM,
        ENTERING_SESSION, IN_SESSION, ENDED
    }

    enum class Role { NONE, OUTGOING, INCOMING }

    /**
     * Who caused a session attempt to end. Drives bounded re-listen: only
     * [UNAUTHENTICATED_PEER]/[TRANSPORT] failures of an incoming attempt
     * that has not yet accepted the peer's KEY_CONFIRM may recover by
     * listening again, so a forged/garbage HELLO cannot burn the user's
     * listen intent. Everything else (user cancel, local fault, an
     * authenticated peer misbehaving, SAS-phase failure) is terminal.
     */
    internal enum class FailureOrigin {
        USER, LOCAL, UNAUTHENTICATED_PEER, AUTHENTICATED_PEER, TRANSPORT,
    }

    /**
     * The user's standing "wait for a peer" intent, created by
     * [acceptIncoming] and surviving recoverable teardown/re-listen
     * cycles. Identity matters: public [endSession]/[close] clear the
     * intent unconditionally, and a recovery in flight re-checks that
     * the intent it captured is still the installed one (===) after
     * backoff/reset, so a cancel during backoff never resurrects a
     * listener. Recovery budget: at most [MAX_RELISTEN_RECOVERIES]
     * recoveries per [RELISTEN_WINDOW_MS], exponential backoff
     * 0.5/1/2/4/8s capped.
     */
    private class ListenIntent(
        val transport: Transport,
        val codecPref: Byte,
    ) {
        /** Elapsed-clock timestamps of granted recoveries; guarded by this. */
        val recoveryTimesMs = ArrayDeque<Long>()
    }

    /** A granted re-listen: the intent to resume and the backoff to serve first. */
    private class RecoveryPlan(val intent: ListenIntent, val backoffMs: Long)

    enum class SessionError {
        AUTH_MISMATCH, PEER_BUSY, TRANSPORT_LOST, PEER_TIMEOUT,
        PROTOCOL_ERROR, MIC_UNAVAILABLE, PLAYBACK_UNAVAILABLE, PEER_REJECTED,
    }

    /**
     * Sink for authenticated offline-messaging frames
     * (text, reactions, profiles, profile photos, and attachment transfer
     * frames). The plaintext is a fresh copy; the session wipes its
     * own buffer afterwards.
     */
    fun interface MessagingFrameListener {
        fun onMessagingFrame(type: Byte, plaintext: ByteArray)
    }

    /** Set by MessagingEngine; null when messaging is not attached. */
    @Volatile
    var messagingListener: MessagingFrameListener? = null

    // ------------------------------------------------------- observable state

    // Lock discipline:
    // - teardownMutex serializes teardown and is never acquired while holding another lock.
    // - enterSession/teardown acquire sessionEntryLock before handshakeFrameLock.
    // - The socket reader holds handshakeFrameLock but never waits for sessionEntryLock;
    //   SAS completion changes phase synchronously and launches audio setup asynchronously.
    // - lifecycleLock is used only for brief phase check-and-set operations.
    private val lifecycleLock = Any()
    /** Guards lastLoggedAudioDrops; never synchronize on `this` (publicly reachable). */
    private val audioDropLogLock = Any()
    /** Prevents simultaneous local/peer SAS callbacks from starting playback twice. */
    private val sessionEntryLock = Any()
    /** Serializes handshake startup with inbound-frame processing on separate dispatcher threads. */
    private val handshakeFrameLock = Any()
    /** Session frames received during AudioTrack initialization; guarded by handshakeFrameLock. */
    private val pendingSessionFrames = ArrayDeque<Frame>()
    private var pendingSessionFrameBytes = 0
    /** Independent cleanup survives VoiceService cancelling its child scope in onDestroy(). */
    private val cleanupJob = SupervisorJob()
    private val cleanupScope = CoroutineScope(cleanupJob + Dispatchers.IO)
    private val _phase = MutableStateFlow(Phase.IDLE)
    val phase: StateFlow<Phase> = _phase.asStateFlow()

    private val _role = MutableStateFlow(Role.NONE)
    val role: StateFlow<Role> = _role.asStateFlow()

    private val _peerName = MutableStateFlow("")
    val peerName: StateFlow<String> = _peerName.asStateFlow()

    private val _transportType = MutableStateFlow<TransportType?>(null)
    val transportType: StateFlow<TransportType?> = _transportType.asStateFlow()

    private val _transportState = MutableStateFlow(TransportState.IDLE)
    val transportState: StateFlow<TransportState> = _transportState.asStateFlow()

    private val _sasCode = MutableStateFlow<String?>(null)
    val sasCode: StateFlow<String?> = _sasCode.asStateFlow()

    private val _peerSasConfirmed = MutableStateFlow(false)
    val peerSasConfirmed: StateFlow<Boolean> = _peerSasConfirmed.asStateFlow()

    private val _peerIdentityTrusted = MutableStateFlow(false)
    /** True only when this session's peer identity matches a persisted pin. */
    val peerIdentityTrusted: StateFlow<Boolean> = _peerIdentityTrusted.asStateFlow()

    private val _peerIdentityFingerprint = MutableStateFlow<String?>(null)
    /**
     * Hex of the peer's 16-byte identity ID, for manual verification on the
     * pairing screen. Despite the name, this is NOT a fingerprint of the
     * long-term identity key — it is the identity ID the peer advertises in
     * its HELLO (see [SessionCrypto.IDENTITY_ID_BYTES]). Distinct from the
     * per-session SAS: the SAS authenticates this session, the identity ID
     * pins the peer across sessions.
     */
    val peerIdentityFingerprint: StateFlow<String?> = _peerIdentityFingerprint.asStateFlow()

    private val _isTransmitting = MutableStateFlow(false)
    val isTransmitting: StateFlow<Boolean> = _isTransmitting.asStateFlow()

    private val _floorHolder = MutableStateFlow(FloorController.Holder.NONE)
    val floorHolder: StateFlow<FloorController.Holder> = _floorHolder.asStateFlow()

    private val _voiceLevel = MutableStateFlow(0f)
    val voiceLevel: StateFlow<Float> = _voiceLevel.asStateFlow()

    private val _error = MutableStateFlow<SessionError?>(null)
    val error: StateFlow<SessionError?> = _error.asStateFlow()

    private val _authFailures = MutableStateFlow(0)
    val authFailures: StateFlow<Int> = _authFailures.asStateFlow()

    // ------------------------------------------------------- session fields

    private var transport: Transport? = null

    /** Standing listen intent; see [ListenIntent]. Cleared by user cancel/close. */
    @Volatile private var listenIntent: ListenIntent? = null

    /**
     * True once the peer's KEY_CONFIRM authenticated (transcript verified).
     * Past this point the peer is authenticated and no failure may
     * auto-re-listen, whatever its origin.
     */
    @Volatile private var peerKeyConfirmAccepted = false

    /** Local IP bound to the active transport; non-IP transports return null. */
    val localTransportAddress: String?
        get() = transport?.localAddress
    private var collectJob: Job? = null
    private var transportWatchJob: Job? = null
    private var livenessJob: Job? = null
    /** Pending floor re-request after a DENY while PTT is still held. */
    private var floorRetryJob: Job? = null
    /** True once the attached transport connected in this session attempt. */
    private var transportWasConnected = false

    /** Handshake protocol state (extracted from the god class; SessionManager keeps the locks). */
    private val hs = HandshakeStateMachine()

    /**
     * Dedicated single thread for audio bring-up/teardown (AudioRecord /
     * AudioTrack creation can block 50-500 ms on the HAL). Never run these
     * on the UI thread — PTT press/release must stay responsive. FIFO
     * ordering keeps start/stop pairs serialized.
     */
    private val audioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hamseda-audio-ctl").apply { isDaemon = true }
    }

    /**
     * Run [block] on the audio executor. If close() already shut it down,
     * run inline so teardown-after-close can never throw
     * RejectedExecutionException. The shutdown check and execute() are
     * not atomic (round-7 M2): a concurrent close() can shut the
     * executor down between them, so a rejection is caught and the
     * block runs inline — the fallback the check was reaching for.
     */
    private fun runOnAudioExecutor(block: () -> Unit) {
        if (audioExecutor.isShutdown) {
            block()
        } else {
            try {
                audioExecutor.execute(block)
            } catch (e: RejectedExecutionException) {
                block()
            }
        }
    }

    /**
     * Barrier: wait until previously queued audio-executor tasks
     * (stopCapture/stopPlayback) have run before this thread touches shared
     * audio state (codec close in wipeSecrets()). Without it, a capture
     * worker can still be encoding when the codec is closed — harmless
     * (encode-after-close is caught per frame) but noisy and wasteful.
     * Best-effort with a timeout; never throws.
     */
    private fun drainAudioExecutor(timeoutMs: Long = 5_000L) {
        if (audioExecutor.isShutdown) return
        try {
            audioExecutor.submit { }.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "audio executor drain failed: ${e.javaClass.simpleName}")
        }
    }


    private class KeyCommitmentMismatchException : Exception("KEY_EXCHANGE commitment mismatch")
    private class PeerIdentityMismatchException : Exception("peer identity signature or pin mismatch")
    /** True once beginHandshake ran for the current attempt (re-entrancy guard). */
    @Volatile private var handshakeStarted = false
    @Volatile private var selfSasConfirmed = false
    private var activeCodecId: Byte = CodecId.OPUS
    private var codec: AudioCodec? = null
    /**
     * Separate encode-side instance: TX (capture thread) and RX (playback
     * thread) must not serialize on one codec's internal lock.
     */
    private var txCodec: AudioCodec? = null

    private val sendSequence = SessionSequenceCounter()
    private val sequenceExhaustionTriggered = AtomicBoolean(false)
    /** Dense audio-only sequence for playout; wire seq also numbers control frames. */
    private var receivedAudioSeq: Long = 0
    /**
     * Replay window for the peer's wire sequence space, spanning the
     * WHOLE attempt: sealed handshake frames (KEY_CONFIRM, SAS_CONFIRM,
     * DISCONNECT) are recorded as they authenticate, and the same window
     * keeps guarding in-session frames. It is reset only in
     * [beginHandshake] — never on session entry, or a captured handshake
     * frame (e.g. DISCONNECT) could be replayed into the live session.
     * Cross-session replay is handled by fresh ephemeral keys (old
     * sealed frames fail AEAD) plus [handshakeReplayGuard] for the
     * plaintext handshake.
     */
    private val replay = ReplayProtection()
    /** Verified-handshake material from earlier attempts in this process. */
    private val handshakeReplayGuard = HandshakeReplayGuard()
    /** Per-attempt auth-failure cap; reset in [beginHandshake], never a peer ban. */
    private val authFailureLimiter = AuthFailureLimiter()
    private val jitter = JitterBuffer()
    private val floor = FloorController(elapsedClock, this)

    /**
     * Monotonic session generation (HS-07). Incremented on every
     * attachTransport AND on detach/close, so cancelling a collector,
     * watcher, or sender also invalidates it: those coroutines are cancelled
     * without join (attach is synchronous), and a zombie still executing
     * sync/blocked code must not leak frames or state into the next session.
     * Every long-lived coroutine and delayed callback captures the generation
     * and no-ops (or requeues, for the sender) if it changed. Volatile: read
     * and written from UI, reader, sender, and teardown threads.
     */
    @Volatile private var sessionGeneration = 0L
    // Monotonic timestamps used only for aggregate session lifecycle diagnostics.
    // Null means the corresponding phase was never reached in this attempt.
    @Volatile private var attemptStartedAtMs: Long? = null
    @Volatile private var transportConnectedAtMs: Long? = null
    @Volatile private var sessionEstablishedAtMs: Long? = null
    private var handshakeDeadlineJob: Job? = null
    private var sasDeadlineJob: Job? = null

    private var lastPeerSeen: Long = 0
    private var lastLevelPush: Long = 0
    /** Physical PTT state; written on the UI thread, read on reader/liveness threads. */
    @Volatile private var pttHeld = false
    /**
     * PTT is held but the floor is not ours yet (peer busy, glare yield, or
     * DENY): re-request automatically when the floor frees / after backoff,
     * instead of requiring the user to release and re-press.
     */
    @Volatile private var pttRequestQueued = false
    @Volatile private var floorRetryAttempt = 0

    // Inter-arrival telemetry after authentication/replay checks, before jitter insertion.
    private var lastAudioReceiveAtNanos = 0L
    private var audioReceiveWindowFrames = 0
    // Intervals within a continuous speech burst measure transport cadence.
    // Gaps >250 ms are tracked separately, since they may be ordinary PTT
    // silence/turn changes and must not inflate the cadence average.
    private var audioReceiveIntervalSamples = 0
    private var audioReceiveIntervalTotalNanos = 0L
    private var audioReceiveIntervalMaxNanos = 0L
    private var audioReceiveCadenceMaxNanos = 0L
    private var audioReceiveLongGaps = 0
    private var audioReceiveGapsOver30Ms = 0
    private var audioReceiveGapsOver60Ms = 0
    private var audioReceiveGapsOver100Ms = 0

    // ------------------------------------------------------- outbound pipeline
    //
    // HS-02: all outgoing messages pass through one bounded FIFO and one sender.
    // The sender allocates wire sequence numbers, seals and writes frames in
    // deterministic order. Audio overflow evicts the oldest queued audio so
    // congestion drops stale speech rather than turning it into delayed speech.
    // A conflated signal wakes the consumer without creating a coroutine per frame.

    private sealed interface OutboundMsg {
        /**
         * Session generation at enqueue. A sender only ever sends messages
         * of its own generation: stale-session messages are wiped, and a
         * zombie sender that dequeued a newer session's message requeues it
         * for the current sender instead of dropping/reordering it.
         */
        val generation: Long

        data class Plain(
            val type: Byte,
            val payload: ByteArray,
            override val generation: Long,
        ) : OutboundMsg
        data class Sealed(
            val type: Byte,
            val codecId: Byte,
            /** Captured at enqueue so a later rekey/teardown can't mix them. */
            val sessionId: ByteArray,
            val key: ByteArray,
            val role: Byte,
            val plaintext: ByteArray,
            override val generation: Long,
            /** Monotonic enqueue time; used only for aggregate real-time diagnostics. */
            val enqueuedAtNanos: Long = System.nanoTime(),
        ) : OutboundMsg
    }

    private val outboundQueue = RealtimeOutboundQueue<OutboundMsg>(
        maxPending = MAX_PENDING_OUTBOUND_MESSAGES,
        maxPendingAudio = MAX_QUEUED_AUDIO_FRAMES,
        isAudio = { isAudioMessage(it) },
        isCritical = { isCriticalMessage(it) },
        onDiscard = ::wipeOutboundMessage,
    )
    private val outboundSignal = Channel<Unit>(capacity = Channel.CONFLATED)
    private var senderJob: Job? = null
    @Volatile private var lastLoggedAudioDrops = 0L

    // Written only by the single sender coroutine. Windowed aggregates help
    // distinguish queue starvation, crypto/frame-build cost, and transport
    // backpressure without logging per-frame payloads or timestamps.
    private var audioTimingSamples = 0
    private var audioTimingSent = 0
    private var audioTimingFailed = 0
    private var audioQueueWaitTotalNanos = 0L
    private var audioQueueWaitMaxNanos = 0L
    private var audioBuildTotalNanos = 0L
    private var audioBuildMaxNanos = 0L
    private var audioTransportTotalNanos = 0L
    private var audioTransportMaxNanos = 0L

    private fun isAudioMessage(msg: OutboundMsg): Boolean =
        msg is OutboundMsg.Sealed && msg.type == MessageType.AUDIO

    /**
     * Handshake frames whose silent loss hangs the session until a deadline:
     * they may evict non-critical queued controls, and their enqueue failure
     * fails the session fast (see enqueuePlain/enqueueControl callers).
     */
    private fun isCriticalMessage(msg: OutboundMsg): Boolean = when (msg) {
        is OutboundMsg.Plain -> true // HELLO / KEY_COMMIT / KEY_EXCHANGE only
        is OutboundMsg.Sealed ->
            msg.type == MessageType.KEY_CONFIRM || msg.type == MessageType.SAS_CONFIRM
    }

    /** Clear queued plaintext after send, eviction, rejection, or cancellation. */
    private fun wipeOutboundMessage(msg: OutboundMsg) {
        when (msg) {
            is OutboundMsg.Plain -> msg.payload.fill(0)
            is OutboundMsg.Sealed -> {
                msg.sessionId.fill(0)
                msg.plaintext.fill(0)
                // msg.key is session-owned key material; teardown wipes it centrally.
            }
        }
    }

    private fun drainOutbound() {
        outboundQueue.clear()
        while (outboundSignal.tryReceive().isSuccess) {
            // Remove stale wakeups before binding a new transport.
        }
    }

    /** Null when this sender's generation went stale while waiting. */
    private suspend fun nextOutbound(generation: Long): OutboundMsg? {
        while (true) {
            // Check before polling: a zombie sender woken by a newer
            // session's signal must exit without stealing its message.
            if (generation != sessionGeneration) return null
            outboundQueue.poll()?.let { return it }
            // Producers enqueue under the queue lock and then signal. A signal
            // between poll() and receive() is retained by the conflated channel.
            outboundSignal.receive()
        }
    }

    private fun enqueueOutbound(msg: OutboundMsg, critical: Boolean = false): Boolean {
        val accepted = outboundQueue.offer(msg, critical)
        if (accepted) outboundSignal.trySend(Unit)
        return accepted
    }

    /**
     * Starts the single outbound sender for [generation] on transport [t],
     * both captured: a previous sender cancelled without join can neither
     * send on the new transport nor consume the new session's messages
     * (see the generation handling in the loop). It may still be blocked
     * inside sendFrames on the OLD transport — those frames go to the old
     * peer and cannot be recalled; teardown's bounded join is the mitigation.
     */
    private fun startSender(t: Transport, generation: Long) {
        senderJob?.cancel()
        senderJob = null
        drainOutbound()
        resetAudioTimingWindow()
        sequenceExhaustionTriggered.set(false)
        senderJob = scope.launch {
            while (isActive && generation == sessionGeneration &&
                !sequenceExhaustionTriggered.get()
            ) {
                val first = nextOutbound(generation) ?: break
                val batch = ArrayList<OutboundMsg>(MAX_BLUETOOTH_AUDIO_BATCH_FRAMES)
                batch.add(first)
                if (t.type == com.hamseda.walkie.transport.TransportType.BLUETOOTH &&
                    isAudioMessage(first)
                ) {
                    // Batch only speech already queued at the head; add no timer delay
                    // and never move audio across a control message.
                    batch.addAll(
                        outboundQueue.pollConsecutiveAudio(MAX_BLUETOOTH_AUDIO_BATCH_FRAMES - 1),
                    )
                }
                // Generation partition, re-checked after dequeue: our own
                // messages send in order; stale-session messages are wiped;
                // a newer session's messages (dequeued by this zombie in the
                // check/poll race) go back to the head for its sender.
                val currentGeneration = sessionGeneration
                val mine = ArrayList<OutboundMsg>(batch.size)
                val requeue = ArrayList<OutboundMsg>()
                for (msg in batch) {
                    when (msg.generation) {
                        generation -> mine.add(msg)
                        currentGeneration -> requeue.add(msg)
                        else -> wipeOutboundMessage(msg)
                    }
                }
                if (requeue.isNotEmpty()) {
                    outboundQueue.requeueFirst(requeue)
                    outboundSignal.trySend(Unit)
                }
                if (generation != sessionGeneration) {
                    // Went stale while dequeuing: never send, even our own
                    // (now old-session) messages, into the new session.
                    mine.forEach(::wipeOutboundMessage)
                    break
                }
                if (mine.isNotEmpty()) sendOutboundBatch(mine, t)
            }
        }
    }

    private suspend fun sendOutboundBatch(messages: List<OutboundMsg>, t: Transport) {
        if (messages.isEmpty()) return
        val queuedAtWaitNanos = LongArray(messages.size) { index ->
            val message = messages[index]
            if (isAudioMessage(message)) {
                val audio = message as OutboundMsg.Sealed
                (System.nanoTime() - audio.enqueuedAtNanos).coerceAtLeast(0L)
            } else 0L
        }
        val buildNanos = LongArray(messages.size)
        val built = BooleanArray(messages.size)
        val frames = ArrayList<ByteArray>(messages.size)
        var transportNanos = 0L
        var delivered = false
        var buildFailed = false
        try {
            for ((index, message) in messages.withIndex()) {
                // A prior blocked socket write may make queued voice obsolete.
                // Drop it before assigning a sequence or serializing a frame.
                if (isAudioMessage(message)) {
                    val audio = message as OutboundMsg.Sealed
                    val ageNanos = (System.nanoTime() - audio.enqueuedAtNanos).coerceAtLeast(0L)
                    queuedAtWaitNanos[index] = maxOf(queuedAtWaitNanos[index], ageNanos)
                    if (isAudioFrameExpired(ageNanos, MAX_OUTBOUND_AUDIO_AGE_MS * 1_000_000L)) {
                        outboundQueue.recordDroppedAudioFrame()
                        continue
                    }
                }
                val buildStartedAt = System.nanoTime()
                try {
                    val bytes = when (message) {
                        is OutboundMsg.Plain -> buildPlainFrame(message.type, message.payload)
                        is OutboundMsg.Sealed -> buildSealedFrame(message)
                    }
                    buildNanos[index] = System.nanoTime() - buildStartedAt
                    built[index] = true
                    frames.add(bytes)
                } catch (e: CancellationException) {
                    buildNanos[index] = System.nanoTime() - buildStartedAt
                    throw e
                } catch (e: SessionSequenceCounter.SequenceExhaustedException) {
                    buildNanos[index] = System.nanoTime() - buildStartedAt
                    if (sequenceExhaustionTriggered.compareAndSet(false, true)) {
                        Log.w(TAG, "session sequence safety limit reached; ending session before uint32 wrap")
                        // No sequence remains for a trustworthy DISCONNECT frame. Fail closed
                        // and close the transport rather than wrapping the wire counter.
                        endSessionInternal(SessionError.PROTOCOL_ERROR, notifyPeer = false)
                    }
                    break
                } catch (e: Exception) {
                    buildNanos[index] = System.nanoTime() - buildStartedAt
                    buildFailed = true
                    Log.w(TAG, "outbound build failed: " + e.javaClass.simpleName)
                    AppLog.log(TAG, "outbound frame construction failed; ending session")
                    endSessionInternal(SessionError.PROTOCOL_ERROR, notifyPeer = false)
                    break
                }
            }
            if (frames.isNotEmpty() && !buildFailed) {
                val transportStartedAt = System.nanoTime()
                try {
                    t.sendFrames(frames)
                    delivered = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "outbound send failed: " + e.javaClass.simpleName)
                    // Keep the sender alive for possible teardown messages.
                } finally {
                    transportNanos = System.nanoTime() - transportStartedAt
                }
            }
        } finally {
            val builtFrameCount = frames.size
            val perFrameTransportNanos = if (builtFrameCount > 1) {
                transportNanos / builtFrameCount
            } else {
                transportNanos
            }
            messages.forEachIndexed { index, message ->
                if (isAudioMessage(message)) {
                    recordAudioTiming(
                        queueWaitNanos = queuedAtWaitNanos[index],
                        buildNanos = buildNanos[index],
                        transportNanos = if (built[index]) perFrameTransportNanos else 0L,
                        delivered = delivered && built[index],
                    )
                }
                wipeOutboundMessage(message)
            }
            frames.forEach { it.fill(0) }
        }
    }

    private fun resetAudioReceiveTiming() {
        lastAudioReceiveAtNanos = 0L
        audioReceiveWindowFrames = 0
        audioReceiveIntervalSamples = 0
        audioReceiveIntervalTotalNanos = 0L
        audioReceiveIntervalMaxNanos = 0L
        audioReceiveCadenceMaxNanos = 0L
        audioReceiveLongGaps = 0
        audioReceiveGapsOver30Ms = 0
        audioReceiveGapsOver60Ms = 0
        audioReceiveGapsOver100Ms = 0
    }

    private fun recordAudioReceiveTiming() {
        val now = System.nanoTime()
        val previous = lastAudioReceiveAtNanos
        lastAudioReceiveAtNanos = now
        audioReceiveWindowFrames++
        if (previous > 0L) {
            val interval = (now - previous).coerceAtLeast(0L)
            audioReceiveIntervalMaxNanos = maxOf(audioReceiveIntervalMaxNanos, interval)
            if (interval > AUDIO_BURST_GAP_THRESHOLD_MS * 1_000_000L) {
                // Preserve the longest interval, but do not call idle time
                // between speech bursts network jitter or include it in the
                // within-burst mean.
                audioReceiveLongGaps++
            } else {
                audioReceiveIntervalSamples++
                audioReceiveIntervalTotalNanos += interval
                audioReceiveCadenceMaxNanos = maxOf(audioReceiveCadenceMaxNanos, interval)
                if (interval >= 30_000_000L) audioReceiveGapsOver30Ms++
                if (interval >= 60_000_000L) audioReceiveGapsOver60Ms++
                if (interval >= 100_000_000L) audioReceiveGapsOver100Ms++
            }
        }
        if (audioReceiveWindowFrames < AUDIO_RECEIVE_TIMING_LOG_INTERVAL) return

        fun ms(nanos: Long) = String.format(java.util.Locale.ROOT, "%.2f", nanos / 1_000_000.0)
        val intervalSamples = audioReceiveIntervalSamples
        val avgIntervalNanos = if (intervalSamples > 0) {
            audioReceiveIntervalTotalNanos / intervalSamples
        } else 0L
        AppLog.log(
            TAG,
            "audio receive timing: frames=$audioReceiveWindowFrames, cadenceIntervals=$intervalSamples, " +
                "avgIntervalMs=" + ms(avgIntervalNanos) +
                ", maxIntervalMs=" + ms(audioReceiveIntervalMaxNanos) +
                ", maxCadenceIntervalMs=" + ms(audioReceiveCadenceMaxNanos) +
                ", interBurstGapsOver${AUDIO_BURST_GAP_THRESHOLD_MS}Ms=$audioReceiveLongGaps, " +
                "gapsOver30Ms=$audioReceiveGapsOver30Ms, gapsOver60Ms=$audioReceiveGapsOver60Ms, " +
                "gapsOver100Ms=$audioReceiveGapsOver100Ms, jitterBuffered=" + jitter.bufferedFrames() + ", " +
                "jitterStaleDropped=" + jitter.droppedStale + ", jitterLost=" + jitter.lost,
        )
        // Keep lastAudioReceiveAtNanos across windows for a continuous cadence measurement.
        audioReceiveWindowFrames = 0
        audioReceiveIntervalSamples = 0
        audioReceiveIntervalTotalNanos = 0L
        audioReceiveIntervalMaxNanos = 0L
        audioReceiveCadenceMaxNanos = 0L
        audioReceiveLongGaps = 0
        audioReceiveGapsOver30Ms = 0
        audioReceiveGapsOver60Ms = 0
        audioReceiveGapsOver100Ms = 0
    }

    private fun resetAudioTimingWindow() {
        audioTimingSamples = 0
        audioTimingSent = 0
        audioTimingFailed = 0
        audioQueueWaitTotalNanos = 0L
        audioQueueWaitMaxNanos = 0L
        audioBuildTotalNanos = 0L
        audioBuildMaxNanos = 0L
        audioTransportTotalNanos = 0L
        audioTransportMaxNanos = 0L
    }

    private fun recordAudioTiming(
        queueWaitNanos: Long,
        buildNanos: Long,
        transportNanos: Long,
        delivered: Boolean,
    ) {
        audioTimingSamples++
        if (delivered) audioTimingSent++ else audioTimingFailed++
        audioQueueWaitTotalNanos += queueWaitNanos
        audioQueueWaitMaxNanos = maxOf(audioQueueWaitMaxNanos, queueWaitNanos)
        audioBuildTotalNanos += buildNanos
        audioBuildMaxNanos = maxOf(audioBuildMaxNanos, buildNanos)
        audioTransportTotalNanos += transportNanos
        audioTransportMaxNanos = maxOf(audioTransportMaxNanos, transportNanos)
        if (audioTimingSamples < AUDIO_TIMING_LOG_INTERVAL) return

        fun avgMs(totalNanos: Long) =
            String.format(java.util.Locale.ROOT, "%.2f", totalNanos / audioTimingSamples / 1_000_000.0)
        fun maxMs(valueNanos: Long) =
            String.format(java.util.Locale.ROOT, "%.2f", valueNanos / 1_000_000.0)

        AppLog.log(
            TAG,
            "audio sender timing: frames=$audioTimingSamples, sent=$audioTimingSent, " +
                "failed=$audioTimingFailed, queueWaitAvgMs=${avgMs(audioQueueWaitTotalNanos)}, " +
                "queueWaitMaxMs=${maxMs(audioQueueWaitMaxNanos)}, " +
                "frameBuildAvgMs=${avgMs(audioBuildTotalNanos)}, " +
                "frameBuildMaxMs=${maxMs(audioBuildMaxNanos)}, " +
                "transportSendAvgMs=${avgMs(audioTransportTotalNanos)}, " +
                "transportSendMaxMs=${maxMs(audioTransportMaxNanos)}, " +
                "pendingAudio=${outboundQueue.pendingAudioFrames()}, " +
                "pendingMessages=${outboundQueue.size()}, " +
                "droppedAudioTotal=${outboundQueue.droppedAudioFrames}",
        )
        resetAudioTimingWindow()
    }

    private fun stopSender() {
        senderJob?.cancel(); senderJob = null
        drainOutbound()
    }

    /**
     * Suspending variant for teardown: cancel the sender and wait (bounded)
     * for any in-flight frame build to finish BEFORE the caller wipes hs.keys.
     * Without the join, a sender suspended mid-build could race the key wipe.
     * Best-effort: never blocks teardown longer than the bound.
     */
    private suspend fun stopSenderAndJoin() {
        val job = senderJob
        senderJob = null
        job?.cancel()
        withTimeoutOrNull(SENDER_JOIN_TIMEOUT_MS) { job?.join() }
        drainOutbound()
    }

    /** Plain frames are handshake-critical; callers fail fast on false. */
    private fun enqueuePlain(type: Byte, payload: ByteArray): Boolean {
        if (!enqueueOutbound(
                OutboundMsg.Plain(type, payload, sessionGeneration),
                critical = true,
            )
        ) {
            payload.fill(0)
            Log.w(TAG, "outbound queue full; dropping plain frame type=$type")
            return false
        }
        return true
    }

    /**
     * Queues one sealed offline-messaging frame on the control channel.
     * Returns false unless the session is live and the frame was accepted.
     * The plaintext is copied; the caller retains ownership of its buffer.
     */
    fun outboundQueueFreeSlots(): Int =
        (MAX_PENDING_OUTBOUND_MESSAGES - outboundQueue.size()).coerceAtLeast(0)

    fun sendMessagingFrame(type: Byte, plaintext: ByteArray): Boolean {
        if (_phase.value != Phase.IN_SESSION) return false
        val k = hs.keys ?: return false
        val msg = OutboundMsg.Sealed(
            type = type,
            codecId = 0xFF.toByte(),
            sessionId = k.sessionId.copyOf(),
            key = k.controlKey,
            role = hs.myRole,
            plaintext = plaintext.copyOf(),
            generation = sessionGeneration,
        )
        if (!enqueueOutbound(msg)) {
            Log.w(TAG, "outbound queue full; dropping messaging frame type=$type")
            return false
        }
        return true
    }

    /**
     * Takes ownership of the input buffer, which is cleared after copying.
     * @return false if not queued. KEY_CONFIRM/SAS_CONFIRM are critical:
     * they evict non-critical queued controls, and their callers must fail
     * the session fast on false instead of hanging until a deadline.
     */
    private fun enqueueControl(type: Byte, plaintext: ByteArray): Boolean {
        val k = hs.keys
        if (k == null) {
            plaintext.fill(0)
            return false
        }
        val msg = OutboundMsg.Sealed(
            type = type,
            codecId = 0xFF.toByte(),
            sessionId = k.sessionId.copyOf(),
            key = k.controlKey,
            role = hs.myRole,
            plaintext = plaintext.copyOf(),
            generation = sessionGeneration,
        )
        plaintext.fill(0)
        val critical = type == MessageType.KEY_CONFIRM ||
            type == MessageType.SAS_CONFIRM
        if (!enqueueOutbound(msg, critical)) {
            Log.w(TAG, "outbound queue full; dropping control frame type=$type")
            return false
        }
        return true
    }

    /**
     * Freshness-first audio queue: on congestion, evict old unsent speech rather
     * than dropping every new frame and playing stale audio when the link recovers.
     */
    /** Queue an isolated copy; AudioEngine clears its capture-owned buffer after this callback. */
    private fun enqueueAudio(codecId: Byte, plaintext: ByteArray) {
        val k = hs.keys ?: return
        val msg = OutboundMsg.Sealed(
            type = MessageType.AUDIO,
            codecId = codecId,
            sessionId = k.sessionId.copyOf(),
            key = k.audioKey,
            role = hs.myRole,
            plaintext = plaintext.copyOf(),
            generation = sessionGeneration,
        )
        if (!enqueueOutbound(msg)) {
            Log.w(TAG, "realtime audio queue rejected a frame (pending=" + outboundQueue.size() + ")")
            return
        }
        val dropped = outboundQueue.droppedAudioFrames
        if (dropped >= lastLoggedAudioDrops + AUDIO_DROP_LOG_INTERVAL) {
            synchronized(audioDropLogLock) {
                if (dropped >= lastLoggedAudioDrops + AUDIO_DROP_LOG_INTERVAL) {
                    lastLoggedAudioDrops = dropped
                    AppLog.log(
                        TAG,
                        "realtime audio freshness drops=$dropped, pendingAudio=${outboundQueue.pendingAudioFrames()}, " +
                            "pendingMessages=${outboundQueue.size()}",
                    )
                }
            }
        }
    }

    init {
        audio.pipelineListener = this
    }

    // ------------------------------------------------------- public control

    /**
     * Codec policy, single source of truth: PCM16 requires 768 kbps before
     * protocol overhead and is not a usable voice profile over Bluetooth
     * Classic RFCOMM, so Bluetooth sessions always use Opus.
     */
    private fun resolveCodecPref(t: Transport, pref: Byte): Byte =
        if (t.type == TransportType.BLUETOOTH) CodecId.OPUS else pref

    /** Outgoing session: connect the transport, then run the handshake. */
    fun startOutgoing(t: Transport, peer: PeerDevice, codecPref: Byte = CodecId.OPUS) {
        if (!claimSessionStart("startOutgoing")) return
        // A fresh outgoing attempt supersedes any standing listen intent.
        listenIntent = null
        _role.value = Role.OUTGOING
        AppLog.log(TAG, "outgoing session start via ${t.type}")
        hs.myCodecPref = resolveCodecPref(t, codecPref)
        attachTransport(t, peer.displayName)
        val generation = sessionGeneration
        // The transport may already report CONNECTED (peer connected first);
        // the state-flow collector below only fires on *changes*.
        if (t.state.value == TransportState.CONNECTED) beginHandshake(generation)
        scope.launch {
            try {
                t.connect(peer)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A late failure of an old attempt must not fail a newer one.
                if (sessionGeneration == generation) {
                    fail(SessionError.TRANSPORT_LOST, origin = originForTransportFailure(t))
                }
            }
        }
    }

    /**
     * Starts an incoming listener. [onListeningReady] is invoked after the
     * transport has actually created its listening endpoint, not merely after
     * the UI tap. Bluetooth uses this to request system discoverability only
     * after its RFCOMM server socket is ready to accept connections.
     */
    fun acceptIncoming(
        t: Transport,
        codecPref: Byte = CodecId.OPUS,
        onListeningReady: (() -> Unit)? = null,
    ) {
        if (!claimSessionStart("acceptIncoming")) return
        _role.value = Role.INCOMING
        AppLog.log(TAG, "listening for incoming via ${t.type}")
        hs.myCodecPref = resolveCodecPref(t, codecPref)
        // Standing intent: survives bounded recoverable re-listen cycles
        // (see ListenIntent); cleared by user cancel/close or a terminal
        // failure. A fresh user listen gets a fresh recovery budget.
        listenIntent = ListenIntent(t, hs.myCodecPref)
        attachTransport(t, "")
        val listenerGeneration = sessionGeneration
        // The transport may already report CONNECTED (peer connected first);
        // the state-flow collector below only fires on *changes*.
        if (t.state.value == TransportState.CONNECTED) beginHandshake(listenerGeneration)
        launchListen(t, listenerGeneration, onListeningReady)
    }

    /**
     * Run transport.listen() for one incoming attempt. Shared by the
     * initial [acceptIncoming] and by re-listen recovery (which passes no
     * [onListeningReady]: discoverability was already requested for the
     * original listen and must not re-prompt after a forged HELLO).
     */
    private fun launchListen(
        t: Transport,
        listenerGeneration: Long,
        onListeningReady: (() -> Unit)? = null,
    ) {
        scope.launch {
            try {
                t.listen()
                // A canceled/failed old listener must not launch a late
                // discoverability prompt over a newer or already-ended session.
                if (onListeningReady != null &&
                    sessionGeneration == listenerGeneration &&
                    transport === t &&
                    _phase.value != Phase.IDLE &&
                    _phase.value != Phase.ENDED &&
                    t.state.value == TransportState.IDLE
                ) {
                    onListeningReady()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (sessionGeneration == listenerGeneration) {
                    fail(SessionError.TRANSPORT_LOST, origin = originForTransportFailure(t))
                }
            }
        }
    }

    /**
     * Classify a transport-level failure. Radio off / permission denied /
     * unsupported hardware are local faults: re-listening cannot fix them
     * and must not loop (Bluetooth-off mid-listen is terminal). Link loss
     * and connect/listen failures are [FailureOrigin.TRANSPORT] and may
     * recover an incoming attempt within the re-listen budget.
     */
    private fun originForTransportFailure(t: Transport): FailureOrigin =
        when (t.error.value) {
            is TransportError.RadioDisabled,
            is TransportError.PermissionDenied,
            is TransportError.Unsupported -> FailureOrigin.LOCAL
            else -> FailureOrigin.TRANSPORT
        }

    /** Atomically claims an idle manager so simultaneous Connect/Listen taps cannot race. */
    private fun claimSessionStart(operation: String): Boolean = synchronized(lifecycleLock) {
        if (_phase.value != Phase.IDLE) {
            AppLog.log(TAG, "$operation ignored: phase=${_phase.value}")
            false
        } else {
            _phase.value = Phase.CONNECTING_TRANSPORT
            true
        }
    }

    /**
     * Transition to ENDED once per active attempt; repeated failures must
     * not queue stale teardowns. Atomically (under [lifecycleLock], while
     * the pre-ENDED phase is still visible) decide whether this failure
     * may recover by re-listening, and if so claim one budget slot.
     * Returns (claimedEnded, recoveryPlanOrNull).
     */
    private fun claimEndedAndRecovery(origin: FailureOrigin): Pair<Boolean, RecoveryPlan?> =
        synchronized(lifecycleLock) {
            if (_phase.value == Phase.IDLE || _phase.value == Phase.ENDED) {
                false to null
            } else {
                val plan = claimRecoveryLocked(origin)
                _phase.value = Phase.ENDED
                true to plan
            }
        }

    /**
     * Recoverable iff: incoming role, still connecting/handshaking, peer
     * KEY_CONFIRM not yet accepted, origin is an unauthenticated peer or
     * the transport, the standing intent is for this transport, and the
     * 8-per-15-minutes budget has a slot. Caller holds [lifecycleLock].
     */
    private fun claimRecoveryLocked(origin: FailureOrigin): RecoveryPlan? {
        if (origin != FailureOrigin.UNAUTHENTICATED_PEER &&
            origin != FailureOrigin.TRANSPORT
        ) return null
        if (_role.value != Role.INCOMING) return null
        if (_phase.value != Phase.CONNECTING_TRANSPORT &&
            _phase.value != Phase.HANDSHAKE
        ) return null
        if (peerKeyConfirmAccepted) return null
        val intent = listenIntent ?: return null
        if (intent.transport !== transport) return null
        val now = elapsedClock()
        synchronized(intent) {
            while (intent.recoveryTimesMs.isNotEmpty() &&
                now - intent.recoveryTimesMs.first() > RELISTEN_WINDOW_MS
            ) {
                intent.recoveryTimesMs.removeFirst()
            }
            if (intent.recoveryTimesMs.size >= MAX_RELISTEN_RECOVERIES) {
                AppLog.log(
                    TAG,
                    "re-listen budget exhausted " +
                        "($MAX_RELISTEN_RECOVERIES in ${RELISTEN_WINDOW_MS}ms); not recovering",
                )
                return null
            }
            val index = intent.recoveryTimesMs.size
            intent.recoveryTimesMs.addLast(now)
            val backoffMs = minOf(
                RELISTEN_MAX_BACKOFF_MS,
                RELISTEN_BASE_BACKOFF_MS shl minOf(index, 4),
            )
            return RecoveryPlan(intent, backoffMs)
        }
    }

    /**
     * Side effects shared by fail()/endSessionInternal() once ENDED is
     * claimed: gate stall accounting for an unauthenticated incoming peer,
     * and clearing the listen intent when this failure is terminal (no
     * recovery plan). A granted plan keeps the intent installed so the
     * teardown recovery identity re-check can pass.
     */
    private fun onAttemptEnded(origin: FailureOrigin, plan: RecoveryPlan?) {
        if (origin == FailureOrigin.UNAUTHENTICATED_PEER &&
            _role.value == Role.INCOMING &&
            !peerKeyConfirmAccepted
        ) {
            try {
                transport?.noteUnauthenticatedPeerFailure()
            } catch (e: Exception) {
                Log.w(TAG, "noteUnauthenticatedPeerFailure failed: ${e.javaClass.simpleName}")
            }
        }
        if (plan == null) listenIntent = null
    }

    private fun attachTransport(t: Transport, peerName: String) {
        detachTransport()
        sessionGeneration++
        val generation = sessionGeneration
        attemptStartedAtMs = elapsedClock()
        transportConnectedAtMs = null
        sessionEstablishedAtMs = null
        transport = t
        peerKeyConfirmAccepted = false
        startSender(t, generation)
        _peerName.value = peerName
        _transportType.value = t.type
        _error.value = null
        transportWasConnected = false
        AppLog.log(TAG, "session attempt=$generation started (transport=${t.type})")
        // The transport's inbound SharedFlow is intentionally unbuffered so
        // slow frame processing backpressures the reader rather than queueing a
        // second's worth of stale voice. Subscribe synchronously before the state
        // watcher starts the handshake or connect()/listen() can produce frames.
        // Both collectors capture the generation: cancelled without join, a
        // zombie emission from the previous attempt is dropped, not processed
        // into this session.
        collectJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            t.incomingFrames.collect { bytes -> onRawFrame(bytes, generation) }
        }
        transportWatchJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            t.state.collect { st ->
                // Serialized with detachTransport's generation increment
                // (same lock as onRawFrame): a stale watcher either runs
                // entirely before the increment or sees it and drops out —
                // it cannot fail/end/begin a newer session.
                synchronized(handshakeFrameLock) {
                if (generation != sessionGeneration) return@synchronized
                _transportState.value = st
                when (st) {
                    TransportState.CONNECTED -> {
                        if (!transportWasConnected) {
                            transportWasConnected = true
                            val connectedAt = elapsedClock()
                            transportConnectedAtMs = connectedAt
                            val setupMs = attemptStartedAtMs
                                ?.let { (connectedAt - it).coerceAtLeast(0L) } ?: -1L
                            AppLog.log(
                                TAG,
                                "session transport connected: attempt=$generation, " +
                                    "transport=${t.type}, elapsedMs=$setupMs",
                            )
                        }
                        if (_phase.value == Phase.CONNECTING_TRANSPORT) {
                            beginHandshake(generation)
                        }
                    }
                    TransportState.FAILED -> {
                        if (_phase.value != Phase.IDLE && _phase.value != Phase.ENDED) {
                            fail(
                                transportErrorToSession(t.error.value),
                                origin = originForTransportFailure(t),
                            )
                        }
                    }
                    TransportState.IDLE -> {
                        // Only a *loss* ends the session: IDLE before the
                        // first CONNECTED is just the transport's rest state.
                        if (transportWasConnected &&
                            _phase.value != Phase.IDLE && _phase.value != Phase.ENDED
                        ) {
                            endSessionInternal(
                                SessionError.TRANSPORT_LOST,
                                notifyPeer = false,
                                origin = originForTransportFailure(t),
                            )
                        }
                    }
                    else -> Unit
                }
                }
            }
        }
    }

    private fun detachTransport() {
        // Invalidate the old generation FIRST, serialized with inbound-frame
        // processing: an in-flight onRawFrame finishes before the increment,
        // and anything queued behind it sees the new generation and drops
        // out. Cancellation alone (no join) cannot guarantee that.
        synchronized(handshakeFrameLock) { sessionGeneration++ }
        stopSender()
        collectJob?.cancel(); collectJob = null
        transportWatchJob?.cancel(); transportWatchJob = null
        livenessJob?.cancel(); livenessJob = null
        floorRetryJob?.cancel(); floorRetryJob = null
        pttRequestQueued = false
        floorRetryAttempt = 0
        transport = null
    }

    /** User compared the SAS codes shown on both devices. */
    fun confirmSas(match: Boolean) = synchronized(handshakeFrameLock) {
        if (_phase.value != Phase.AWAITING_SAS_CONFIRM) return@synchronized
        if (!match) {
            // User rejected the SAS: terminal, never auto-re-listen.
            endSessionInternal(
                SessionError.AUTH_MISMATCH, notifyPeer = true,
                disconnectReason = DisconnectReason.AUTH_MISMATCH,
                origin = FailureOrigin.USER,
            )
            return@synchronized
        }
        selfSasConfirmed = true
        // Queue the final SAS confirmation and claim ENTERING_SESSION while
        // serialized against inbound frames. A fast peer cannot send PROFILE
        // into the old SAS-phase dispatcher between these two operations.
        if (!enqueueControl(MessageType.SAS_CONFIRM, ByteArray(0))) {
            fail(SessionError.PROTOCOL_ERROR, "could not enqueue SAS_CONFIRM")
            return@synchronized
        }
        maybeEnterSession()
    }

    /** Push-to-talk button state. */
    fun setPttPressed(pressed: Boolean) {
        pttHeld = pressed
        if (!pressed) {
            // Releasing cancels any queued/retried request. If a GRANT is
            // already in flight it will be answered with FLOOR_RELEASE on
            // arrival (see FLOOR_GRANT handling), freeing the peer at once
            // instead of after its lease.
            pttRequestQueued = false
            floorRetryAttempt = 0
            floorRetryJob?.cancel(); floorRetryJob = null
        }
        if (_phase.value != Phase.IN_SESSION) return
        if (pressed) {
            if (_isTransmitting.value || floor.selfRequestPending) return
            floorRetryAttempt = 0
            if (floor.holder == FloorController.Holder.PEER) {
                // Queue the request: if PTT is still held when the peer
                // releases, we take the floor without a re-press.
                pttRequestQueued = true
                _error.value = SessionError.PEER_BUSY
                return
            }
            if (floor.requestFloor()) {
                enqueueControl(MessageType.FLOOR_REQUEST, ByteArray(0))
            } else if (pttHeld) {
                pttRequestQueued = true
            }
        } else {
            floor.cancelRequest()
            if (_isTransmitting.value) {
                stopTransmit()
                floor.releaseSelf() // SelfReleased event also stops; idempotent
                enqueueControl(MessageType.FLOOR_RELEASE, ByteArray(0))
            }
        }
    }

    /**
     * Re-request the floor after a DENY while PTT stays held (glare against
     * a peer that does not yield, or a busy peer). Randomized exponential
     * backoff desynchronizes the two sides; bounded attempts, and every
     * wakeup re-checks generation/phase/PTT so a stale retry can never
     * request the floor in a newer session or after release.
     */
    private fun scheduleFloorRetry() {
        if (!pttHeld || _phase.value != Phase.IN_SESSION) return
        pttRequestQueued = true
        if (floorRetryAttempt >= FloorController.MAX_FLOOR_RETRY_ATTEMPTS) {
            // Stop polling, but stay queued: a later peer release still
            // re-requests while PTT is held.
            return
        }
        val generation = sessionGeneration
        val delayMs = FloorController.retryDelayMs(
            floorRetryAttempt,
            Random.nextLong(0L, 251L),
        )
        floorRetryAttempt++
        floorRetryJob?.cancel()
        floorRetryJob = scope.launch {
            delay(delayMs)
            if (generation != sessionGeneration || !pttHeld ||
                _phase.value != Phase.IN_SESSION ||
                _isTransmitting.value || floor.selfRequestPending
            ) return@launch
            if (floor.holder == FloorController.Holder.PEER) {
                // Peer is transmitting; PeerReleasedFloor re-requests for us.
                pttRequestQueued = true
                return@launch
            }
            if (floor.requestFloor()) {
                enqueueControl(MessageType.FLOOR_REQUEST, ByteArray(0))
            }
        }
    }

    /**
     * Deterministic glare tie-break, computed identically on both sides from
     * the identity IDs exchanged in KEY_EXCHANGE: the side with the smaller
     * ID wins. Missing/equal IDs fall back to legacy deny + DENY retry.
     */
    private fun localWinsGlare(): Boolean {
        val mine = hs.myIdentityId
        val peer = hs.peerIdentityId ?: return true
        if (mine.isEmpty() || peer.isEmpty()) return true
        for (i in 0 until minOf(mine.size, peer.size)) {
            val a = mine[i].toInt() and 0xFF
            val b = peer[i].toInt() and 0xFF
            if (a != b) return a < b
        }
        return true
    }

    fun clearError() {
        _error.value = null
    }

    /** Guards teardown: one ordered teardown at a time; the body is idempotent. */
    private val teardownMutex = Mutex()

    /**
     * Public/user end: ends the session, wipes hs.keys, stops audio,
     * disconnects transport. Clears the listen intent unconditionally —
     * even when the attempt already ENDED and a re-listen recovery is
     * serving its backoff — so a user cancel can never be resurrected
     * by a pending recovery (its identity re-check will fail).
     */
    fun endSession(
        error: SessionError? = null,
        notifyPeer: Boolean = true,
        disconnectReason: Byte = DisconnectReason.USER_HANGUP,
    ) {
        listenIntent = null
        endSessionInternal(error, notifyPeer, disconnectReason, FailureOrigin.USER)
    }

    /**
     * Internal end with failure classification. Default origin is
     * [FailureOrigin.LOCAL] (terminal); peer/transport call sites pass
     * their origin explicitly so recoverable incoming failures can
     * re-listen within budget instead of burning the listen intent.
     */
    private fun endSessionInternal(
        error: SessionError? = null,
        notifyPeer: Boolean = true,
        disconnectReason: Byte = DisconnectReason.USER_HANGUP,
        origin: FailureOrigin = FailureOrigin.LOCAL,
    ) {
        val phaseBeforeEnd = _phase.value
        val (claimed, plan) = claimEndedAndRecovery(origin)
        if (!claimed) return
        onAttemptEnded(origin, plan)
        val activeTransport = transport
        val endedAt = elapsedClock()
        val elapsedSinceAttemptMs = attemptStartedAtMs
            ?.let { (endedAt - it).coerceAtLeast(0L) } ?: -1L
        val activeSessionMs = sessionEstablishedAtMs
            ?.let { (endedAt - it).coerceAtLeast(0L) } ?: -1L
        AppLog.log(
            TAG,
            "session ending: attempt=$sessionGeneration, " +
                "reason=${error?.name ?: "USER_HANGUP"}, elapsedSinceAttemptMs=$elapsedSinceAttemptMs, " +
                "activeSessionMs=$activeSessionMs, previousPhase=$phaseBeforeEnd, " +
                "transport=${activeTransport?.type}, transportState=${activeTransport?.state?.value}, " +
                "notifyPeer=$notifyPeer, origin=$origin, relisten=${plan != null}",
        )
        // Enqueue DISCONNECT while the sender is still running; the flush
        // delay below gives it a bounded window to go out.
        if (notifyPeer && hs.keys != null) {
            enqueueControl(MessageType.DISCONNECT, byteArrayOf(disconnectReason))
        }
        val generation = sessionGeneration
        scope.launch {
            delay(150) // best-effort flush before socket close
            teardown(error, generation, plan)
        }
    }

    /**
     * One explicit, idempotent, ordered teardown (HS-03). Safe to call
     * twice, concurrently, after partial init, mid-handshake, or after
     * transport loss. Key wiping is best-effort minimization of secret
     * lifetime in memory — the JVM/GC may retain copies elsewhere.
     */
    /**
     * Wipe all key material and identity secrets. Extracted from teardown()
     * and close(): this is exactly the code that must never drift between
     * the two paths. Callers handle transport/audio/flags around it.
     */
    private fun wipeSecrets() {
        hs.wipe()
        // Each close guarded: a throwing codec close must not abort the
        // rest of the wipe — and via close(), must never skip scheduling
        // the cleanup block (its callback releases the service wake lock).
        try {
            codec?.close()
        } catch (e: Exception) {
            Log.w(TAG, "wipeSecrets: codec close failed: ${e.javaClass.simpleName}")
        }
        codec = null
        try {
            txCodec?.close()
        } catch (e: Exception) {
            Log.w(TAG, "wipeSecrets: txCodec close failed: ${e.javaClass.simpleName}")
        }
        txCodec = null
        _peerIdentityTrusted.value = false
        _peerIdentityFingerprint.value = null
    }

    private suspend fun teardown(error: SessionError?, generation: Long, plan: RecoveryPlan? = null) =
        teardownMutex.withLock {
        // A teardown queued for an old attempt (e.g. endSession's flush
        // delay, overtaken by close() + a fresh session) must not tear down
        // the newer session. Checked once at entry: detachTransport below
        // increments the generation as part of this teardown.
        if (generation != sessionGeneration) {
            AppLog.log(TAG, "stale teardown skipped (attempt=$generation)")
            return@withLock
        }
        cancelDeadlines()
        stopTransmit()
        stopSenderAndJoin() // flush-then-wipe: join the sender before hs.keys are wiped below
        livenessJob?.cancel(); livenessJob = null
        synchronized(sessionEntryLock) {
            runOnAudioExecutor {
                try { audio.stopPlayback() } catch (e: Exception) { Log.w(TAG, "teardown: stopPlayback failed: ${e.javaClass.simpleName}") }
            }
            // Barrier: the queued stopCapture/stopPlayback above must finish
            // before wipeSecrets() closes the codecs below.
            drainAudioExecutor()
            floor.reset()
            jitter.reset()
            // replay/authFailureLimiter are reset in beginHandshake(),
            // not here: the window must cover the attempt end-to-end and
            // only a fresh attempt (fresh keys, fresh peer seq space)
            // may clear it.
            receivedAudioSeq = 0
            synchronized(handshakeFrameLock) { clearPendingSessionFramesLocked() }
            // hs.wipe() inside wipeSecrets() already reset all handshake flags
            // (sent markers, hello/codec state); do not duplicate them here.
            wipeSecrets()
        }
        pendingKeyConfirms.clear()
        pendingSasConfirms.clear()
        handshakeStarted = false
        selfSasConfirmed = false
        _sasCode.value = null
        _peerSasConfirmed.value = false
        _isTransmitting.value = false
        _floorHolder.value = FloorController.Holder.NONE
        _voiceLevel.value = 0f
        peerKeyConfirmAccepted = false
        // A granted recovery is not a user-visible failure: keep the error
        // clear while re-listening. Budget exhaustion / terminal failure
        // (plan == null) surfaces the error at IDLE as before.
        _error.value = if (plan == null) error else null
        if (plan != null && recoverRelisten(plan)) {
            // Phase went ENDED -> CONNECTING_TRANSPORT inside recovery and
            // never emitted IDLE, so VoiceService does not stopSelf and
            // the foreground notification stays up across the re-listen.
            AppLog.log(TAG, "session teardown recovered into re-listen")
            return@withLock
        }
        if (plan != null) _error.value = error
        try {
            transport?.disconnect()
        } catch (e: Exception) { Log.w(TAG, "teardown: transport disconnect failed: ${e.javaClass.simpleName}") }
        detachTransport()
        _transportType.value = null
        _role.value = Role.NONE
        if (plan != null && listenIntent === plan.intent) listenIntent = null
        AppLog.log(TAG, "session teardown complete: reason=${error?.name ?: "USER_HANGUP"}")
        synchronized(lifecycleLock) { _phase.value = Phase.IDLE }
    }

    /**
     * Bounded re-listen recovery, run inside teardown (teardownMutex held,
     * phase ENDED). Serves the backoff in slices so a user cancel (which
     * clears the intent) aborts promptly, resets the same transport, then
     * re-attaches it and listens again — without re-firing
     * onListeningReady. The intent identity is re-checked after backoff
     * AND after reset: a cancel during either must not resurrect a
     * listener. Returns true when the new listening attempt is live
     * (phase CONNECTING_TRANSPORT, role INCOMING); false to fall through
     * to the normal IDLE teardown.
     */
    private suspend fun recoverRelisten(plan: RecoveryPlan): Boolean {
        if (listenIntent !== plan.intent) return false
        AppLog.log(
            TAG,
            "re-listening after recoverable failure (backoffMs=${plan.backoffMs}, " +
                "transport=${plan.intent.transport.type})",
        )
        var remainingMs = plan.backoffMs
        while (remainingMs > 0L) {
            if (listenIntent !== plan.intent) {
                AppLog.log(TAG, "re-listen cancelled during backoff; not resurrecting")
                return false
            }
            val sliceMs = minOf(remainingMs, RELISTEN_CANCEL_POLL_MS)
            delay(sliceMs)
            remainingMs -= sliceMs
        }
        if (listenIntent !== plan.intent) return false
        try {
            plan.intent.transport.resetForRelisten()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "resetForRelisten failed: ${e.javaClass.simpleName}")
            AppLog.log(TAG, "re-listen reset failed: ${e.javaClass.simpleName}")
            return false
        }
        if (listenIntent !== plan.intent) {
            AppLog.log(TAG, "re-listen cancelled during transport reset; not resurrecting")
            return false
        }
        detachTransport()
        _role.value = Role.INCOMING
        hs.myCodecPref = plan.intent.codecPref
        // Publish CONNECTING_TRANSPORT before attach so the new watcher's
        // first CONNECTED (peer already reconnected) starts the handshake,
        // and so phase never passes through IDLE.
        synchronized(lifecycleLock) { _phase.value = Phase.CONNECTING_TRANSPORT }
        attachTransport(plan.intent.transport, "")
        val listenerGeneration = sessionGeneration
        if (plan.intent.transport.state.value == TransportState.CONNECTED) {
            beginHandshake(listenerGeneration)
        }
        launchListen(plan.intent.transport, listenerGeneration)
        return true
    }

    /**
     * Fast synchronous path for Service.onDestroy (HS-03): stops audio and
     * wipes hs.keys immediately without depending on the service scope (which
     * onDestroy is about to cancel). Transport close runs best-effort.
     *
     * Residual race (intentional): unlike teardown()'s stopSenderAndJoin(),
     * this cancels the sender without joining it — a sender suspended
     * mid-frame-build may race wipeSecrets(). Joining here could block
     * onDestroy past the ANR threshold on a stuck HAL, which is worse than
     * the race: encode-after-close is caught per frame and OpusCodec.close()
     * is serialized on the codec lock, so there is no native use-after-free.
     *
     * @param onCleanupDone invoked on the cleanup thread after the async
     * transport disconnect, executor drain, and shutdown complete — use it
     * to release resources (e.g. the service wake lock) that must outlive
     * the whole teardown. Never null-checked by callers; always invoked
     * exactly once per close() unless the process dies first (in which case
     * the OS releases the wake lock anyway).
     */
    fun close(onCleanupDone: (() -> Unit)? = null) {
        // Terminal: a pending re-listen recovery must not resurrect.
        listenIntent = null
        peerKeyConfirmAccepted = false
        synchronized(lifecycleLock) { _phase.value = Phase.ENDED }
        // The WHOLE synchronous prologue is guarded (round-7 M2): the
        // cleanup block below must be scheduled on every path — the
        // onCleanupDone contract depends on it — so no step here may
        // throw out of close(). The unguarded steps were individually
        // "cannot fail" (job cancels, flag resets, an executor submit),
        // but a concurrent double-close races them: close #1's async
        // block can shut down the audio executor between close #2's
        // isShutdown check and its execute(), and the resulting
        // RejectedExecutionException escaped before the cleanup block
        // was ever scheduled — its callback would never fire.
        try {
            cancelDeadlines()
            // Invalidate collectors/sender/queued teardowns of this attempt
            // immediately, serialized with inbound-frame processing.
            synchronized(handshakeFrameLock) {
                sessionGeneration++
                clearPendingSessionFramesLocked()
            }
            stopSender()
            floorRetryJob?.cancel(); floorRetryJob = null
            pttRequestQueued = false
            runOnAudioExecutor {
                try { audio.stopCapture() } catch (e: Exception) { Log.w(TAG, "close: stopCapture failed: ${e.javaClass.simpleName}") }
                try { audio.stopPlayback() } catch (e: Exception) { Log.w(TAG, "close: stopPlayback failed: ${e.javaClass.simpleName}") }
            }
            // wipeSecrets() stays synchronous: it is fast (no HAL, no
            // blocking) and must run before onDestroy returns. The
            // drain/shutdown barrier moves off the main thread below:
            // drainAudioExecutor() can block up to 5s (the ANR threshold)
            // on a stuck HAL/worker, and the barrier is not needed for
            // correctness — encode-after-close is caught per frame and
            // OpusCodec.close() is serialized on the codec lock, so
            // there is no native use-after-free.
            try {
                wipeSecrets()
            } catch (e: Exception) {
                Log.w(TAG, "close: wipeSecrets failed: ${e.javaClass.simpleName}")
            }
            jitter.reset()
            // replay window: reset only by the next beginHandshake().
            pendingKeyConfirms.clear()
            pendingSasConfirms.clear()
            handshakeStarted = false
            selfSasConfirmed = false
            _sasCode.value = null
            _peerSasConfirmed.value = false
            _isTransmitting.value = false
            _floorHolder.value = FloorController.Holder.NONE
            _voiceLevel.value = 0f
            _role.value = Role.NONE
        } catch (e: Exception) {
            Log.w(TAG, "close: sync prologue failed: ${e.javaClass.simpleName}")
        }

        // This must not use the service's child scope: VoiceService.onDestroy()
        // cancels that scope immediately after close() returns. Serialize final
        // transport cleanup with an in-flight teardown and keep it non-cancellable.
        cleanupScope.launch {
            try {
                withContext(NonCancellable) {
                    teardownMutex.withLock {
                        try { transport?.disconnect() } catch (e: Exception) { Log.w(TAG, "cleanup: transport disconnect failed: ${e.javaClass.simpleName}") }
                        try { detachTransport() } catch (e: Exception) { Log.w(TAG, "cleanup: detachTransport failed: ${e.javaClass.simpleName}") }
                        _transportType.value = null
                        synchronized(lifecycleLock) { _phase.value = Phase.IDLE }
                    }
                }
                // Off-main barrier (was on the main thread above): let the
                // queued stopCapture/stopPlayback finish, then shut the executor
                // down. Runs here — not on the main thread — because the drain
                // can block up to 5s on a stuck HAL/worker (the ANR threshold).
                // No self-deadlock: neither close() nor teardown() runs on the
                // audio executor thread.
                try {
                    drainAudioExecutor()
                    audioExecutor.shutdown()
                } catch (e: Exception) {
                    Log.w(TAG, "cleanup: audio executor shutdown failed: ${e.javaClass.simpleName}")
                }
            } finally {
                // Hard contract (see KDoc): the callback fires exactly once
                // on EVERY path — VoiceService releases its wake lock only
                // here, and a swallowed failure would hold it until process
                // death. The cleanup scope is deliberately NOT cancelled at
                // the end of this block: cancelling the shared scope from
                // inside one close() would smother a second close()'s block
                // before it ever runs (its callback would never fire). The
                // scope is idle once cleanup completes and dies with the
                // manager.
                try {
                    onCleanupDone?.invoke()
                } catch (e: Exception) {
                    Log.w(TAG, "cleanup: onCleanupDone failed: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    // ------------------------------------------------------- handshake

    private fun beginHandshake(generation: Long) {
        synchronized(handshakeFrameLock) {
        // A stale watcher/collector must not start a handshake for a newer
        // (or already-ended) attempt.
        if (generation != sessionGeneration) return@synchronized
        // A CONNECTED state callback and the first inbound HELLO can race on
        // different dispatcher threads. Keep startup atomic with inbound frame
        // processing so the commitment/reveal exchange cannot overtake local HELLO.
        if (handshakeStarted) return@synchronized
        handshakeStarted = true
        clearPendingSessionFramesLocked()
        // Per-attempt handshake state: single source of truth is
        // HandshakeStateMachine.resetForNewHandshake(). This only runs on
        // the first handshake (fields already zero) or after teardown()
        // (which ran hs.wipe() via wipeSecrets()), so nothing else needs
        // clearing here.
        hs.resetForNewHandshake()
        _phase.value = Phase.HANDSHAKE
        startHandshakeDeadline()
        try {
            hs.myIdentityId = peerIdentityStore.localIdentityId()
            hs.myIdentityPublicKey = peerIdentityStore.localPublicKey()
            require(hs.myIdentityId.size == SessionCrypto.IDENTITY_ID_BYTES) {
                "local identity ID must be 16 bytes"
            }
            SessionCrypto.decodePublicKey(hs.myIdentityPublicKey)
        } catch (e: Exception) {
            Log.e(TAG, "local identity key unavailable: ${e.javaClass.simpleName}")
            fail(SessionError.PROTOCOL_ERROR, "local identity key unavailable")
            return@synchronized
        }
        try {
            hs.myKeyPair = SessionCrypto.generateEphemeralKeyPair()
            // Invariant: assigned immediately above in this same try block.
            hs.myPubBytes = SessionCrypto.encodePublicKey(checkNotNull(hs.myKeyPair) { "ephemeral keypair just generated" }.public)
            hs.myNonce = SessionCrypto.newNonce16()
            hs.myCommitSalt = SessionCrypto.newCommitmentSalt()
        } catch (e: Exception) {
            // Guarded like the identity load above (round-7 L2): a
            // provider failure here used to propagate into the transport
            // callback that invoked beginHandshake, cancelling that
            // attempt's collector coroutine while handshakeStarted
            // stayed true — the session then sat in HANDSHAKE with dead
            // watchers until the 30 s deadline instead of failing
            // immediately with PROTOCOL_ERROR.
            Log.e(TAG, "ephemeral key generation failed: ${e.javaClass.simpleName}")
            fail(SessionError.PROTOCOL_ERROR, "ephemeral key generation failed")
            return@synchronized
        }
        sendSequence.reset()
        // The peer's sequence space restarts with its fresh ephemeral
        // keys, so the replay window and auth-failure cap restart here —
        // and ONLY here. In particular they are not reset on session
        // entry: sealed handshake frames recorded below stay replay-proof
        // for the whole session.
        replay.reset()
        authFailureLimiter.reset()
        // Confirm stashes are per-attempt: nothing held from a
        // previous attempt may be tried against fresh keys.
        pendingKeyConfirms.clear()
        pendingSasConfirms.clear()
        sequenceExhaustionTriggered.set(false)
        lastPeerSeen = elapsedClock()
        // Queue our protocol preamble before another thread can process the
        // peer HELLO and enqueue KEY_COMMIT. The sender serializes this FIFO.
        val hello = byteArrayOf(Protocol.VERSION, hs.myCodecPref)
        if (!enqueuePlain(MessageType.HELLO, hello)) {
            fail(SessionError.PROTOCOL_ERROR, "could not enqueue HELLO")
            return@synchronized
        }
        Log.i(TAG, "handshake started, HELLO sent")
        val handshakeElapsedMs = attemptStartedAtMs
            ?.let { (elapsedClock() - it).coerceAtLeast(0L) } ?: -1L
        AppLog.log(
            TAG,
            "handshake started: attempt=$sessionGeneration, elapsedSinceAttemptMs=$handshakeElapsedMs, " +
                "HELLO sent (localProtocolVersion=${Protocol.VERSION.toInt() and 0xFF}, " +
                "codecPreference=${hs.myCodecPref.toInt() and 0xFF})",
        )
        }
    }

    /**
     * Handshake deadline (HS-07): a peer that disappears mid-handshake
     * causes bounded teardown, not an indefinite spinner.
     */
    private fun startHandshakeDeadline() {
        handshakeDeadlineJob?.cancel()
        val gen = sessionGeneration
        handshakeDeadlineJob = scope.launch {
            delay(Protocol.HANDSHAKE_TIMEOUT_MS)
            if (sessionGeneration == gen && _phase.value == Phase.HANDSHAKE) {
                Log.w(TAG, "handshake timed out")
                AppLog.log(TAG, "handshake timed out")
                endSessionInternal(SessionError.PEER_TIMEOUT, notifyPeer = false, origin = FailureOrigin.UNAUTHENTICATED_PEER)
            }
        }
    }

    /**
     * SAS confirmation deadline (HS-07): fails closed if the peer never
     * confirms. Both sides must explicitly confirm before audio flows.
     */
    private fun startSasDeadline() {
        sasDeadlineJob?.cancel()
        val gen = sessionGeneration
        sasDeadlineJob = scope.launch {
            delay(Protocol.SAS_CONFIRM_TIMEOUT_MS)
            if (sessionGeneration == gen && _phase.value == Phase.AWAITING_SAS_CONFIRM) {
                Log.w(TAG, "SAS confirmation timed out")
                AppLog.log(TAG, "SAS confirmation timed out")
                endSessionInternal(
                    SessionError.PEER_TIMEOUT,
                    notifyPeer = true,
                    disconnectReason = DisconnectReason.PEER_TIMEOUT,
                    origin = FailureOrigin.AUTHENTICATED_PEER,
                )
            }
        }
    }

    private fun cancelDeadlines() {
        handshakeDeadlineJob?.cancel(); handshakeDeadlineJob = null
        sasDeadlineJob?.cancel(); sasDeadlineJob = null
    }

    /** Called only while holding handshakeFrameLock. Keeps early session traffic bounded and ordered. */
    private fun queuePendingSessionFrameLocked(frame: Frame) {
        // Cheap session binding before buffering: frames for a foreign
        // session can never authenticate at drain time, and letting them
        // occupy the bounded entry buffer would let a flood of them
        // trip the buffer limit and fail an otherwise healthy session
        // entry. Full AEAD + replay checks still run at drain.
        val activeKeys = hs.keys
        if (activeKeys == null || !MessageDigest.isEqual(frame.sessionId, activeKeys.sessionId)) {
            frame.payload.fill(0)
            recordAuthFailure()
            return
        }
        val frameBytes = frame.payload.size
        if (pendingSessionFrames.size >= MAX_PENDING_SESSION_FRAMES ||
            pendingSessionFrameBytes + frameBytes > MAX_PENDING_SESSION_FRAME_BYTES
        ) {
            frame.payload.fill(0)
            AppLog.log(TAG, "session-entry frame buffer limit exceeded; failing closed")
            fail(SessionError.PROTOCOL_ERROR, "too many frames arrived during audio initialization", origin = FailureOrigin.AUTHENTICATED_PEER)
            return
        }
        if (pendingSessionFrames.isEmpty()) AppLog.log(TAG, "buffering session frames while audio initializes")
        pendingSessionFrames.addLast(frame)
        pendingSessionFrameBytes += frameBytes
    }

    /** Called only while holding handshakeFrameLock. Wipes ciphertext for frames not consumed. */
    private fun clearPendingSessionFramesLocked() {
        while (pendingSessionFrames.isNotEmpty()) pendingSessionFrames.removeFirst().payload.fill(0)
        pendingSessionFrameBytes = 0
    }

    /** Called only while holding handshakeFrameLock after the phase is IN_SESSION. */
    private fun drainPendingSessionFramesLocked() {
        var drained = 0
        while (pendingSessionFrames.isNotEmpty() && _phase.value == Phase.IN_SESSION) {
            val frame = pendingSessionFrames.removeFirst()
            pendingSessionFrameBytes = (pendingSessionFrameBytes - frame.payload.size).coerceAtLeast(0)
            try { handleSessionFrame(frame) } finally { frame.payload.fill(0) }
            drained++
        }
        if (_phase.value != Phase.IN_SESSION) clearPendingSessionFramesLocked()
        if (drained > 0) AppLog.log(TAG, "processed $drained buffered session frame(s) after audio initialization")
    }

    private fun onRawFrame(bytes: ByteArray, generation: Long) {
        synchronized(handshakeFrameLock) {
        // Drop frames from a previous attempt's collector (cancelled without
        // join). Checked under the lock detachTransport increments under, so
        // a frame either processes entirely before detach or not at all.
        if (generation != sessionGeneration) return@synchronized
        // An inbound frame proves that the transport's data path is already
        // usable, even if its CONNECTED state update is still queued behind the
        // socket-reader callback. Starting the handshake only when state ==
        // CONNECTED drops a valid early HELLO; the peer then receives our
        // KEY_EXCHANGE and rejects it as "before HELLO". Keep this idempotent
        // and start on any first frame while the session still owns the
        // CONNECTING_TRANSPORT phase. The frame is still validated below.
        if (_phase.value == Phase.CONNECTING_TRANSPORT) {
            val observedState = transport?.state?.value
            AppLog.log(
                TAG,
                "starting handshake on first inbound frame before transport-state observer " +
                    "(transportState=$observedState)",
            )
            beginHandshake(generation)
        }

        val frame = try {
            Frame.decode(bytes)
        } catch (e: FrameException) {
            Log.w(TAG, "dropping malformed frame: ${e.message}")
            AppLog.log(
                TAG,
                "inbound frame rejected (phase=${_phase.value}, bytes=${bytes.size}, reason=${e.message})",
            )
            if (_phase.value == Phase.IN_SESSION || _phase.value == Phase.ENTERING_SESSION) {
                recordAuthFailure()
            } else if (_phase.value == Phase.HANDSHAKE ||
                _phase.value == Phase.AWAITING_SAS_CONFIRM
            ) {
                fail(
                    SessionError.PROTOCOL_ERROR,
                    "malformed handshake frame: ${e.message}",
                    origin = if (_phase.value == Phase.AWAITING_SAS_CONFIRM) FailureOrigin.AUTHENTICATED_PEER else FailureOrigin.UNAUTHENTICATED_PEER,
                )
            }
            return
        }
        when (_phase.value) {
            Phase.HANDSHAKE -> handleHandshakeFrame(frame)
            Phase.AWAITING_SAS_CONFIRM -> handleSasPhaseFrame(frame)
            Phase.ENTERING_SESSION -> queuePendingSessionFrameLocked(frame)
            Phase.IN_SESSION -> handleSessionFrame(frame)
            else -> frame.payload.fill(0)
        }
        }
    }

    private fun handleHandshakeFrame(frame: Frame) {
        if (MessageType.isPlaintext(frame.type) &&
            (frame.codecId != 0xFF.toByte() || frame.sessionId.any { it != 0.toByte() })
        ) {
            fail(SessionError.PROTOCOL_ERROR, "invalid plaintext handshake frame header", origin = FailureOrigin.UNAUTHENTICATED_PEER)
            return
        }
        // A valid HELLO is the protocol preamble. TCP preserves send order, so
        // accepting KEY_EXCHANGE first would mean the peer skipped validation
        // of protocol version and codec negotiation.
        if (!hs.peerHelloReceived &&
            frame.type != MessageType.HELLO &&
            frame.type != MessageType.DISCONNECT
        ) {
            fail(
                SessionError.PROTOCOL_ERROR,
                "received frame type=${frame.type.toInt() and 0xFF} before HELLO",
                origin = FailureOrigin.UNAUTHENTICATED_PEER,
            )
            return
        }
        when (frame.type) {
            MessageType.HELLO -> {
                if (hs.peerHelloReceived) {
                    fail(SessionError.PROTOCOL_ERROR, "duplicate HELLO", origin = FailureOrigin.UNAUTHENTICATED_PEER)
                    return
                }
                val peerVersion = frame.payload.getOrNull(0)?.toInt()?.and(0xFF)
                val peerPrefValue = frame.payload.getOrNull(1)?.toInt()?.and(0xFF)
                if (frame.payload.size != 2 || frame.payload[0] != Protocol.VERSION) {
                    fail(
                        SessionError.PROTOCOL_ERROR,
                        "invalid HELLO (payloadBytes=${frame.payload.size}, peerVersion=$peerVersion, " +
                            "expectedVersion=${Protocol.VERSION.toInt() and 0xFF})",
                        origin = FailureOrigin.UNAUTHENTICATED_PEER,
                    )
                    return
                }
                val peerPref = frame.payload[1]
                if (peerPref != CodecId.OPUS && peerPref != CodecId.PCM16) {
                    fail(
                        SessionError.PROTOCOL_ERROR,
                        "unsupported codec preference=$peerPrefValue in HELLO",
                        origin = FailureOrigin.UNAUTHENTICATED_PEER,
                    )
                    return
                }
                hs.peerCodecPref = peerPref
                hs.peerHelloReceived = true
                AppLog.log(
                    TAG,
                    "received compatible HELLO (protocolVersion=$peerVersion, codecPreference=$peerPrefValue)",
                )
                activeCodecId = minOf(hs.myCodecPref, peerPref)
                if (!hs.keyCommitSent) sendKeyCommit()
            }
            MessageType.KEY_COMMIT -> {
                if (frame.payload.size != SessionCrypto.COMMITMENT_BYTES) {
                    fail(SessionError.PROTOCOL_ERROR, "invalid KEY_COMMIT length", origin = FailureOrigin.UNAUTHENTICATED_PEER)
                    return
                }
                if (hs.peerKeyCommitment != null) {
                    fail(SessionError.PROTOCOL_ERROR, "duplicate KEY_COMMIT", origin = FailureOrigin.UNAUTHENTICATED_PEER)
                    return
                }
                if (!hs.keyCommitSent) {
                    fail(SessionError.PROTOCOL_ERROR, "peer KEY_COMMIT arrived before local commitment", origin = FailureOrigin.UNAUTHENTICATED_PEER)
                    return
                }
                if (handshakeReplayGuard.isReplayedCommitment(frame.payload)) {
                    // Exact replay of a handshake verified in an earlier
                    // attempt in this process. A legitimate peer commits
                    // to fresh ephemeral material every attempt, so this
                    // is never a reconnect. Fail before any ECDH/SAS.
                    Log.w(TAG, "replayed KEY_COMMIT from an earlier session attempt")
                    fail(SessionError.AUTH_MISMATCH, "replayed handshake commitment", origin = FailureOrigin.UNAUTHENTICATED_PEER)
                    return
                }
                hs.peerKeyCommitment = frame.payload.copyOf()
                if (!hs.keyExchangeSent) sendKeyExchange()
            }
            MessageType.KEY_EXCHANGE -> {
                if (hs.peerPubBytes != null) {
                    // Duplicate reveal: ignore the content (the first
                    // verified reveal stands), but count it — an unbounded
                    // stream of duplicates must hit the auth-failure cap
                    // instead of being processed forever for free.
                    recordAuthFailure()
                    return
                }
                if (hs.peerKeyCommitment == null) {
                    fail(SessionError.PROTOCOL_ERROR, "KEY_EXCHANGE received before KEY_COMMIT", origin = FailureOrigin.UNAUTHENTICATED_PEER)
                    return
                }
                if (!hs.keyExchangeSent) {
                    fail(SessionError.PROTOCOL_ERROR, "peer reveal arrived before local reveal", origin = FailureOrigin.UNAUTHENTICATED_PEER)
                    return
                }
                try {
                    onKeyExchange(frame.payload)
                    // Record only now that commitment, identity signature
                    // and pin checks have all passed (onKeyExchange throws
                    // otherwise), so unverified material cannot poison
                    // the cross-session replay guard.
                    val verifiedCommitment = hs.peerKeyCommitment
                    val verifiedPub = hs.peerPubBytes
                    val verifiedIdentity = hs.peerIdentityId
                    val verifiedNonce = hs.peerNonce
                    if (verifiedCommitment != null && verifiedPub != null &&
                        verifiedIdentity != null && verifiedNonce != null
                    ) {
                        handshakeReplayGuard.recordVerifiedReveal(
                            verifiedCommitment, verifiedPub, verifiedIdentity, verifiedNonce,
                        )
                    }
                    deriveAndConfirm()
                    AppLog.log(TAG, "KEY_EXCHANGE commitment verified; key derivation completed")
                } catch (e: PeerIdentityMismatchException) {
                    Log.w(TAG, "KEY_EXCHANGE identity proof or TOFU pin mismatch")
                    fail(SessionError.AUTH_MISMATCH, "peer identity verification failed", origin = FailureOrigin.UNAUTHENTICATED_PEER)
                    return
                } catch (e: KeyCommitmentMismatchException) {
                    Log.w(TAG, "KEY_EXCHANGE does not match prior commitment")
                    fail(SessionError.AUTH_MISMATCH, "KEY_EXCHANGE commitment mismatch", origin = FailureOrigin.UNAUTHENTICATED_PEER)
                    return
                } catch (e: Exception) {
                    Log.w(TAG, "bad KEY_EXCHANGE or key derivation failed", e)
                    fail(
                        SessionError.PROTOCOL_ERROR,
                        "KEY_EXCHANGE processing failed (payloadBytes=${frame.payload.size}, " +
                            "cause=${e.javaClass.simpleName}: ${e.message})",
                        origin = FailureOrigin.UNAUTHENTICATED_PEER,
                    )
                    return
                }
            }
            MessageType.SAS_CONFIRM -> {
                // A peer can verify our KEY_CONFIRM and send confirmation just
                // before we process its KEY_CONFIRM. Defer until transcript
                // verification makes the SAS-phase state transition.
                val activeKeys = hs.keys
                if (activeKeys == null) {
                    // No keys yet: this cannot be the legitimate peer
                    // (it can only confirm after verifying our
                    // KEY_CONFIRM, which we send only after deriving).
                    // Count and drop it instead of failing the whole
                    // handshake on one unauthenticated frame.
                    frame.payload.fill(0)
                    recordAuthFailure()
                    return
                }
                // Keys exist, so authenticate NOW, before stashing
                // (pass-4): a forged SAS_CONFIRM must never occupy
                // the stash ahead of the legitimate one and stall
                // the session until the SAS deadline. Only frames
                // that open under the session keys are held; the
                // replay window is consumed at drain time, exactly
                // once, by handleSasPhaseFrame.
                val plaintext = try {
                    openControl(frame, activeKeys)
                } catch (e: Exception) {
                    frame.payload.fill(0)
                    recordAuthFailure()
                    AppLog.log(
                        TAG,
                        "unauthenticated early SAS_CONFIRM rejected (${e.javaClass.simpleName})",
                    )
                    return
                }
                val empty = plaintext.isEmpty()
                plaintext.fill(0)
                if (!empty) {
                    // Authenticated but malformed: same verdict as
                    // the SAS-phase handler.
                    frame.payload.fill(0)
                    fail(SessionError.PROTOCOL_ERROR, "SAS_CONFIRM payload must be empty", origin = FailureOrigin.AUTHENTICATED_PEER)
                    return
                }
                when (pendingSasConfirms.offer(frame, elapsedClock())) {
                    HandshakeConfirmStash.OfferResult.DUPLICATE -> {
                        frame.payload.fill(0)
                        recordAuthFailure()
                    }
                    HandshakeConfirmStash.OfferResult.STASHED_EVICTING_OLDEST ->
                        recordAuthFailure()
                    HandshakeConfirmStash.OfferResult.STASHED -> Unit
                }
            }
            MessageType.KEY_CONFIRM -> {
                // May arrive before we finished deriving (both sides race).
                if (hs.keys == null) {
                    // Cannot authenticate yet (no keys), so hold it
                    // in the bounded multi-stash: deriveAndConfirm()
                    // tries every held frame, forged ones fail AEAD
                    // and are discarded, the legitimate one wins.
                    // A single first-wins slot let one forged frame
                    // block the real confirm and kill the handshake
                    // at derivation (pass-4). The exact sealed size
                    // is known up front (transcript 32 + trust byte,
                    // sealed), so anything else is refused a slot.
                    if (frame.payload.size != SessionCrypto.sealedLength(KEY_CONFIRM_PLAINTEXT_BYTES)) {
                        frame.payload.fill(0)
                        recordAuthFailure()
                        return
                    }
                    when (pendingKeyConfirms.offer(frame, elapsedClock())) {
                        HandshakeConfirmStash.OfferResult.DUPLICATE -> {
                            frame.payload.fill(0)
                            recordAuthFailure()
                        }
                        HandshakeConfirmStash.OfferResult.STASHED_EVICTING_OLDEST ->
                            recordAuthFailure()
                        HandshakeConfirmStash.OfferResult.STASHED -> Unit
                    }
                } else {
                    verifyPeerKeyConfirm(frame)
                }
            }
            MessageType.DISCONNECT -> {
                // Once hs.keys exist, DISCONNECT must authenticate like every
                // other control frame. Before derivation, accept only the
                // protocol's exact plaintext shape.
                // Accepted risk (DoS only, no key compromise): a plaintext
                // DISCONNECT of the exact shape can kill a pre-handshake
                // session with a single frame. Anyone on the radio path can
                // already drop frames; this adds no new capability beyond a
                // marginally cheaper teardown signal.
                val activeKeys = hs.keys
                val payload = if (activeKeys != null) {
                    try {
                        openControl(frame, activeKeys)
                    } catch (e: Exception) {
                        recordAuthFailure()
                        AppLog.log(
                            TAG,
                            "unauthenticated handshake DISCONNECT rejected (${e.javaClass.simpleName})",
                        )
                        return
                    }
                } else {
                    if (frame.codecId != 0xFF.toByte() ||
                        frame.sessionId.any { it != 0.toByte() }
                    ) {
                        fail(SessionError.PROTOCOL_ERROR, "invalid plaintext DISCONNECT during handshake", origin = FailureOrigin.UNAUTHENTICATED_PEER)
                        return
                    }
                    frame.payload
                }
                val reason = decodeDisconnectReason(payload)
                if (activeKeys != null) payload.fill(0)
                if (reason == null) {
                    fail(
                        SessionError.PROTOCOL_ERROR,
                        "invalid DISCONNECT reason during handshake",
                        origin = if (activeKeys != null) FailureOrigin.AUTHENTICATED_PEER else FailureOrigin.UNAUTHENTICATED_PEER,
                    )
                    return
                }
                // Sealed DISCONNECT consumes replay-window state like any
                // authenticated frame; the plaintext pre-key form cannot
                // (nothing authenticates its sequence number, and letting
                // it consume window state would let an injector poison
                // the window against the legitimate peer).
                if (activeKeys != null && !replay.accept(frame.seq)) {
                    recordAuthFailure()
                    return
                }
                endSessionInternal(
                    sessionErrorForDisconnect(reason),
                    notifyPeer = false,
                    origin = if (activeKeys != null) FailureOrigin.AUTHENTICATED_PEER else FailureOrigin.UNAUTHENTICATED_PEER,
                )
            }
            else -> {
                Log.w(TAG, "unexpected ${frame.type} during handshake")
                fail(
                    SessionError.PROTOCOL_ERROR,
                    "unexpected handshake frame (type=${frame.type.toInt() and 0xFF}, " +
                        "payloadBytes=${frame.payload.size})",
                    origin = FailureOrigin.UNAUTHENTICATED_PEER,
                )
            }
        }
    }

    private fun sendKeyCommit() {
        if (hs.keyCommitSent) return
        val hello = byteArrayOf(Protocol.VERSION, hs.myCodecPref)
        val commitment = try {
            SessionCrypto.keyCommitment(
                hs.myPubBytes, hs.myNonce, hello, hs.myCommitSalt, hs.myIdentityId, hs.myIdentityPublicKey,
            )
        } finally {
            hello.fill(0)
        }
        hs.keyCommitSent = true
        if (!enqueuePlain(MessageType.KEY_COMMIT, commitment)) {
            fail(SessionError.PROTOCOL_ERROR, "could not enqueue KEY_COMMIT")
        }
    }

    private fun sendKeyExchange() {
        if (hs.keyExchangeSent) return
        if (hs.peerKeyCommitment == null) {
            fail(SessionError.PROTOCOL_ERROR, "cannot reveal before peer KEY_COMMIT")
            return
        }
        val pub = hs.myPubBytes
        val salt = hs.myCommitSalt
        if (salt.size != SessionCrypto.COMMITMENT_SALT_BYTES) {
            fail(SessionError.PROTOCOL_ERROR, "local commitment salt unavailable")
            return
        }
        if (hs.myIdentityId.size != SessionCrypto.IDENTITY_ID_BYTES || hs.myIdentityPublicKey.isEmpty()) {
            fail(SessionError.PROTOCOL_ERROR, "local identity material unavailable")
            return
        }

        val hello = byteArrayOf(Protocol.VERSION, hs.myCodecPref)
        val proofInput = try {
            SessionCrypto.identityProofInput(
                hs.myIdentityId, hs.myIdentityPublicKey, pub, hs.myNonce, hello, salt,
            )
        } finally {
            hello.fill(0)
        }
        val signature = try {
            peerIdentityStore.signIdentity(proofInput)
        } finally {
            proofInput.fill(0)
        }
        if (signature.isEmpty() || signature.size > SessionCrypto.MAX_IDENTITY_SIGNATURE_BYTES) {
            signature.fill(0)
            salt.fill(0)
            hs.myCommitSalt = ByteArray(0)
            fail(SessionError.PROTOCOL_ERROR, "local identity signature size invalid")
            return
        }

        // v5 wire layout: ephLen(2)||ephKey||nonce16||salt32||identityId16||
        // identityKeyLen(2)||identityKey||signatureLen(2)||ECDSA signature.
        val payload = ByteBuffer.allocate(
            2 + pub.size + hs.myNonce.size + salt.size +
                hs.myIdentityId.size + 2 + hs.myIdentityPublicKey.size + 2 + signature.size,
        ).order(ByteOrder.BIG_ENDIAN)
            .putShort(pub.size.toShort()).put(pub)
            .put(hs.myNonce).put(salt)
            .put(hs.myIdentityId)
            .putShort(hs.myIdentityPublicKey.size.toShort()).put(hs.myIdentityPublicKey)
            .putShort(signature.size.toShort()).put(signature)
            .array()

        hs.keyExchangeSent = true
        val enqueued = try {
            enqueuePlain(MessageType.KEY_EXCHANGE, payload)
        } finally {
            salt.fill(0)
            hs.myCommitSalt = ByteArray(0)
            signature.fill(0)
        }
        if (!enqueued) fail(SessionError.PROTOCOL_ERROR, "could not enqueue KEY_EXCHANGE")
    }

    private fun onKeyExchange(payload: ByteArray) {
        val minimum = 2 + 1 + 16 + SessionCrypto.COMMITMENT_SALT_BYTES +
            SessionCrypto.IDENTITY_ID_BYTES + 2 + 1 + 2 + 1
        require(payload.size >= minimum) { "KEY_EXCHANGE too short" }
        require(payload.size <= Protocol.MAX_PAYLOAD) { "KEY_EXCHANGE exceeds maximum payload" }

        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val pubLen = buf.short.toInt() and 0xFFFF
        require(pubLen in 1..SessionCrypto.MAX_PUBKEY_BYTES) {
            "ephemeral public key length out of bounds"
        }
        require(buf.remaining() >= pubLen + 16 + SessionCrypto.COMMITMENT_SALT_BYTES +
            SessionCrypto.IDENTITY_ID_BYTES + 2 + 1 + 2 + 1) { "KEY_EXCHANGE truncated" }

        val pub = ByteArray(pubLen).also { buf.get(it) }
        val nonce = ByteArray(16).also { buf.get(it) }
        val salt = ByteArray(SessionCrypto.COMMITMENT_SALT_BYTES).also { buf.get(it) }
        val identityId = ByteArray(SessionCrypto.IDENTITY_ID_BYTES).also { buf.get(it) }
        val identityPubLen = buf.short.toInt() and 0xFFFF
        require(identityPubLen in 1..SessionCrypto.MAX_PUBKEY_BYTES) {
            "identity public key length out of bounds"
        }
        require(buf.remaining() >= identityPubLen + 2 + 1) { "identity public key truncated" }
        val identityPublicKey = ByteArray(identityPubLen).also { buf.get(it) }
        val signatureLength = buf.short.toInt() and 0xFFFF
        require(
            signatureLength in 1..SessionCrypto.MAX_IDENTITY_SIGNATURE_BYTES &&
                buf.remaining() == signatureLength,
        ) { "identity signature length invalid" }
        val signature = ByteArray(signatureLength).also { buf.get(it) }

        var accepted = false
        var pinnedKey: ByteArray? = null
        try {
            SessionCrypto.decodePublicKey(pub)
            SessionCrypto.decodePublicKey(identityPublicKey)
            val peerPref = hs.peerCodecPref ?: error("peer HELLO codec preference absent")
            val peerHello = byteArrayOf(Protocol.VERSION, peerPref)
            val expectedCommitment = try {
                SessionCrypto.keyCommitment(
                    pub, nonce, peerHello, salt, identityId, identityPublicKey,
                )
            } finally {
                peerHello.fill(0)
            }
            try {
                val committed = hs.peerKeyCommitment ?: error("peer commitment absent")
                if (!MessageDigest.isEqual(expectedCommitment, committed)) {
                    throw KeyCommitmentMismatchException()
                }
            } finally {
                expectedCommitment.fill(0)
            }

            val helloForProof = byteArrayOf(Protocol.VERSION, peerPref)
            val proofInput = try {
                SessionCrypto.identityProofInput(
                    identityId, identityPublicKey, pub, nonce, helloForProof, salt,
                )
            } finally {
                helloForProof.fill(0)
            }
            val validSignature = try {
                SessionCrypto.verifyIdentitySignature(identityPublicKey, proofInput, signature)
            } finally {
                proofInput.fill(0)
            }
            if (!validSignature) throw PeerIdentityMismatchException()

            pinnedKey = peerIdentityStore.trustedPublicKey(identityId)
            if (pinnedKey != null && !MessageDigest.isEqual(pinnedKey, identityPublicKey)) {
                // A known identity ID can never silently rotate to a different key.
                throw PeerIdentityMismatchException()
            }

            // Reflection / self-connection guard: a peer presenting OUR
            // identity id, identity key, or ephemeral share is either a
            // reflected handshake or a loopback to ourselves. Either way
            // role assignment and TOFU semantics break down, and a
            // legitimate distinct peer can never collide (128-bit random
            // identity id, fresh ephemeral key).
            if (MessageDigest.isEqual(identityId, hs.myIdentityId) ||
                MessageDigest.isEqual(identityPublicKey, hs.myIdentityPublicKey) ||
                MessageDigest.isEqual(pub, hs.myPubBytes)
            ) {
                throw PeerIdentityMismatchException()
            }

            // Cross-session replay under a fresh commitment salt: the
            // same ephemeral share, or the same (identity, nonce) pair,
            // was already verified in an earlier attempt. Checked only
            // after commitment/signature/pin verification above, and
            // recorded by the caller only on success, so unverified
            // material can neither trigger nor poison this guard.
            if (handshakeReplayGuard.isReplayedReveal(pub, identityId, nonce)) {
                throw PeerIdentityMismatchException()
            }

            hs.peerIdentityWasTrusted = pinnedKey != null
            _peerIdentityTrusted.value = hs.peerIdentityWasTrusted
            hs.peerPubBytes = pub
            hs.peerNonce = nonce
            hs.peerIdentityId = identityId
            _peerIdentityFingerprint.value = identityId.joinToString("") { "%02x".format(it) }
            hs.peerIdentityPublicKey = identityPublicKey
            accepted = true
        } finally {
            salt.fill(0)
            signature.fill(0)
            pinnedKey?.fill(0)
            if (!accepted) {
                pub.fill(0)
                nonce.fill(0)
                identityId.fill(0)
                identityPublicKey.fill(0)
            }
        }
    }

    private fun deriveAndConfirm() {
        val peerPub = hs.peerPubBytes ?: return
        val peerNc = hs.peerNonce ?: return
        val kp = hs.myKeyPair ?: return
        val secret = SessionCrypto.agreeSharedSecret(kp, SessionCrypto.decodePublicKey(peerPub))
        SessionCrypto.destroyPrivateKey(kp.private)
        hs.myKeyPair = null // private key is no longer needed after ECDH
        try {
            val derived = SessionCrypto.deriveKeys(secret, hs.myNonce, peerNc)
            hs.keys = derived
            hs.myRole = SessionCrypto.myRole(hs.myPubBytes, peerPub)
            val transcript = hs.transcriptHash()
            if (!hs.keyConfirmSent) {
                hs.keyConfirmSent = true
                val confirmPayload = transcript + byteArrayOf(if (hs.peerIdentityWasTrusted) 1 else 0)
                val enqueued = try {
                    enqueueControl(MessageType.KEY_CONFIRM, confirmPayload)
                } finally {
                    confirmPayload.fill(0)
                    transcript.fill(0)
                }
                if (!enqueued) {
                    // Critical frame lost: fail now, not at handshake timeout.
                    fail(SessionError.PROTOCOL_ERROR, "could not enqueue KEY_CONFIRM")
                    return
                }
            } else {
                transcript.fill(0)
            }
            // Try every confirm that raced ahead of derivation, in
            // arrival order. Forged entries fail AEAD inside
            // verifyPeerKeyConfirm and are counted + discarded; the
            // legitimate one authenticates and moves the phase.
            // Stop as soon as one is accepted (or the session
            // ended): anything still held is wiped, never tried
            // against a later state.
            for (stashed in pendingKeyConfirms.drain(elapsedClock())) {
                try {
                    if (_phase.value == Phase.HANDSHAKE) {
                        verifyPeerKeyConfirm(stashed)
                    }
                } finally {
                    stashed.payload.fill(0)
                }
            }
        } finally {
            secret.fill(0)
        }
    }

    /**
     * KEY_CONFIRM frames that arrive before we derived are stashed
     * here (bounded, expiring — see [HandshakeConfirmStash]). They
     * cannot be authenticated until keys exist, so several are
     * held and each is tried at derivation; forged entries cannot
     * block the legitimate one.
     */
    private val pendingKeyConfirms = HandshakeConfirmStash()

    /**
     * SAS confirmations that race ahead of local processing of the
     * peer KEY_CONFIRM. Unlike KEY_CONFIRM these are authenticated
     * before stashing (keys already exist), so only genuine peer
     * frames are ever held.
     */
    private val pendingSasConfirms = HandshakeConfirmStash()

    private fun verifyPeerKeyConfirm(frame: Frame) {
        val k = hs.keys ?: return
        val opened = try {
            openControl(frame, k)
        } catch (e: Exception) {
            // Unauthenticated: count and drop, do NOT end the
            // session (pass-4). Anyone on the radio path can forge
            // a KEY_CONFIRM-shaped frame; making its AEAD failure
            // fatal handed them a one-frame handshake kill, and
            // made the pre-derivation stash race lethal. This now
            // matches forged SAS_CONFIRM/DISCONNECT handling. An
            // AUTHENTICATED confirm with a wrong transcript is
            // still fatal below (verifyKeyConfirm) — that is a
            // real MITM/key-mismatch signal. If the legitimate
            // peer's keys genuinely mismatch, no confirm ever
            // authenticates and the handshake deadline ends the
            // attempt instead.
            Log.w(TAG, "KEY_CONFIRM failed authentication (" + e.javaClass.simpleName + ")")
            recordAuthFailure()
            return
        }
        // Authenticate first, then consume replay-window state (same
        // order as in-session frames): a duplicate/replayed KEY_CONFIRM
        // is dropped and counted, never re-verified, and its sequence
        // stays consumed for the rest of the session.
        if (!replay.accept(frame.seq)) {
            opened.fill(0)
            recordAuthFailure()
            return
        }
        val expected = hs.transcriptHash()
        try {
            verifyKeyConfirm(opened, expected)
        } finally {
            opened.fill(0)
            expected.fill(0)
        }
    }

    private fun handleSasPhaseFrame(frame: Frame) {
        val k = hs.keys ?: return
        when (frame.type) {
            MessageType.KEY_CONFIRM -> {
                // Late/duplicate confirm: verifyPeerKeyConfirm drops it
                // via the replay window (its sequence was consumed when
                // the first confirm authenticated).
                verifyPeerKeyConfirm(frame)
            }
            MessageType.SAS_CONFIRM -> {
                val plaintext = try {
                    openControl(frame, k)
                } catch (e: Exception) {
                    recordAuthFailure()
                    AppLog.log(TAG, "unauthenticated SAS_CONFIRM rejected (" + e.javaClass.simpleName + ")")
                    return
                }
                try {
                    if (plaintext.isNotEmpty()) {
                        fail(SessionError.PROTOCOL_ERROR, "SAS_CONFIRM payload must be empty", origin = FailureOrigin.AUTHENTICATED_PEER)
                        return
                    }
                    if (!replay.accept(frame.seq)) {
                        recordAuthFailure()
                        return
                    }
                    _peerSasConfirmed.value = true
                    lastPeerSeen = elapsedClock()
                    maybeEnterSession()
                } finally {
                    plaintext.fill(0)
                }
            }
            MessageType.DISCONNECT -> {
                val plaintext = try {
                    openControl(frame, k)
                } catch (e: Exception) {
                    recordAuthFailure()
                    AppLog.log(
                        TAG,
                        "unauthenticated SAS-phase DISCONNECT rejected (" + e.javaClass.simpleName + ")",
                    )
                    return
                }
                try {
                    val reason = decodeDisconnectReason(plaintext)
                    if (reason == null) {
                        fail(SessionError.PROTOCOL_ERROR, "invalid authenticated DISCONNECT payload", origin = FailureOrigin.AUTHENTICATED_PEER)
                        return
                    }
                    if (!replay.accept(frame.seq)) {
                        recordAuthFailure()
                        return
                    }
                    endSessionInternal(sessionErrorForDisconnect(reason), notifyPeer = false, origin = FailureOrigin.AUTHENTICATED_PEER)
                } finally {
                    plaintext.fill(0)
                }
            }
            else -> fail(
                SessionError.PROTOCOL_ERROR,
                "unexpected SAS-phase frame (type=${frame.type.toInt() and 0xFF}, " +
                    "payloadBytes=${frame.payload.size})",
                origin = FailureOrigin.AUTHENTICATED_PEER,
            )
        }
    }

    private fun verifyKeyConfirmPayload(payload: ByteArray) {
        val expected = hs.transcriptHash()
        try {
            verifyKeyConfirm(payload, expected)
        } finally {
            expected.fill(0)
        }
    }

    private fun verifyKeyConfirm(payload: ByteArray, expectedTranscript: ByteArray) {
        if (payload.size != expectedTranscript.size + 1) {
            Log.w(TAG, "KEY_CONFIRM payload length invalid")
            endSessionInternal(
                SessionError.AUTH_MISMATCH, notifyPeer = true,
                disconnectReason = DisconnectReason.AUTH_MISMATCH,
                origin = FailureOrigin.AUTHENTICATED_PEER,
            )
            return
        }
        val trustByte = payload[payload.lastIndex].toInt() and 0xFF
        if (trustByte !in 0..1) {
            Log.w(TAG, "KEY_CONFIRM trust flag invalid")
            endSessionInternal(
                SessionError.AUTH_MISMATCH, notifyPeer = true,
                disconnectReason = DisconnectReason.AUTH_MISMATCH,
                origin = FailureOrigin.AUTHENTICATED_PEER,
            )
            return
        }
        val receivedTranscript = payload.copyOfRange(0, expectedTranscript.size)
        val matches = try {
            MessageDigest.isEqual(receivedTranscript, expectedTranscript)
        } finally {
            receivedTranscript.fill(0)
        }
        if (!matches) {
            Log.w(TAG, "KEY_CONFIRM transcript mismatch — possible MITM")
            endSessionInternal(
                SessionError.AUTH_MISMATCH, notifyPeer = true,
                disconnectReason = DisconnectReason.AUTH_MISMATCH,
                origin = FailureOrigin.AUTHENTICATED_PEER,
            )
            return
        }

        val reportedTrust = trustByte == 1
        val priorReport = hs.peerReportedIdentityTrusted
        if (priorReport != null && priorReport != reportedTrust) {
            Log.w(TAG, "KEY_CONFIRM peer trust flag changed during session")
            endSessionInternal(
                SessionError.AUTH_MISMATCH, notifyPeer = true,
                disconnectReason = DisconnectReason.AUTH_MISMATCH,
                origin = FailureOrigin.AUTHENTICATED_PEER,
            )
            return
        }
        hs.peerReportedIdentityTrusted = reportedTrust
        onKeyConfirmAccepted()
    }

    private fun onKeyConfirmAccepted() {
        if (_phase.value != Phase.HANDSHAKE) return
        // Authenticated from here on: no failure may auto-re-listen.
        peerKeyConfirmAccepted = true
        _phase.value = Phase.AWAITING_SAS_CONFIRM
        // Skip SAS only when both endpoints attest—inside authenticated
        // KEY_CONFIRM frames—that each has already pinned the other's identity.
        // If either pin is absent (e.g. local data loss), both show/compare SAS.
        val mutuallyTrusted = hs.peerIdentityWasTrusted && hs.peerReportedIdentityTrusted == true
        if (mutuallyTrusted) {
            _sasCode.value = null
            selfSasConfirmed = true
            if (!enqueueControl(MessageType.SAS_CONFIRM, ByteArray(0))) {
                fail(SessionError.PROTOCOL_ERROR, "could not enqueue SAS_CONFIRM")
                return
            }
            AppLog.log(TAG, "both peer identities pinned; SAS skipped")
        } else {
            // Invariant: SAS is only computed after hs.keys are established.
            _sasCode.value = SessionCrypto.shortAuthString(checkNotNull(hs.keys) { "session hs.keys established before SAS" }.sasSeed)
            AppLog.log(TAG, "first contact or asymmetric trust; awaiting SAS comparison")
        }
        startSasDeadline()
        // Replay early SAS confirmations (already authenticated
        // before stashing) in arrival order. The first genuine one
        // sets peerSasConfirmed; duplicates are dropped by the
        // replay window inside handleSasPhaseFrame. Stop once
        // confirmed or the phase moved; wipe the rest untried.
        for (pendingSas in pendingSasConfirms.drain(elapsedClock())) {
            try {
                if (_phase.value == Phase.AWAITING_SAS_CONFIRM &&
                    !_peerSasConfirmed.value
                ) {
                    handleSasPhaseFrame(pendingSas)
                }
            } finally {
                pendingSas.payload.fill(0)
            }
        }
    }

    private fun maybeEnterSession() {
        if (!selfSasConfirmed || !_peerSasConfirmed.value) return
        // Serialize the transition with onRawFrame(): the local SAS button and
        // the socket reader may run concurrently on different dispatcher threads.
        // Holding the frame lock ensures no frame can be dispatched using the old
        // AWAITING_SAS_CONFIRM phase after this transition has been committed.
        val shouldStart = synchronized(handshakeFrameLock) {
            synchronized(lifecycleLock) {
                if (_phase.value == Phase.AWAITING_SAS_CONFIRM) {
                    _phase.value = Phase.ENTERING_SESSION
                    true
                } else false
            }
        }
        if (shouldStart) {
            AppLog.log(TAG, "both SAS confirmations accepted; initializing audio devices")
            val generation = sessionGeneration
            cleanupScope.launch { enterSession(generation) }
        }
    }

    /**
     * Undoes this call's codec/playback bring-up. Called from the abort
     * paths of [enterSession] when the phase already moved: teardown ran
     * while we held [sessionEntryLock] — it never takes that lock, so it
     * could not see or clean up what we assigned afterwards.
     *
     * Takes and nulls the fields before closing so a racing teardown
     * observes null and skips them (OpusCodec.close() is idempotent-safe
     * regardless: handles are zeroed before the native destroy, which
     * null-checks). Mirrors teardown's order — stop playback first, then
     * close the codecs. Safe to call when teardown already took the fields
     * (null-safe) and when playback never started (stopPlayback is
     * idempotent).
     */
    private fun abortBringup() {
        val doomedCodec = codec
        val doomedTxCodec = txCodec
        codec = null
        txCodec = null
        try {
            audio.stopPlayback()
        } catch (e: Exception) {
            Log.w(TAG, "abortBringup: stopPlayback failed: ${e.javaClass.simpleName}")
        }
        try {
            doomedCodec?.close()
        } catch (e: Exception) {
            Log.w(TAG, "abortBringup: codec close failed: ${e.javaClass.simpleName}")
        }
        try {
            doomedTxCodec?.close()
        } catch (e: Exception) {
            Log.w(TAG, "abortBringup: txCodec close failed: ${e.javaClass.simpleName}")
        }
    }

    /** Persist TOFU only after successful audio setup and buffered-frame validation. */
    private fun pinPeerAfterSasConfirmation() {
        if (hs.peerIdentityWasTrusted) return
        val peerId = hs.peerIdentityId ?: return
        val peerKey = hs.peerIdentityPublicKey ?: return
        val stored = try {
            peerIdentityStore.pinPeer(peerId, peerKey)
        } catch (e: Exception) {
            Log.w(TAG, "could not persist peer identity pin: ${e.javaClass.simpleName}")
            false
        }
        if (stored) {
            hs.peerIdentityWasTrusted = true
            _peerIdentityTrusted.value = true
            AppLog.log(TAG, "peer identity pinned after successful session entry")
        } else {
            AppLog.log(TAG, "peer identity pin was not stored; SAS will be required next time")
        }
    }

    private fun enterSession(generation: Long) = synchronized(sessionEntryLock) {
        // maybeEnterSession() already atomically claimed ENTERING_SESSION.
        // A stale bring-up (previous attempt, overtaken by teardown/restart)
        // must not initialize audio for the newer session.
        if (generation != sessionGeneration) return@synchronized
        if (_phase.value != Phase.ENTERING_SESSION) return@synchronized
        cancelDeadlines()
        val initializedCodec = try {
            // OpusCodec initializes its native encoder/decoder in its constructor;
            // don't immediately destroy and recreate those handles with reset().
            AudioCodec.create(activeCodecId)
        } catch (e: Exception) {
            Log.e(TAG, "codec initialization failed: ${e.javaClass.simpleName}", e)
            AppLog.log(TAG, "codec initialization failed: ${e.javaClass.simpleName}")
            endSessionInternal(SessionError.PLAYBACK_UNAVAILABLE, notifyPeer = true,
                disconnectReason = DisconnectReason.PROTOCOL_ERROR)
            return@synchronized
        } catch (e: LinkageError) {
            // Covers a missing/corrupt ABI library or JNI symbol, which is an
            // Error (not Exception) and otherwise could crash the app at PTT setup.
            Log.e(TAG, "native codec unavailable: ${e.javaClass.simpleName}", e)
            AppLog.log(TAG, "native codec unavailable: ${e.javaClass.simpleName}")
            endSessionInternal(SessionError.PLAYBACK_UNAVAILABLE, notifyPeer = true,
                disconnectReason = DisconnectReason.PROTOCOL_ERROR)
            return@synchronized
        }
        codec = initializedCodec
        // Dedicated encode-side instance so TX never contends with RX on the
        // codec's internal lock. Created here so a failure still aborts the
        // session via the same error path below.
        txCodec = try {
            AudioCodec.create(activeCodecId)
        } catch (e: Exception) {
            Log.e(TAG, "tx codec initialization failed: ${e.javaClass.simpleName}", e)
            initializedCodec.close()
            codec = null
            endSessionInternal(SessionError.PLAYBACK_UNAVAILABLE, notifyPeer = true,
                disconnectReason = DisconnectReason.PROTOCOL_ERROR)
            return@synchronized
        } catch (e: LinkageError) {
            Log.e(TAG, "tx native codec unavailable: ${e.javaClass.simpleName}", e)
            initializedCodec.close()
            codec = null
            endSessionInternal(SessionError.PLAYBACK_UNAVAILABLE, notifyPeer = true,
                disconnectReason = DisconnectReason.PROTOCOL_ERROR)
            return@synchronized
        }
        jitter.reset()
        // Deliberately NO replay.reset() on session entry (pass-3
        // priority 1): the window already holds the authenticated
        // KEY_CONFIRM/SAS_CONFIRM sequence numbers, and clearing it here
        // would let those captured frames be replayed into the live
        // session. The peer's sequence space is continuous across the
        // handshake/session boundary, so one window serves both.
        lastPeerSeen = elapsedClock()
        receivedAudioSeq = 0
        resetAudioReceiveTiming()
        // HS-05: never report voice readiness if playback fails to start.
        // Roll the session back cleanly instead of a fake IN_SESSION.
        val playbackOk = try {
            // Invariant: codec is created before the session reaches voice setup.
            audio.startPlayback(checkNotNull(codec) { "codec initialized for session" }, jitter)
        } catch (e: Exception) {
            Log.w(TAG, "playback start threw", e)
            false
        }
        if (!playbackOk) {
            Log.w(TAG, "playback failed to start; ending session")
            AppLog.log(TAG, "playback failed to start")
            endSessionInternal(
                SessionError.PLAYBACK_UNAVAILABLE,
                notifyPeer = true,
                disconnectReason = DisconnectReason.PROTOCOL_ERROR,
            )
            // endSession is a no-op when the phase already moved (teardown
            // ran during bring-up); our codec/txCodec would leak. Clean up
            // our own bring-up unconditionally — abortBringup is null-safe
            // when teardown already took the fields.
            abortBringup()
            return@synchronized
        }
        // Serialize phase transition and FIFO drain with the socket reader. A
        // newly arriving frame cannot overtake the frames buffered during audio setup.
        val entered = synchronized(handshakeFrameLock) {
            val transitioned = synchronized(lifecycleLock) {
                if (generation == sessionGeneration &&
                    _phase.value == Phase.ENTERING_SESSION
                ) {
                    _phase.value = Phase.IN_SESSION
                    true
                } else false
            }
            if (transitioned) {
                drainPendingSessionFramesLocked()
                if (_phase.value == Phase.IN_SESSION) pinPeerAfterSasConfirmation()
            }
            transitioned
        }
        if (!entered) {
            // The phase moved while we held sessionEntryLock: teardown ran
            // (it never takes this lock) and could not see or clean up what
            // we brought up afterwards. Clean up our own bring-up instead of
            // assuming teardown owns it — otherwise the native codec
            // handles, the AudioTrack, and the playback worker leak, and the
            // zombie worker can poison the next session's audio.
            Log.w(TAG, "session ended during codec bring-up; aborting enterSession")
            AppLog.log(TAG, "session ended during codec bring-up; aborting enterSession")
            abortBringup()
            return@synchronized
        }
        // A buffered fatal frame may have ended the session during the drain.
        if (_phase.value != Phase.IN_SESSION) return@synchronized
        val establishedAt = elapsedClock()
        sessionEstablishedAtMs = establishedAt
        AppLog.log(TAG, "session established (codec=$activeCodecId)")
        val setupMs = attemptStartedAtMs
            ?.let { (establishedAt - it).coerceAtLeast(0L) } ?: -1L
        val connectedToSessionMs = transportConnectedAtMs
            ?.let { (establishedAt - it).coerceAtLeast(0L) } ?: -1L
        AppLog.log(
            TAG,
            "session timing: attempt=$sessionGeneration, setupMs=$setupMs, " +
                "connectedToSessionMs=$connectedToSessionMs, transport=${transportType.value}",
        )
        livenessJob = scope.launch {
            while (isActive && generation == sessionGeneration &&
                _phase.value == Phase.IN_SESSION
            ) {
                delay(1_000)
                if (generation != sessionGeneration) return@launch
                floor.checkTimeouts()
                val now = elapsedClock()
                val peerSilenceMs = now - lastPeerSeen
                if (peerSilenceMs > Protocol.PEER_TIMEOUT_MS) {
                    AppLog.log(
                        TAG,
                        "peer liveness timeout: silenceMs=$peerSilenceMs, " +
                            "thresholdMs=${Protocol.PEER_TIMEOUT_MS}",
                    )
                    endSessionInternal(SessionError.PEER_TIMEOUT, notifyPeer = false, origin = FailureOrigin.AUTHENTICATED_PEER)
                    return@launch
                }
                if (now - lastPingSent > Protocol.PING_INTERVAL_MS) {
                    lastPingSent = now
                    val ping = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
                        .putLong(clock()).array()
                    enqueueControl(MessageType.PING, ping)
                }
            }
        }
        Log.i(TAG, "session established (codec=$activeCodecId)")
    }

    private var lastPingSent: Long = 0

    // ------------------------------------------------------- session frames

    private fun handleSessionFrame(frame: Frame) {
        val k = hs.keys ?: return
        // 1. Session binding (no state mutation).
        if (!MessageDigest.isEqual(frame.sessionId, k.sessionId)) {
            recordAuthFailure()
            return
        }
        // 2. Authenticate FIRST — before replay, liveness, or floor state.
        //    A structurally valid but unauthenticated frame must not advance
        //    the anti-replay window, refresh liveness, or influence the floor.
        //    This includes frames that will be ignored (e.g. audio from a
        //    non-floor-holder): they are still authenticated.
        val plaintext: ByteArray = try {
            when (frame.type) {
                MessageType.AUDIO ->
                    SessionCrypto.open(k.audioKey, aadForReceive(frame), frame.payload)
                else -> openControl(frame, k)
            }
        } catch (e: Exception) {
            recordAuthFailure()
            return
        }
        try {
            // Validate authenticated payload shape before consuming replay-window
            // state or refreshing liveness.
            val payloadError = validateSessionPayload(frame, plaintext)
            if (payloadError != null) {
                fail(SessionError.PROTOCOL_ERROR, payloadError, origin = FailureOrigin.AUTHENTICATED_PEER)
                return
            }
            if (!replay.accept(frame.seq)) {
                recordAuthFailure()
                return
            }
            lastPeerSeen = elapsedClock()
            when (frame.type) {
                MessageType.AUDIO -> {
                    if (floor.holder != FloorController.Holder.PEER) return
                    // False at the continuous-hold cap: floor released
                    // locally, drop this and further audio until it cycles.
                    if (!floor.onPeerAudio()) return
                    recordAudioReceiveTiming()
                    // JitterBuffer owns a copy; this decrypted temporary is cleared below.
                    jitter.push(receivedAudioSeq++, plaintext)
                }
                MessageType.FLOOR_REQUEST -> {
                    val wasPending = floor.selfRequestPending
                    val granted = floor.onPeerRequest(localWinsGlare())
                    if (granted && wasPending && pttHeld) {
                        // Glare yield: we let the peer go first and take the
                        // floor when it releases, PTT still held.
                        pttRequestQueued = true
                    }
                    _floorHolder.value = floor.holder
                    val t = if (granted) MessageType.FLOOR_GRANT else MessageType.FLOOR_DENY
                    val response = if (granted) {
                        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN)
                            .putInt(FloorController.MAX_SELF_TX_MS.toInt()).array()
                    } else byteArrayOf(DenyReason.PEER_BUSY)
                    enqueueControl(t, response)
                }
                MessageType.FLOOR_GRANT -> {
                    val lease = ByteBuffer.wrap(plaintext).order(ByteOrder.BIG_ENDIAN).int.toLong()
                    val accepted = floor.onGrant(lease)
                    if (!accepted && floor.holder == FloorController.Holder.NONE) {
                        // Late grant after PTT release: hand the floor back
                        // immediately instead of leaving the peer locked for
                        // its whole lease. (Duplicate grant while we hold
                        // the floor is ignored — holder is SELF, not NONE.)
                        enqueueControl(MessageType.FLOOR_RELEASE, ByteArray(0))
                    }
                }
                MessageType.FLOOR_RELEASE -> {
                    floor.onPeerRelease()
                    _floorHolder.value = floor.holder
                }
                MessageType.FLOOR_DENY -> floor.onDeny(plaintext[0])
                MessageType.PING -> enqueueControl(MessageType.PONG, plaintext)
                MessageType.PONG -> Unit
                MessageType.SAS_CONFIRM -> _peerSasConfirmed.value = true
                // Offline text messaging: hand the authenticated plaintext to
                // the registered MessagingEngine. A copy is passed because the
                // buffer is wiped in the finally block below.
                MessageType.MSG, MessageType.MSG_ACK, MessageType.MSG_READ,
                MessageType.TYPING, MessageType.CHUNK, MessageType.MSG_HELLO,
                MessageType.PROFILE, MessageType.PROFILE_PHOTO, MessageType.REACTION,
                MessageType.ATTACHMENT_START, MessageType.ATTACHMENT_CHUNK,
                MessageType.ATTACHMENT_END, MessageType.FILE_TRANSFER_ENDPOINT ->
                    messagingListener?.onMessagingFrame(frame.type, plaintext.copyOf())
                MessageType.DISCONNECT -> {
                    endSessionInternal(sessionErrorForDisconnect(plaintext[0]), notifyPeer = false, origin = FailureOrigin.AUTHENTICATED_PEER)
                }
                MessageType.ERROR -> Log.w(TAG, "peer error frame")
                MessageType.KEY_CONFIRM -> verifyKeyConfirmPayload(plaintext)
                else -> Log.w(TAG, "unexpected " + frame.type + " in session")
            }
        } finally {
            plaintext.fill(0)
        }
    }

    private fun decodeDisconnectReason(payload: ByteArray): Byte? {
        if (payload.size != 1) return null
        val reason = payload[0]
        return if (
            reason == DisconnectReason.USER_HANGUP ||
            reason == DisconnectReason.AUTH_MISMATCH ||
            reason == DisconnectReason.PROTOCOL_ERROR ||
            reason == DisconnectReason.TRANSPORT_LOST ||
            reason == DisconnectReason.PEER_TIMEOUT
        ) reason else null
    }

    private fun sessionErrorForDisconnect(reason: Byte): SessionError? = when (reason) {
        DisconnectReason.USER_HANGUP -> null
        DisconnectReason.AUTH_MISMATCH -> SessionError.AUTH_MISMATCH
        DisconnectReason.PROTOCOL_ERROR -> SessionError.PROTOCOL_ERROR
        DisconnectReason.TRANSPORT_LOST -> SessionError.TRANSPORT_LOST
        DisconnectReason.PEER_TIMEOUT -> SessionError.PEER_TIMEOUT
        else -> SessionError.PEER_REJECTED
    }

    /** Returns a protocol error for an authenticated but malformed session payload. */
    private fun validateSessionPayload(frame: Frame, plaintext: ByteArray): String? {
        if (frame.type != MessageType.AUDIO && frame.codecId != 0xFF.toByte()) {
            return "non-audio frame used a codec id"
        }
        return when (frame.type) {
            MessageType.AUDIO -> when {
                frame.codecId != activeCodecId -> "audio codec does not match negotiated codec"
                plaintext.isEmpty() -> "empty audio payload"
                activeCodecId == CodecId.PCM16 && plaintext.size != AudioCodec.FRAME_BYTES_PCM ->
                    "invalid PCM frame length"
                activeCodecId == CodecId.OPUS && plaintext.size > OpusCodec.MAX_PACKET_BYTES ->
                    "Opus packet exceeds the local encoder's maximum"
                else -> null
            }
            MessageType.FLOOR_REQUEST, MessageType.FLOOR_RELEASE ->
                if (plaintext.isEmpty()) null else "unexpected floor-control payload"
            MessageType.FLOOR_GRANT -> {
                if (plaintext.size != 4) {
                    "invalid FLOOR_GRANT length"
                } else {
                    val lease = ByteBuffer.wrap(plaintext).order(ByteOrder.BIG_ENDIAN).int.toLong()
                    if (lease in 1L..FloorController.MAX_SELF_TX_MS) null
                    else "invalid FLOOR_GRANT lease"
                }
            }
            MessageType.FLOOR_DENY -> {
                if (plaintext.size != 1) {
                    "invalid FLOOR_DENY length"
                } else if (plaintext[0] in setOf(
                        DenyReason.PEER_BUSY,
                        DenyReason.NOT_AUTHENTICATED,
                        DenyReason.SESSION_ENDED,
                    )
                ) null else "unknown FLOOR_DENY reason"
            }
            MessageType.PING, MessageType.PONG ->
                if (plaintext.size == 8) null else "invalid liveness payload length"
            MessageType.SAS_CONFIRM ->
                if (plaintext.isEmpty()) null else "invalid SAS_CONFIRM payload"
            // Offline messaging frames: bounds-checked here; deeper codec
            // validation happens in MessagingEngine after authentication.
            MessageType.MSG ->
                if (plaintext.size in (Protocol.MSG_HEADER_BYTES + 1)..Protocol.MSG_CHUNK_PLAINTEXT) null
                else "invalid MSG payload length"
            MessageType.CHUNK ->
                // Total plaintext (header + bytes) is capped at
                // MSG_CHUNK_PLAINTEXT, matching MessagingCodec.chunk() /
                // decodeChunk() geometry exactly.
                if (plaintext.size in
                    (Protocol.MSG_CHUNK_HEADER_BYTES + 1)..Protocol.MSG_CHUNK_PLAINTEXT
                ) null else "invalid CHUNK payload length"
            MessageType.REACTION ->
                if (plaintext.size in Protocol.REACTION_MIN_PAYLOAD_BYTES..Protocol.REACTION_MAX_PAYLOAD_BYTES) null
                else "invalid REACTION payload length"
            MessageType.MSG_ACK, MessageType.MSG_READ ->
                if (plaintext.size == 16) null else "invalid messaging id payload length"
            MessageType.TYPING ->
                if (plaintext.size == 1) null else "invalid TYPING payload length"
            MessageType.MSG_HELLO ->
                if (plaintext.size == 8) null else "invalid MSG_HELLO payload length"
            // Profile exchange: nameLen(1) + name(0..64) + photoHash(32).
            MessageType.PROFILE ->
                if (plaintext.size in Protocol.PROFILE_MIN_BYTES..Protocol.PROFILE_MAX_BYTES) null
                else "invalid PROFILE payload length"
            // Profile photo chunks: photoId(16) + index(4) + total(4) + bytes.
            MessageType.PROFILE_PHOTO ->
                // Same total-plaintext cap as MessagingCodec.chunkPhoto().
                if (plaintext.size in
                    (Protocol.PROFILE_PHOTO_HEADER_BYTES + 1)..Protocol.MSG_CHUNK_PLAINTEXT
                ) null else "invalid PROFILE_PHOTO payload length"
            // Attachment frames are authenticated before this validation but
            // must pass basic geometry checks before replay/liveness state moves.
            // Full field, digest, filename and sequence validation stays in MessagingCodec.
            MessageType.ATTACHMENT_START ->
                if (plaintext.size in
                    (Protocol.ATTACHMENT_START_FIXED_BYTES + 4)..
                    (Protocol.ATTACHMENT_START_FIXED_BYTES +
                        Protocol.ATTACHMENT_MAX_NAME_BYTES + Protocol.ATTACHMENT_MAX_MIME_BYTES)
                ) null else "invalid ATTACHMENT_START payload length"
            MessageType.ATTACHMENT_CHUNK ->
                if (plaintext.size in
                    (Protocol.ATTACHMENT_CHUNK_HEADER_BYTES + 1)..Protocol.MSG_CHUNK_PLAINTEXT
                ) null else "invalid ATTACHMENT_CHUNK payload length"
            MessageType.ATTACHMENT_END ->
                if (plaintext.size == Protocol.ATTACHMENT_END_BYTES) null
                else "invalid ATTACHMENT_END payload length"
            MessageType.FILE_TRANSFER_ENDPOINT ->
                if (plaintext.size in 10..2057) null
                else "invalid FILE_TRANSFER_ENDPOINT payload length"
            MessageType.KEY_CONFIRM ->
                if (plaintext.size == 33) null else "invalid KEY_CONFIRM payload length"
            MessageType.DISCONNECT -> {
                if (plaintext.size != 1) {
                    "invalid DISCONNECT length"
                } else if (plaintext[0] in setOf(
                        DisconnectReason.USER_HANGUP,
                        DisconnectReason.AUTH_MISMATCH,
                        DisconnectReason.PROTOCOL_ERROR,
                        DisconnectReason.TRANSPORT_LOST,
                        DisconnectReason.PEER_TIMEOUT,
                    )
                ) null else "unknown DISCONNECT reason"
            }
            // ERROR is reserved by v1 and intentionally carries an opaque payload.
            else -> null
        }
    }

    // ------------------------------------------------------- floor events

    override fun onFloorEvent(event: FloorController.Event) {
        when (event) {
            is FloorController.Event.GrantedToSelf -> {
                _floorHolder.value = FloorController.Holder.SELF
                pttRequestQueued = false
                floorRetryAttempt = 0
                floorRetryJob?.cancel(); floorRetryJob = null
                if (_error.value == SessionError.PEER_BUSY) _error.value = null
                startTransmit()
            }
            FloorController.Event.SelfReleased -> {
                _floorHolder.value = FloorController.Holder.NONE
                val wasTx = _isTransmitting.value
                stopTransmit()
                if (wasTx && _phase.value == Phase.IN_SESSION) {
                    enqueueControl(MessageType.FLOOR_RELEASE, ByteArray(0))
                }
            }
            is FloorController.Event.Denied -> {
                _error.value = SessionError.PEER_BUSY
                // Still holding PTT (e.g. glare): retry with backoff rather
                // than leaving the user talking to nobody until re-press.
                if (event.reason == DenyReason.PEER_BUSY) scheduleFloorRetry()
            }
            FloorController.Event.PeerTookFloor -> {
                _floorHolder.value = FloorController.Holder.PEER
            }
            FloorController.Event.PeerReleasedFloor -> {
                _floorHolder.value = FloorController.Holder.NONE
                if (pttHeld && pttRequestQueued &&
                    _phase.value == Phase.IN_SESSION &&
                    !_isTransmitting.value && !floor.selfRequestPending
                ) {
                    pttRequestQueued = false
                    floorRetryJob?.cancel(); floorRetryJob = null
                    if (floor.requestFloor()) {
                        enqueueControl(MessageType.FLOOR_REQUEST, ByteArray(0))
                    } else {
                        pttRequestQueued = true
                    }
                }
            }
        }
    }

    // ------------------------------------------------------- audio paths

    private fun startTransmit() {
        // Encode-side instance: never share the RX codec across threads.
        val c = txCodec ?: return
        _isTransmitting.value = true
        // AudioRecord creation blocks on the HAL; run it on the audio
        // executor, never on the UI thread. The single thread keeps this
        // serialized with stopTransmit's stopCapture below.
        runOnAudioExecutor {
            if (!_isTransmitting.value) return@runOnAudioExecutor // released while queued
            // HS-02: the capture callback only ENQUEUES; the single outbound
            // sender allocates sequences and writes. No per-frame coroutines.
            val ok = try {
                audio.startCapture(c) { encoded, level ->
                    val now = elapsedClock()
                    if (now - lastLevelPush > 120) {
                        lastLevelPush = now
                        _voiceLevel.value = level
                    }
                    if (_phase.value == Phase.IN_SESSION && _isTransmitting.value) {
                        enqueueAudio(c.codecId, encoded)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "startTransmit: startCapture failed: ${e.javaClass.simpleName}")
                false
            }
            if (!ok) {
                // releaseSelf() fires SelfReleased while _isTransmitting is still
                // true so FLOOR_RELEASE is sent to the peer and UI resets cleanly.
                floor.releaseSelf()
                _isTransmitting.value = false
                _voiceLevel.value = 0f
                _error.value = SessionError.MIC_UNAVAILABLE
            }
        }
    }

    private fun stopTransmit() {
        if (_isTransmitting.value) {
            _isTransmitting.value = false
            _voiceLevel.value = 0f
        }
        // Off the UI thread: AudioRecord teardown can block on the HAL.
        runOnAudioExecutor {
            try {
                audio.stopCapture()
            } catch (e: Exception) { Log.w(TAG, "stopTransmit: stopCapture failed: ${e.javaClass.simpleName}") }
        }
    }

    // ------------------------------------------------------- frame builders
    //
    // Called only from the single outbound sender coroutine, so allocation is deterministic.
    // Do not wrap uint32 sequence numbers within one session: replay-window serial arithmetic
    // and a random AEAD nonce do not make rollover safe at the protocol layer.
    // End before the guarded limit and establish a fresh authenticated session.
    private fun nextSeq(): Long = sendSequence.next()

    private fun buildPlainFrame(type: Byte, payload: ByteArray): ByteArray {
        return Frame(
            type = type,
            sessionId = ByteArray(8),
            seq = nextSeq(),
            timestamp = clock(),
            codecId = 0xFF.toByte(),
            payload = payload,
        ).encode()
    }

    private fun buildSealedFrame(msg: OutboundMsg.Sealed): ByteArray {
        // The AAD covers the frame header, which embeds the payload length —
        // so the header must be built with the FINAL sealed length, not zero.
        val sealedLen = SessionCrypto.sealedLength(msg.plaintext.size)
        val frame = Frame(
            type = msg.type,
            sessionId = msg.sessionId,
            seq = nextSeq(),
            timestamp = clock(),
            codecId = msg.codecId,
            payload = ByteArray(sealedLen), // placeholder; swapped for sealed bytes below
        )
        val aad = frame.headerBytes() + msg.role
        val sealed = SessionCrypto.seal(msg.key, aad, msg.plaintext)
        check(sealed.size == sealedLen) { "sealed length mismatch" }
        return frame.copy(payload = sealed).encode()
    }

    private fun aadForReceive(frame: Frame): ByteArray =
        frame.headerBytes() + (1 - hs.myRole).toByte()

    private fun openControl(frame: Frame, k: SessionKeys): ByteArray =
        SessionCrypto.open(k.controlKey, aadForReceive(frame), frame.payload)

    private fun transportErrorToSession(e: TransportError?): SessionError = when (e) {
        is TransportError.PermissionDenied -> SessionError.TRANSPORT_LOST
        else -> SessionError.TRANSPORT_LOST
    }

    /**
     * Fails the session without notifying the peer. This is deliberate:
     * - Auth failures (bad MAC, replay, identity mismatch) must not signal
     *   an attacker that we are still listening.
     * - Transport failures mean the peer likely already knows (the link is
     *   down); a DISCONNECT would not be deliverable anyway.
     * Use [endSession] with notifyPeer=true for user-initiated hangups where
     * the peer should be told.
     */
    /**
     * Counts one inbound authentication failure (bad AEAD tag, wrong
     * session id, replayed sequence, malformed in-session envelope,
     * duplicate handshake frame) and tears the attempt down when the
     * per-attempt cap in [AuthFailureLimiter] is crossed, so a fake-frame
     * flood cannot burn CPU indefinitely. The limiter resets on the next
     * handshake attempt: this is a flood bound, not a peer ban, and a
     * legitimate reconnect is never locked out by it.
     */
    private fun recordAuthFailure() {
        _authFailures.value += 1
        if (authFailureLimiter.recordFailure(elapsedClock())) {
            AppLog.log(
                TAG,
                "auth failure cap exceeded " +
                    "(${AuthFailureLimiter.MAX_FAILURES} in ${AuthFailureLimiter.WINDOW_MS} ms); " +
                    "ending session attempt",
            )
            fail(SessionError.PROTOCOL_ERROR, "auth failure cap exceeded", origin = FailureOrigin.UNAUTHENTICATED_PEER)
        }
    }

    /**
     * Fail the attempt without notifying the peer. [origin] defaults to
     * [FailureOrigin.LOCAL] (terminal); peer/transport call sites classify
     * explicitly so a recoverable incoming failure re-listens instead of
     * burning the listen intent.
     */
    private fun fail(
        error: SessionError,
        detail: String? = null,
        origin: FailureOrigin = FailureOrigin.LOCAL,
    ) {
        // Mark ENDED synchronously before scheduling cleanup. A burst of bad
        // frames must not queue multiple teardowns that could affect a new session.
        val (claimed, plan) = claimEndedAndRecovery(origin)
        if (!claimed) return
        onAttemptEnded(origin, plan)
        if (detail.isNullOrBlank()) {
            AppLog.log(
                TAG,
                "session failed: attempt=$sessionGeneration, error=$error, " +
                    "origin=$origin, relisten=${plan != null}",
            )
        } else {
            AppLog.log(
                TAG,
                "session failed: attempt=$sessionGeneration, error=$error ($detail), " +
                    "origin=$origin, relisten=${plan != null}",
            )
        }
        val generation = sessionGeneration
        scope.launch { teardown(error, generation, plan) }
    }

    // ------------------------------------------------------- pipeline events

    override fun onAudioFocusLost() {
        // A phone call (or similar) stole focus: stop transmitting now.
        if (_isTransmitting.value) {
            setPttPressed(false)
        }
    }

    override fun onCaptureError(message: String) {
        Log.w(TAG, "capture error: $message")
        AppLog.log(TAG, "capture error: $message")
        if (_isTransmitting.value) {
            setPttPressed(false)
            _error.value = SessionError.MIC_UNAVAILABLE
        }
    }

    override fun onPlaybackError(message: String) {
        Log.w(TAG, "playback error: $message")
        AppLog.log(TAG, "playback error: $message")
        if (_phase.value == Phase.IN_SESSION || _phase.value == Phase.ENTERING_SESSION) {
            endSessionInternal(SessionError.PLAYBACK_UNAVAILABLE, notifyPeer = false)
        }
    }

    companion object {
        // Bound stale voice waiting behind a blocked/slow socket to about 60 ms.
        // Fresh frames replace old ones during congestion instead of building latency.
        private const val MAX_QUEUED_AUDIO_FRAMES = 3
        /** Discard dequeued speech already stale before encryption/serialization. */
        private const val MAX_OUTBOUND_AUDIO_AGE_MS = 120L
        private const val MAX_BLUETOOTH_AUDIO_BATCH_FRAMES = 3
        private const val MAX_PENDING_OUTBOUND_MESSAGES = 64
        /** Session frames held while AudioTrack is initialized. */
        private const val MAX_PENDING_SESSION_FRAMES = 64
        private const val MAX_PENDING_SESSION_FRAME_BYTES = 256 * 1024
        private const val AUDIO_DROP_LOG_INTERVAL = 50L
        private const val AUDIO_TIMING_LOG_INTERVAL = 50
        private const val AUDIO_RECEIVE_TIMING_LOG_INTERVAL = 50
        /** Intervals beyond this are reported separately from continuous speech cadence. */
        private const val AUDIO_BURST_GAP_THRESHOLD_MS = 250L
        /** Bounded join for the sender coroutine before key wipe (see stopSenderAndJoin). */
        private const val SENDER_JOIN_TIMEOUT_MS = 1000L
        /** KEY_CONFIRM plaintext: 32-byte transcript hash + 1 trust byte. */
        private const val KEY_CONFIRM_PLAINTEXT_BYTES = 33
        /** Bounded re-listen: at most this many recoveries per window. */
        private const val MAX_RELISTEN_RECOVERIES = 8
        private const val RELISTEN_WINDOW_MS = 15L * 60L * 1000L
        /** Backoff 0.5/1/2/4/8s, capped at the last step. */
        private const val RELISTEN_BASE_BACKOFF_MS = 500L
        private const val RELISTEN_MAX_BACKOFF_MS = 8_000L
        /** Cancel-during-backoff poll slice. */
        private const val RELISTEN_CANCEL_POLL_MS = 50L
        private const val TAG = "HamSedaSession"
    }
}
