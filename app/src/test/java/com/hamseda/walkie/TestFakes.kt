package com.hamseda.walkie

import com.hamseda.walkie.audio.AudioCodec
import com.hamseda.walkie.audio.AudioPipeline
import com.hamseda.walkie.audio.JitterBuffer
import com.hamseda.walkie.proto.Frame
import com.hamseda.walkie.transport.Availability
import com.hamseda.walkie.transport.PeerDevice
import com.hamseda.walkie.transport.Transport
import com.hamseda.walkie.transport.TransportError
import com.hamseda.walkie.transport.TransportState
import com.hamseda.walkie.transport.TransportType
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicInteger

/**
 * In-memory loopback transport pair for session tests: frames sent on one
 * side are delivered to the other's [incomingFrames]. Optionally wraps
 * sent bytes with [intercept] (e.g. to simulate a MITM tampering).
 */
class LoopbackTransport(
    override val type: TransportType = TransportType.WIFI_DIRECT,
    private val intercept: ((ByteArray) -> ByteArray)? = null,
    /**
     * Incoming frame buffer. Production transports are unbuffered
     * (rendezvous) so a slow reader backpressures the sender instead of
     * queueing stale voice; pass 0 here to exercise that contract in tests.
     */
    bufferCapacity: Int = 256,
) : Transport {
    var linked: LoopbackTransport? = null

    private val _state = MutableStateFlow(TransportState.IDLE)
    override val state: StateFlow<TransportState> = _state.asStateFlow()
    private val _error = MutableStateFlow<TransportError?>(null)
    override val error: StateFlow<TransportError?> = _error.asStateFlow()
    private val _peers = MutableStateFlow<List<PeerDevice>>(emptyList())
    override val peers: StateFlow<List<PeerDevice>> = _peers.asStateFlow()
    override val discoverable: StateFlow<Boolean> =
        MutableStateFlow(true).asStateFlow()
    private val _incoming = MutableSharedFlow<ByteArray>(extraBufferCapacity = bufferCapacity)
    override val incomingFrames: SharedFlow<ByteArray> = _incoming.asSharedFlow()

    /** Scriptable counters for re-listen tests. */
    val listenCount = AtomicInteger(0)
    val resetForRelistenCount = AtomicInteger(0)
    val noteUnauthenticatedCount = AtomicInteger(0)

    /** Test hook: emulate a socket reader delivering HELLO before CONNECTED is observed. */
    @Volatile var deferConnectedStateUntilFirstInbound = false
    @Volatile private var awaitingDelayedConnected = false

    fun setState(s: TransportState) {
        _state.value = s
    }

    fun setError(e: TransportError?) {
        _error.value = e
    }

    override fun clearError() {
        _error.value = null
    }

    override fun availability() = Availability(true, true)
    override suspend fun startDiscovery() {}
    override suspend fun stopDiscovery() {}

    override suspend fun connect(peer: PeerDevice) {
        setState(TransportState.CONNECTING)
        // A real transport can have an established data path while its
        // CONNECTED state update is still pending on another dispatcher.
        val remote = linked
        if (remote?.deferConnectedStateUntilFirstInbound == true) {
            remote.awaitingDelayedConnected = true
            remote.setState(TransportState.AUTHENTICATING)
        } else {
            remote?.setState(TransportState.CONNECTED)
        }
        setState(TransportState.CONNECTED)
    }

    override suspend fun listen() {
        listenCount.incrementAndGet()
    }

    override suspend fun resetForRelisten() {
        resetForRelistenCount.incrementAndGet()
        disconnect()
    }

    override fun noteUnauthenticatedPeerFailure() {
        noteUnauthenticatedCount.incrementAndGet()
    }

    override suspend fun sendFrame(frameBytes: ByteArray) {
        val out = intercept?.invoke(frameBytes) ?: frameBytes
        // Real transports consume/copy frame bytes before returning. The fake
        // uses SharedFlow, which retains references, so make that ownership
        // explicit before SessionManager zeroes its transient wire buffer.
        val remote = linked ?: return
        remote._incoming.emit(out.copyOf())
        if (remote.awaitingDelayedConnected) {
            remote.awaitingDelayedConnected = false
            remote.setState(TransportState.CONNECTED)
        }
    }

    override suspend fun disconnect() {
        setState(TransportState.IDLE)
        linked?.setState(TransportState.IDLE)
    }

    override fun close() {}

    /** Test-only: injects raw bytes as if received from the peer (suspends until buffered). */
    fun injectBlocking(bytes: ByteArray) {
        kotlinx.coroutines.runBlocking { _incoming.emit(bytes) }
    }

    /** Test-only: injects raw bytes as if received from the peer. */
    fun inject(bytes: ByteArray): Boolean = _incoming.tryEmit(bytes)

    companion object {
        fun pair(
            interceptA: ((ByteArray) -> ByteArray)? = null,
            interceptB: ((ByteArray) -> ByteArray)? = null,
            bufferCapacity: Int = 256,
        ): Pair<LoopbackTransport, LoopbackTransport> {
            val a = LoopbackTransport(intercept = interceptA, bufferCapacity = bufferCapacity)
            val b = LoopbackTransport(intercept = interceptB, bufferCapacity = bufferCapacity)
            a.linked = b
            b.linked = a
            return a to b
        }
    }
}

/** Fake voice pipeline: records calls, lets tests drive capture frames. */
class FakeAudioPipeline : AudioPipeline {
    override var pipelineListener: AudioPipeline.PipelineListener? = null

    var captureCodec: AudioCodec? = null
    var onFrame: ((ByteArray, Float) -> Unit)? = null
    var playbackCodec: AudioCodec? = null
    var playbackBuffer: JitterBuffer? = null
    val playbackStartCalls = AtomicInteger(0)
    var speakerphoneOn: Boolean = true
        private set
    /** When true, startPlayback returns false (HS-05 test hook). */
    var failPlayback: Boolean = false
    var failCapture: Boolean = false
    /** Test hook for simulating a slow AudioTrack/HAL bring-up. */
    @Volatile var beforePlaybackStart: (() -> Unit)? = null

    override fun startCapture(
        codec: AudioCodec,
        onFrame: (encoded: ByteArray, level: Float) -> Unit,
    ): Boolean {
        if (failCapture) return false
        captureCodec = codec
        this.onFrame = onFrame
        return true
    }

    override fun stopCapture() {
        captureCodec = null
        onFrame = null
    }

    override fun startPlayback(codec: AudioCodec, buffer: JitterBuffer): Boolean {
        playbackStartCalls.incrementAndGet()
        beforePlaybackStart?.invoke()
        if (failPlayback) return false
        playbackCodec = codec
        playbackBuffer = buffer
        return true
    }

    override fun stopPlayback() {
        playbackCodec = null
        playbackBuffer = null
    }

    override fun setSpeakerphone(on: Boolean) {
        speakerphoneOn = on
    }

    override val isCapturing: Boolean get() = onFrame != null
}

/** Decodes a raw frame for test interception (uses wall clock). */
fun decodeType(bytes: ByteArray): Byte = Frame.decode(bytes).type
