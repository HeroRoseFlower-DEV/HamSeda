package com.hamseda.walkie.audio

import android.os.Build

/**
 * Small, auditable JNI bridge to the official libopus implementation.
 *
 * Host-side JVM unit tests do not load Android .so files; they may construct
 * OpusCodec for protocol wiring tests, but actual encode/decode coverage belongs
 * in OpusCodecInstrumentedTest.
 *
 * Every entry point validates its arguments on the Kotlin side *before*
 * crossing into JNI (and before the availability check, so invalid calls
 * fail identically on the host JVM): sample rate must be a libopus rate,
 * channels 1..2, frame sizes positive and within the supplied arrays.
 * The native side re-validates independently and additionally checks
 * `frame_samples <= array_length / channels` using the channel count
 * stored in the native handle, so a stereo frame can never overrun a
 * mono-sized array even if a future caller bypasses this wrapper.
 *
 * Handle ownership: a non-zero handle must be destroyed exactly once by
 * its owner. [destroyEncoder]/[destroyDecoder] are no-ops for 0; the
 * owner (OpusCodec) makes destruction idempotent with an AtomicLong
 * `getAndSet(0)`, so a double close/reset cannot double-free.
 */
internal class NativeOpusCodec {
    companion object {
        const val OPUS_OK = 0

        /** Sample rates libopus accepts for encoder/decoder creation. */
        val SUPPORTED_SAMPLE_RATES = setOf(8_000, 12_000, 16_000, 24_000, 48_000)
        const val MIN_CHANNELS = 1
        const val MAX_CHANNELS = 2

        /** libopus explicit bitrate range (bits/second, all channels). */
        const val MIN_BITRATE_BPS = 500
        const val MAX_BITRATE_BPS = 512_000

        internal fun requireSampleRate(sampleRate: Int) {
            require(sampleRate in SUPPORTED_SAMPLE_RATES) {
                "unsupported Opus sample rate $sampleRate (expected one of $SUPPORTED_SAMPLE_RATES)"
            }
        }

        internal fun requireChannels(channels: Int) {
            require(channels in MIN_CHANNELS..MAX_CHANNELS) {
                "Opus channels must be in $MIN_CHANNELS..$MAX_CHANNELS, was $channels"
            }
        }

        internal fun requireFrameSamples(frameSamples: Int, arrayLength: Int, what: String) {
            require(frameSamples > 0) { "frameSamples must be > 0, was $frameSamples" }
            require(frameSamples <= arrayLength) {
                "frameSamples $frameSamples exceeds $what length $arrayLength"
            }
        }
    }

    internal val isAvailable: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O

    init {
        if (isAvailable) System.loadLibrary("hamseda_opus_jni")
    }

    fun createEncoder(sampleRate: Int, channels: Int, bitrateBps: Int, complexity: Int): Long {
        requireSampleRate(sampleRate)
        requireChannels(channels)
        require(bitrateBps in MIN_BITRATE_BPS..MAX_BITRATE_BPS) {
            "bitrateBps must be in $MIN_BITRATE_BPS..$MAX_BITRATE_BPS, was $bitrateBps"
        }
        require(complexity in 0..10) { "complexity must be in 0..10, was $complexity" }
        check(isAvailable) { "Native libopus is only available on Android." }
        return nativeCreateEncoder(sampleRate, channels, bitrateBps, complexity)
    }

    fun createDecoder(sampleRate: Int, channels: Int): Long {
        requireSampleRate(sampleRate)
        requireChannels(channels)
        check(isAvailable) { "Native libopus is only available on Android." }
        return nativeCreateDecoder(sampleRate, channels)
    }

    fun encode(encoder: Long, pcm: ShortArray, frameSamples: Int, output: ByteArray): Int {
        require(encoder != 0L) { "encoder handle is 0 (not created or already destroyed)" }
        // Per-channel bound: the array holds frameSamples * channels
        // interleaved samples; the native side checks the exact bound
        // against the handle's stored channel count.
        requireFrameSamples(frameSamples, pcm.size, "pcm")
        require(output.isNotEmpty()) { "output packet buffer must not be empty" }
        check(isAvailable) { "Native libopus is only available on Android." }
        return nativeEncode(encoder, pcm, frameSamples, output)
    }

    /** Applies a new Opus encoder complexity at a frame boundary without resetting codec state. */
    fun setEncoderComplexity(encoder: Long, complexity: Int): Int {
        require(encoder != 0L) { "encoder handle is 0 (not created or already destroyed)" }
        require(complexity in OpusComplexityController.MIN_COMPLEXITY..OpusComplexityController.MAX_COMPLEXITY)
        check(isAvailable) { "Native libopus is only available on Android." }
        return nativeSetComplexity(encoder, complexity)
    }

    /** Returns the complexity reported by OPUS_GET_COMPLEXITY. */
    fun getEncoderComplexity(encoder: Long): Int {
        require(encoder != 0L) { "encoder handle is 0 (not created or already destroyed)" }
        check(isAvailable) { "Native libopus is only available on Android." }
        return nativeGetComplexity(encoder)
    }

    fun decode(
        decoder: Long,
        packet: ByteArray,
        output: ShortArray,
        frameSamples: Int,
        decodeFec: Boolean,
    ): Int {
        require(decoder != 0L) { "decoder handle is 0 (not created or already destroyed)" }
        require(packet.isNotEmpty()) { "packet must not be empty" }
        requireFrameSamples(frameSamples, output.size, "output")
        check(isAvailable) { "Native libopus is only available on Android." }
        return nativeDecode(decoder, packet, output, frameSamples, decodeFec)
    }

    fun hasInbandFec(packet: ByteArray): Boolean {
        require(packet.isNotEmpty()) { "packet must not be empty" }
        check(isAvailable) { "Native libopus is only available on Android." }
        return nativeHasInbandFec(packet)
    }

    fun destroyEncoder(encoder: Long) {
        if (isAvailable && encoder != 0L) nativeDestroyEncoder(encoder)
    }

    fun destroyDecoder(decoder: Long) {
        if (isAvailable && decoder != 0L) nativeDestroyDecoder(decoder)
    }

    fun version(): String {
        check(isAvailable) { "Native libopus is only available on Android." }
        return nativeVersion()
    }

    private external fun nativeCreateEncoder(
        sampleRate: Int,
        channels: Int,
        bitrateBps: Int,
        complexity: Int,
    ): Long

    private external fun nativeCreateDecoder(sampleRate: Int, channels: Int): Long

    private external fun nativeEncode(
        encoder: Long,
        pcm: ShortArray,
        frameSamples: Int,
        output: ByteArray,
    ): Int

    private external fun nativeSetComplexity(encoder: Long, complexity: Int): Int
    private external fun nativeGetComplexity(encoder: Long): Int

    private external fun nativeDecode(
        decoder: Long,
        packet: ByteArray,
        output: ShortArray,
        frameSamples: Int,
        decodeFec: Boolean,
    ): Int

    private external fun nativeHasInbandFec(packet: ByteArray): Boolean

    private external fun nativeDestroyEncoder(encoder: Long)
    private external fun nativeDestroyDecoder(decoder: Long)
    private external fun nativeVersion(): String
}
