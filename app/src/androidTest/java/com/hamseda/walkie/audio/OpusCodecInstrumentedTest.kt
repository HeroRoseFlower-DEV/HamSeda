package com.hamseda.walkie.audio

import android.os.Debug
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.sin
import kotlin.math.sqrt

@RunWith(AndroidJUnit4::class)
class OpusCodecInstrumentedTest {
    private fun sineFrame(phase: Double = 0.0): ShortArray =
        ShortArray(AudioCodec.FRAME_SAMPLES) { i ->
            (sin(phase + 2.0 * Math.PI * 440.0 * i / AudioCodec.SAMPLE_RATE) * 20_000)
                .toInt().toShort()
        }

    @Test
    fun nativeLibraryIsOfficialLibopus161() {
        OpusCodec().use { codec ->
            assertEquals("libopus ${OpusCodec.LIBOPUS_VERSION}", codec.implementationVersion)
        }
    }

    @Test
    fun encoderStartsAtLibopusMaximumOnEverySupportedApi() {
        OpusCodec().use { codec ->
            assertEquals(
                OpusCodec.ENCODER_COMPLEXITY,
                codec.encoderComplexityInUse,
            )
        }
    }

    /**
     * Device-local benchmark for the exact packaged libopus build and 48 kHz
     * mono 20 ms VOIP profile. Results are reported, not threshold-asserted:
     * emulator speed is not a substitute for real-phone CPU/thermal behavior.
     *
     * Run this on API 26, 29/31 and a recent release device when validating
     * complexity presets. Logcat is attached to the GitHub Actions artifact.
     */
    @Test
    fun benchmarksEncoderComplexitiesFourThroughTenOnThisDevice() {
        val native = NativeOpusCodec()
        val pcm = ShortArray(AudioCodec.FRAME_SAMPLES)
        val output = ByteArray(OpusCodec.MAX_PACKET_BYTES)
        val tag = "HamSedaOpusBench"

        for (complexity in 4..10) {
            val encoder = native.createEncoder(
                AudioCodec.SAMPLE_RATE,
                AudioCodec.CHANNELS,
                OpusCodec.DEFAULT_BITRATE_BPS,
                complexity,
            )
            val decoder = native.createDecoder(AudioCodec.SAMPLE_RATE, AudioCodec.CHANNELS)
            assertTrue("encoder creation failed at complexity=$complexity", encoder != 0L)
            assertTrue("decoder creation failed at complexity=$complexity", decoder != 0L)
            assertEquals(
                "OPUS_GET_COMPLEXITY mismatch at creation for complexity=$complexity",
                complexity,
                native.getEncoderComplexity(encoder),
            )

            val wallTimes = LongArray(120)
            val cpuTimes = LongArray(120)
            var encodedBytes = 0L
            var measuredFrames = 0

            try {
                // Warm the mode decision, allocator/cache and CPU frequency state.
                for (frame in 0 until 30) {
                    fillBenchmarkVoiceFrame(pcm, frame)
                    val size = native.encode(encoder, pcm, AudioCodec.FRAME_SAMPLES, output)
                    assertTrue("warm-up encode failed at complexity=$complexity", size > 0)
                    val decoded = ShortArray(AudioCodec.FRAME_SAMPLES)
                    val packet = output.copyOf(size)
                    try {
                        assertEquals(
                            AudioCodec.FRAME_SAMPLES,
                            native.decode(decoder, packet, decoded, AudioCodec.FRAME_SAMPLES, false),
                        )
                    } finally {
                        packet.fill(0)
                        decoded.fill(0)
                    }
                }

                for (frame in 0 until wallTimes.size) {
                    fillBenchmarkVoiceFrame(pcm, frame + 30)
                    val wallStart = System.nanoTime()
                    val cpuStart = Debug.threadCpuTimeNanos()
                    val size = native.encode(encoder, pcm, AudioCodec.FRAME_SAMPLES, output)
                    val wallElapsed = (System.nanoTime() - wallStart).coerceAtLeast(0L)
                    val cpuEnd = Debug.threadCpuTimeNanos()
                    val cpuElapsed = if (cpuStart >= 0L && cpuEnd > cpuStart) {
                        cpuEnd - cpuStart
                    } else {
                        wallElapsed
                    }
                    assertTrue("encode failed at complexity=$complexity", size > 0)
                    val decoded = ShortArray(AudioCodec.FRAME_SAMPLES)
                    val packet = output.copyOf(size)
                    try {
                        assertEquals(
                            AudioCodec.FRAME_SAMPLES,
                            native.decode(
                                decoder = decoder,
                                packet = packet,
                                output = decoded,
                                frameSamples = AudioCodec.FRAME_SAMPLES,
                                decodeFec = false,
                            ),
                        )
                    } finally {
                        packet.fill(0)
                        decoded.fill(0)
                    }
                    wallTimes[frame] = wallElapsed
                    cpuTimes[frame] = cpuElapsed
                    encodedBytes += size
                    measuredFrames++
                }

                wallTimes.sort()
                cpuTimes.sort()
                val p50Index = wallTimes.size / 2
                val p95Index = (wallTimes.size * 95 / 100).coerceAtMost(wallTimes.lastIndex)
                Log.i(
                    tag,
                    "api=${android.os.Build.VERSION.SDK_INT}, libopus=${native.version()}, " +
                        "complexity=$complexity, frames=$measuredFrames, " +
                        "cpuP50Ms=${"%.3f".format(java.util.Locale.ROOT, cpuTimes[p50Index] / 1_000_000.0)}, " +
                        "cpuP95Ms=${"%.3f".format(java.util.Locale.ROOT, cpuTimes[p95Index] / 1_000_000.0)}, " +
                        "wallP50Ms=${"%.3f".format(java.util.Locale.ROOT, wallTimes[p50Index] / 1_000_000.0)}, " +
                        "wallP95Ms=${"%.3f".format(java.util.Locale.ROOT, wallTimes[p95Index] / 1_000_000.0)}, " +
                        "averagePacketBytes=${"%.1f".format(java.util.Locale.ROOT, encodedBytes.toDouble() / measuredFrames)}",
                )
            } finally {
                native.destroyDecoder(decoder)
                native.destroyEncoder(encoder)
            }
        }
        pcm.fill(0)
        output.fill(0)
    }

    @Test
    fun runtimeComplexityControlChangesTheLiveEncoderWithoutRecreation() {
        val native = NativeOpusCodec()
        val encoder = native.createEncoder(
            AudioCodec.SAMPLE_RATE,
            AudioCodec.CHANNELS,
            OpusCodec.DEFAULT_BITRATE_BPS,
            8,
        )
        val decoder = native.createDecoder(AudioCodec.SAMPLE_RATE, AudioCodec.CHANNELS)
        val pcm = sineFrame()
        val packet = ByteArray(OpusCodec.MAX_PACKET_BYTES)
        val decoded = ShortArray(AudioCodec.FRAME_SAMPLES)
        try {
            assertTrue("encoder creation failed", encoder != 0L)
            assertTrue("decoder creation failed", decoder != 0L)
            assertEquals(8, native.getEncoderComplexity(encoder))

            for (complexity in listOf(10, 7, 4, 9)) {
                val beforeSize = native.encode(encoder, pcm, AudioCodec.FRAME_SAMPLES, packet)
                assertTrue("stream encode failed before complexity=$complexity", beforeSize > 0)
                val beforePacket = packet.copyOf(beforeSize)
                try {
                    assertEquals(
                        AudioCodec.FRAME_SAMPLES,
                        native.decode(decoder, beforePacket, decoded, AudioCodec.FRAME_SAMPLES, false),
                    )
                } finally {
                    beforePacket.fill(0)
                    decoded.fill(0)
                }

                // Change only the existing encoder's control value; no handle is
                // destroyed/recreated and the same decoder continues the stream.
                assertEquals(NativeOpusCodec.OPUS_OK, native.setEncoderComplexity(encoder, complexity))
                assertEquals(complexity, native.getEncoderComplexity(encoder))

                val afterSize = native.encode(encoder, pcm, AudioCodec.FRAME_SAMPLES, packet)
                assertTrue("stream encode failed after complexity=$complexity", afterSize > 0)
                val afterPacket = packet.copyOf(afterSize)
                try {
                    assertEquals(
                        AudioCodec.FRAME_SAMPLES,
                        native.decode(decoder, afterPacket, decoded, AudioCodec.FRAME_SAMPLES, false),
                    )
                } finally {
                    afterPacket.fill(0)
                    decoded.fill(0)
                }
            }
        } finally {
            pcm.fill(0)
            packet.fill(0)
            decoded.fill(0)
            native.destroyDecoder(decoder)
            native.destroyEncoder(encoder)
        }
    }

    private fun fillBenchmarkVoiceFrame(pcm: ShortArray, frameIndex: Int) {
        val start = frameIndex * AudioCodec.FRAME_SAMPLES
        for (i in pcm.indices) {
            val time = (start + i).toDouble() / AudioCodec.SAMPLE_RATE
            val speechLike =
                sin(2.0 * Math.PI * 125.0 * time) * 9_000.0 +
                sin(2.0 * Math.PI * 250.0 * time) * 4_500.0 +
                sin(2.0 * Math.PI * 510.0 * time) * 2_000.0
            val envelope = 0.65 + 0.35 * sin(2.0 * Math.PI * 3.0 * time)
            pcm[i] = (speechLike * envelope).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    @Test
    fun encodesAndDecodesOneTwentyMillisecondVoiceFrame() {
        OpusCodec().use { codec ->
            val pcm = sineFrame()
            val encoded = codec.encode(pcm)
            assertTrue("Opus packet should compress speech: ${encoded.size} bytes", encoded.size < 300)

            val decoded = codec.decode(encoded)
            assertEquals(AudioCodec.FRAME_SAMPLES, decoded.size)

            val energyIn = pcm.sumOf { (it.toInt() * it.toInt()).toDouble() }
            val energyOut = decoded.sumOf { (it.toInt() * it.toInt()).toDouble() }
            val ratio = energyOut / energyIn
            assertTrue("energy ratio out of bounds: $ratio", ratio in 0.25..4.0)

            // Compare best correlation across a modest delay window. Opus is lossy
            // and has algorithmic delay, so exact sample-for-sample equality is wrong.
            var best = 0.0
            for (lag in 0..480) {
                var dot = 0.0
                var shiftedEnergy = 0.0
                for (i in pcm.indices) {
                    val sample = if (i + lag < decoded.size) decoded[i + lag].toDouble() else 0.0
                    dot += pcm[i].toDouble() * sample
                    shiftedEnergy += sample * sample
                }
                if (shiftedEnergy > 0.0) best = maxOf(best, dot / sqrt(energyIn * shiftedEnergy))
            }
            assertTrue("correlation too low: $best", best > 0.7)
        }
    }

    @Test
    fun inBandFecCanRecoverOnePriorFrameWhenPresent() {
        OpusCodec().use { codec ->
            // Feed speech-like voiced frames until libopus emits LBRR. The
            // test intentionally exercises the real packaged JNI implementation.
            fun voicedFrame(frameIndex: Int): ShortArray = ShortArray(AudioCodec.FRAME_SAMPLES) { i ->
                val sampleIndex = frameIndex * AudioCodec.FRAME_SAMPLES + i
                val t = sampleIndex.toDouble() / AudioCodec.SAMPLE_RATE
                val value =
                    sin(2.0 * Math.PI * 130.0 * t) * 9_000.0 +
                    sin(2.0 * Math.PI * 260.0 * t) * 5_000.0 +
                    sin(2.0 * Math.PI * 520.0 * t) * 2_500.0
                value.toInt().toShort()
            }

            var foundFec = false
            for (index in 0..80) {
                val pcm = voicedFrame(index)
                val packet = codec.encode(pcm)
                pcm.fill(0)
                val recovered = codec.decodePreviousFrameFec(packet)
                if (recovered != null) {
                    assertEquals(AudioCodec.FRAME_SAMPLES, recovered.size)
                    recovered.fill(0)
                    val current = codec.decode(packet)
                    assertEquals(AudioCodec.FRAME_SAMPLES, current.size)
                    current.fill(0)
                    foundFec = true
                    packet.fill(0)
                    break
                }
                packet.fill(0)
            }
            assertTrue("no Opus packet exposed in-band LBRR in the test speech stream", foundFec)
        }
    }

    @Test
    fun silenceResetAndInputValidationRemainStable() {
        OpusCodec().use { codec ->
            val silence = ShortArray(AudioCodec.FRAME_SAMPLES)
            val firstSilencePacket = codec.encode(silence)
            val decodedSilence = codec.decode(firstSilencePacket)
            assertEquals(AudioCodec.FRAME_SAMPLES, decodedSilence.size)
            assertTrue(
                "silence decoded with peak ${decodedSilence.maxOf { kotlin.math.abs(it.toInt()) }}",
                decodedSilence.maxOf { kotlin.math.abs(it.toInt()) } < 200,
            )
            firstSilencePacket.fill(0)

            // DTX is stateful; let the encoder enter its silence profile before
            // asserting that repeated silent PTT frames use compact payloads.
            val dtxPackets = List(20) { codec.encode(silence) }
            try {
                assertTrue(
                    "DTX should compact sustained silence packets: ${dtxPackets.map { it.size }}",
                    dtxPackets.any { it.size <= 10 },
                )
                dtxPackets.forEach { packet ->
                    assertEquals(AudioCodec.FRAME_SAMPLES, codec.decode(packet).size)
                }
            } finally {
                dtxPackets.forEach { it.fill(0) }
            }

            codec.reset()
            assertEquals(AudioCodec.FRAME_SAMPLES, codec.decode(codec.encode(sineFrame())).size)
            assertThrows(IllegalArgumentException::class.java) { codec.encode(ShortArray(10)) }
            assertThrows(IllegalArgumentException::class.java) { codec.decode(ByteArray(0)) }
            assertThrows(IllegalArgumentException::class.java) {
                codec.decode(ByteArray(OpusCodec.MAX_PACKET_BYTES + 1))
            }
        }
    }
}
