package com.hamseda.walkie.audio

import android.os.Build
import com.hamseda.walkie.proto.CodecId
import java.io.Closeable

/**
 * Real-time speech codec backed by the official native libopus 1.6.1 build.
 *
 * Default profile: 48 kHz mono PCM16, 20 ms frames, VOIP application, 32 kbps,
 * voice signal hint, full-band maximum bandwidth, constrained VBR, DTX,
 * and in-band FEC with a 15% initial expected-loss hint. During a live session,
 * AdaptiveAudioController may retune the bitrate and loss hint in place using
 * measured queue pressure, receive cadence, RTT and playback health. DTX reduces
 * payload bitrate during silence; FEC is only consumed for a single missing
 * frame when the following packet actually contains LBRR redundancy.
 * Android 8/9 use complexity 4 to leave more CPU headroom on older
 * hardware; API 29+ use complexity 8 for higher encoder analysis quality.
 * The upstream source archive is hash-pinned in CMake;
 * the codec is packaged in the APK and does not download anything at runtime.
 *
 * JVM tests can construct this class for protocol wiring, but real encode /
 * decode operations require Android's packaged native library and are covered
 * by OpusCodecInstrumentedTest.
 */
class OpusCodec(
    private val bitrateBps: Int = DEFAULT_BITRATE_BPS,
) : AudioCodec, Closeable {
    override val codecId: Byte = CodecId.OPUS
    override val sampleRate: Int = AudioCodec.SAMPLE_RATE
    override val channels: Int = AudioCodec.CHANNELS
    override val frameSamples: Int = AudioCodec.FRAME_SAMPLES

    private val native = NativeOpusCodec()
    private var encoderHandle: Long = 0L
    private var decoderHandle: Long = 0L
    private val encodeBuf = ByteArray(MAX_PACKET_BYTES)
    private val lock = Any()
    private val selectedEncoderComplexity = recommendedEncoderComplexity(Build.VERSION.SDK_INT)
    @Volatile var currentBitrateBps: Int = bitrateBps
        private set
    @Volatile var currentPacketLossPercent: Int = ConnectionQuality.DEFAULT_PACKET_LOSS_PERCENT
        private set

    /** Actual encoder complexity selected for this Android API level (4 on API 26–28, 8 otherwise). */
    val encoderComplexityInUse: Int get() = selectedEncoderComplexity

    /** Reports the actual version string returned by the linked native library. */
    val implementationVersion: String
        get() = native.version()

    init {
        reset()
    }

    override fun encode(pcm: ShortArray): ByteArray {
        require(pcm.size >= frameSamples) {
            "need $frameSamples samples, got ${pcm.size}"
        }
        synchronized(lock) {
            val enc = encoderHandle
            check(enc != 0L) {
                "Native libopus is unavailable in this runtime; run codec I/O tests on Android."
            }
            val n = native.encode(enc, pcm, frameSamples, encodeBuf)
            try {
                require(n in 1..encodeBuf.size) { "opus encode failed (native result=$n)" }
                // Allocation is intentional: ownership of the returned array
                // transfers to the caller (capture worker -> outbound queue),
                // so the scratch buffer cannot be reused here.
                return encodeBuf.copyOf(n)
            } finally {
                // The scratch array otherwise retains the last compressed voice frame.
                encodeBuf.fill(0)
            }
        }
    }

    /**
     * Retunes only the active transmit encoder. libopus applies these CTLs
     * between frames; encoder state and the peer's decoder remain intact.
     * Returns false when native audio is unavailable (e.g. host JVM tests).
     */
    fun updateNetworkProfile(bitrateBps: Int, expectedPacketLossPercent: Int): Boolean {
        require(bitrateBps in MIN_ADAPTIVE_BITRATE_BPS..MAX_ADAPTIVE_BITRATE_BPS) {
            "adaptive Opus bitrate out of range"
        }
        require(expectedPacketLossPercent in 0..100) {
            "expected packet loss must be 0..100"
        }
        synchronized(lock) {
            val encoder = encoderHandle
            if (encoder == 0L) return false
            if (this.currentBitrateBps == bitrateBps &&
                this.currentPacketLossPercent == expectedPacketLossPercent
            ) return true
            val applied = native.updateEncoderNetworkProfile(
                encoder,
                bitrateBps,
                expectedPacketLossPercent,
            )
            if (applied) {
                this.currentBitrateBps = bitrateBps
                this.currentPacketLossPercent = expectedPacketLossPercent
            }
            return applied
        }
    }

    override fun decode(data: ByteArray): ShortArray {
        require(data.isNotEmpty()) { "empty opus packet" }
        require(data.size <= MAX_PACKET_BYTES) {
            "Opus packet exceeds maximum size $MAX_PACKET_BYTES"
        }
        synchronized(lock) {
            val dec = decoderHandle
            check(dec != 0L) {
                "Native libopus is unavailable in this runtime; run codec I/O tests on Android."
            }
            val out = ShortArray(frameSamples)
            val decodedSamples = native.decode(dec, data, out, frameSamples, decodeFec = false)
            require(decodedSamples >= 0) {
                "opus decode failed (native result=$decodedSamples)"
            }
            require(decodedSamples == frameSamples) {
                "expected $frameSamples decoded samples, got $decodedSamples"
            }
            return out
        }
    }

    /**
     * Recover the preceding frame only when the packet explicitly advertises
     * Opus LBRR. A normal decode of this same packet must follow this call for
     * decoder state to advance through the current frame.
     */
    override fun decodePreviousFrameFec(data: ByteArray): ShortArray? {
        require(data.isNotEmpty()) { "empty Opus packet" }
        require(data.size <= MAX_PACKET_BYTES) {
            "Opus packet exceeds maximum size $MAX_PACKET_BYTES"
        }
        synchronized(lock) {
            val dec = decoderHandle
            check(dec != 0L) {
                "Native libopus is unavailable in this runtime; run codec I/O tests on Android."
            }
            if (!native.hasInbandFec(data)) return null
            val out = ShortArray(frameSamples)
            val decodedSamples = native.decode(dec, data, out, frameSamples, decodeFec = true)
            if (decodedSamples != frameSamples) {
                out.fill(0)
                if (decodedSamples < 0) {
                    throw IllegalArgumentException("Opus FEC decode failed (native result=$decodedSamples)")
                }
                return null
            }
            return out
        }
    }

    override fun reset() {
        synchronized(lock) {
            encodeBuf.fill(0)
            releaseHandlesLocked()

            // Plain JVM tests have no Android ABI-specific .so. They can wire
            // the AudioCodec factory without exercising native audio processing.
            if (!native.isAvailable) return

            val newEncoder = native.createEncoder(
                sampleRate = sampleRate,
                channels = channels,
                bitrateBps = bitrateBps,
                complexity = selectedEncoderComplexity,
            )
            check(newEncoder != 0L) { "libopus could not create an encoder" }

            var newDecoder = 0L
            try {
                newDecoder = native.createDecoder(sampleRate, channels)
                check(newDecoder != 0L) { "libopus could not create a decoder" }
                encoderHandle = newEncoder
                decoderHandle = newDecoder
                currentBitrateBps = bitrateBps
                currentPacketLossPercent = ConnectionQuality.DEFAULT_PACKET_LOSS_PERCENT
            } catch (error: Throwable) {
                native.destroyDecoder(newDecoder)
                native.destroyEncoder(newEncoder)
                throw error
            }
        }
    }

    private fun releaseHandlesLocked() {
        val oldEncoder = encoderHandle
        val oldDecoder = decoderHandle
        encoderHandle = 0L
        decoderHandle = 0L
        native.destroyEncoder(oldEncoder)
        native.destroyDecoder(oldDecoder)
    }

    override fun close() {
        synchronized(lock) {
            encodeBuf.fill(0)
            releaseHandlesLocked()
        }
    }

    companion object {
        const val LIBOPUS_VERSION = "1.6.1"
        const val DEFAULT_BITRATE_BPS = 32_000
        const val ENCODER_COMPLEXITY = 8
        const val LEGACY_ANDROID_ENCODER_COMPLEXITY = 4
        const val MAX_PACKET_BYTES = 1275
        const val MIN_ADAPTIVE_BITRATE_BPS = 12_000
        const val MAX_ADAPTIVE_BITRATE_BPS = 64_000

        /** Pure selector for the conservative CPU profile used on Oreo/Pie-era devices. */
        fun recommendedEncoderComplexity(apiLevel: Int): Int =
            if (apiLevel in 26..28) LEGACY_ANDROID_ENCODER_COMPLEXITY else ENCODER_COMPLEXITY
    }
}
