package com.hamseda.walkie.audio

import android.os.Build
import android.os.Debug
import com.hamseda.walkie.proto.CodecId
import java.io.Closeable
import java.util.concurrent.atomic.AtomicLong

/**
 * Real-time speech codec backed by the official native libopus 1.6.1 build.
 *
 * Profile: 48 kHz mono PCM16, 20 ms frames, VOIP application, 32 kbps,
 * voice signal hint, full-band maximum bandwidth, constrained VBR, DTX,
 * and in-band FEC with a 15% expected-loss hint. DTX reduces payload bitrate
 * during silence; FEC is only used when the jitter buffer sees one missing frame
 * and the following packet actually contains LBRR redundancy. This also covers
 * deliberate application-level freshness drops on otherwise reliable transports.
 * Complexity starts at libopus's recommended default of 10 on every supported
 * Android release, unless AudioEngine restores the level a previous
 * session learned on this device via [restoreLearnedComplexity]. During a
 * session, measured encoder CPU/wall time lowers
 * complexity under pressure and raises it slowly when the actual device has
 * sustained headroom. Android version is not used as a CPU-speed proxy; the
 * encoder is adjusted from the current phone's measurements and is never reset.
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
    // AtomicLong ownership: whoever getAndSet(0)s a handle destroys it, so
    // close()/reset() are idempotent and can never double-free, even if a
    // future caller drops the lock discipline below.
    private val encoderHandle = AtomicLong(0L)
    private val decoderHandle = AtomicLong(0L)
    private val encodeBuf = ByteArray(MAX_PACKET_BYTES)
    private val lock = Any()
    private val initialEncoderComplexity = recommendedEncoderComplexity(Build.VERSION.SDK_INT)
    private val complexityController = OpusComplexityController(initialEncoderComplexity)

    @Volatile
    private var currentEncoderComplexity = initialEncoderComplexity

    @Volatile
    internal var latestComplexityWindow: OpusComplexityWindow? = null
        private set

    /** Current live complexity after adaptive control (range 4..10). */
    val encoderComplexityInUse: Int get() = currentEncoderComplexity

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
            val enc = encoderHandle.get()
            check(enc != 0L) {
                "Native libopus is unavailable in this runtime; run codec I/O tests on Android."
            }
            val wallStartedAt = System.nanoTime()
            val cpuStartedAt = Debug.threadCpuTimeNanos()
            val n = native.encode(enc, pcm, frameSamples, encodeBuf)
            val wallElapsedNanos = (System.nanoTime() - wallStartedAt).coerceAtLeast(0L)
            val cpuEndedAt = Debug.threadCpuTimeNanos()
            // Elapsed 0 is a valid sample (fast encode, coarse clock), not
            // a broken clock; only negative/backwards readings are
            // unreliable. See cpuClockElapsedNanos.
            val cpuElapsedSample = cpuClockElapsedNanos(cpuStartedAt, cpuEndedAt)
            val cpuClockReliable = cpuElapsedSample != null
            val cpuElapsedNanos = cpuElapsedSample ?: wallElapsedNanos
            // Some kernels do not expose per-thread CPU counters. Wall time
            // remains a fallback on those devices; when CPU time is available,
            // scheduler pre-emption is excluded from complexity decisions.
            // The controller's clock-mode hysteresis decides which metric a
            // given sample counts toward.
            try {
                require(n in 1..encodeBuf.size) { "opus encode failed (native result=$n)" }

                var peak = 0
                for (i in 0 until frameSamples) {
                    peak = maxOf(peak, kotlin.math.abs(pcm[i].toInt()))
                }
                val window = complexityController.observeFrame(
                    cpuTimeNanos = cpuElapsedNanos,
                    wallTimeNanos = wallElapsedNanos,
                    hasVoiceActivity = peak >= VOICE_ACTIVITY_PEAK_THRESHOLD,
                    cpuClockReliable = cpuClockReliable,
                )
                if (window != null) {
                    val target = window.recommendedComplexity
                    if (target != currentEncoderComplexity) {
                        val ctlResult = native.setEncoderComplexity(enc, target)
                        check(ctlResult == NativeOpusCodec.OPUS_OK) {
                            "libopus rejected runtime complexity $target (result=$ctlResult)"
                        }
                        currentEncoderComplexity = target
                        complexityController.confirmAppliedComplexity(target)
                    }
                    latestComplexityWindow = window
                }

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

    override fun decode(data: ByteArray): ShortArray {
        require(data.isNotEmpty()) { "empty opus packet" }
        require(data.size <= MAX_PACKET_BYTES) {
            "Opus packet exceeds maximum size $MAX_PACKET_BYTES"
        }
        synchronized(lock) {
            val dec = decoderHandle.get()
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
            val dec = decoderHandle.get()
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
            complexityController.resetWindow()
            latestComplexityWindow = null
            currentEncoderComplexity = complexityController.currentComplexity

            // Plain JVM tests have no Android ABI-specific .so. They can wire
            // the AudioCodec factory without exercising native audio processing.
            if (!native.isAvailable) return

            val newEncoder = native.createEncoder(
                sampleRate = sampleRate,
                channels = channels,
                bitrateBps = bitrateBps,
                complexity = currentEncoderComplexity,
            )
            check(newEncoder != 0L) { "libopus could not create an encoder" }

            var newDecoder = 0L
            try {
                newDecoder = native.createDecoder(sampleRate, channels)
                check(newDecoder != 0L) { "libopus could not create a decoder" }
                encoderHandle.set(newEncoder)
                decoderHandle.set(newDecoder)
            } catch (error: Throwable) {
                native.destroyDecoder(newDecoder)
                native.destroyEncoder(newEncoder)
                throw error
            }
        }
    }

    private fun releaseHandlesLocked() {
        // getAndSet(0) claims ownership: only the caller that observes a
        // non-zero handle destroys it, so repeat close()/reset() calls
        // destroy nothing twice.
        native.destroyEncoder(encoderHandle.getAndSet(0L))
        native.destroyDecoder(decoderHandle.getAndSet(0L))
    }

    /**
     * Applies a complexity level learned by a previous session's codec
     * (AudioEngine persists it across sessions) so this instance does not
     * restart at maximum and re-learn the device's headroom from scratch.
     * Call before capture starts; a no-op when [complexity] is already in
     * use, so re-applying to the same instance never clears the
     * controller's pressure/headroom streaks.
     */
    fun restoreLearnedComplexity(complexity: Int) {
        require(complexity in MIN_ENCODER_COMPLEXITY..ENCODER_COMPLEXITY) {
            "learned complexity must be in $MIN_ENCODER_COMPLEXITY..$ENCODER_COMPLEXITY"
        }
        synchronized(lock) {
            if (complexity == currentEncoderComplexity) return
            val enc = encoderHandle.get()
            if (enc != 0L) {
                val ctlResult = native.setEncoderComplexity(enc, complexity)
                check(ctlResult == NativeOpusCodec.OPUS_OK) {
                    "libopus rejected restored complexity $complexity (result=$ctlResult)"
                }
            }
            complexityController.confirmAppliedComplexity(complexity)
            currentEncoderComplexity = complexity
        }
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
        const val ENCODER_COMPLEXITY = OpusComplexityController.MAX_COMPLEXITY
        const val MIN_ENCODER_COMPLEXITY = OpusComplexityController.MIN_COMPLEXITY
        const val MAX_PACKET_BYTES = 1275
        private const val VOICE_ACTIVITY_PEAK_THRESHOLD = 256

        /**
         * Use libopus's default maximum-complexity starting point on every
         * supported API. API level is not a reliable processor benchmark;
         * the runtime governor adapts to measured CPU/wall time on this phone.
         */
        @Suppress("UNUSED_PARAMETER")
        fun recommendedEncoderComplexity(apiLevel: Int): Int = ENCODER_COMPLEXITY
    }
}
