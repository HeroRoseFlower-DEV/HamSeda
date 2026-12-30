package com.hamseda.walkie.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Argument validation happens before the Android-availability check, so
 * invalid calls fail with IllegalArgumentException identically on the
 * host JVM and on device; valid calls on the JVM reach the availability
 * check (IllegalStateException), proving validation let them through.
 * Real encode/decode validation against libopus is instrumented.
 */
class NativeOpusCodecValidationTest {

    private val native = NativeOpusCodec()

    @Test
    fun invalidEncoderParametersThrow() {
        assertThrows(IllegalArgumentException::class.java) {
            native.createEncoder(sampleRate = 44_100, channels = 1, bitrateBps = 32_000, complexity = 10)
        }
        assertThrows(IllegalArgumentException::class.java) {
            native.createEncoder(sampleRate = 48_000, channels = 0, bitrateBps = 32_000, complexity = 10)
        }
        assertThrows(IllegalArgumentException::class.java) {
            native.createEncoder(sampleRate = 48_000, channels = 3, bitrateBps = 32_000, complexity = 10)
        }
        assertThrows(IllegalArgumentException::class.java) {
            native.createEncoder(sampleRate = 48_000, channels = 1, bitrateBps = 0, complexity = 10)
        }
        assertThrows(IllegalArgumentException::class.java) {
            native.createEncoder(sampleRate = 48_000, channels = 1, bitrateBps = 32_000, complexity = 11)
        }
        assertThrows(IllegalArgumentException::class.java) {
            native.createEncoder(sampleRate = 48_000, channels = 1, bitrateBps = 32_000, complexity = -1)
        }
    }

    @Test
    fun invalidDecoderParametersThrow() {
        assertThrows(IllegalArgumentException::class.java) {
            native.createDecoder(sampleRate = 22_050, channels = 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            native.createDecoder(sampleRate = 48_000, channels = -1)
        }
    }

    @Test
    fun invalidFrameParametersThrow() {
        val pcm = ShortArray(AudioCodec.FRAME_SAMPLES)
        val packet = ByteArray(OpusCodec.MAX_PACKET_BYTES)
        assertThrows(IllegalArgumentException::class.java) {
            native.encode(encoder = 0L, pcm = pcm, frameSamples = 960, output = packet)
        }
        assertThrows(IllegalArgumentException::class.java) {
            native.encode(encoder = 1L, pcm = pcm, frameSamples = 0, output = packet)
        }
        assertThrows(IllegalArgumentException::class.java) {
            native.encode(encoder = 1L, pcm = pcm, frameSamples = -960, output = packet)
        }
        assertThrows(IllegalArgumentException::class.java) {
            // frameSamples beyond the PCM array would overrun it in JNI.
            native.encode(encoder = 1L, pcm = pcm, frameSamples = 961, output = packet)
        }
        assertThrows(IllegalArgumentException::class.java) {
            native.encode(encoder = 1L, pcm = pcm, frameSamples = 960, output = ByteArray(0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            native.decode(decoder = 0L, packet = packet, output = pcm, frameSamples = 960, decodeFec = false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            native.decode(decoder = 1L, packet = ByteArray(0), output = pcm, frameSamples = 960, decodeFec = false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            native.decode(decoder = 1L, packet = packet, output = pcm, frameSamples = 961, decodeFec = false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            native.setEncoderComplexity(encoder = 0L, complexity = 8)
        }
        assertThrows(IllegalArgumentException::class.java) {
            native.hasInbandFec(ByteArray(0))
        }
    }

    @Test
    fun validParametersPassValidation() {
        // On the host JVM the native library is unavailable, so a valid
        // call fails at the availability check, not validation.
        assertThrows(IllegalStateException::class.java) {
            native.createEncoder(sampleRate = 48_000, channels = 1, bitrateBps = 32_000, complexity = 10)
        }
        assertThrows(IllegalStateException::class.java) {
            native.createDecoder(sampleRate = 48_000, channels = 2)
        }
    }

    @Test
    fun destroyZeroHandleIsIdempotentNoOp() {
        native.destroyEncoder(0L)
        native.destroyDecoder(0L)
    }

    @Test
    fun learnedComplexityRestoreAppliesAndValidates() {
        OpusCodec().use { codec ->
            assertEquals(OpusCodec.ENCODER_COMPLEXITY, codec.encoderComplexityInUse)
            codec.restoreLearnedComplexity(7)
            assertEquals(7, codec.encoderComplexityInUse)
            // Re-applying the same level is a no-op, not an error.
            codec.restoreLearnedComplexity(7)
            assertEquals(7, codec.encoderComplexityInUse)
            assertThrows(IllegalArgumentException::class.java) {
                codec.restoreLearnedComplexity(OpusCodec.MIN_ENCODER_COMPLEXITY - 1)
            }
            assertThrows(IllegalArgumentException::class.java) {
                codec.restoreLearnedComplexity(OpusCodec.ENCODER_COMPLEXITY + 1)
            }
            // Reset (new session, same instance) preserves the learned level.
            codec.reset()
            assertEquals(7, codec.encoderComplexityInUse)
        }
    }

    @Test
    fun doubleCloseIsIdempotent() {
        val codec = OpusCodec()
        codec.close()
        codec.close()
        codec.reset()
        codec.close()
    }
}
