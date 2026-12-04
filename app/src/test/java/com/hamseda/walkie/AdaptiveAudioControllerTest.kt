package com.hamseda.walkie

import com.hamseda.walkie.audio.AdaptiveAudioController
import com.hamseda.walkie.audio.ConnectionQualityLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveAudioControllerTest {
    private class Clock(var now: Long = 0L) {
        fun get(): Long = now
    }

    @Test
    fun `starts with a safe Opus profile and measuring quality`() {
        val controller = AdaptiveAudioController()
        val snapshot = controller.snapshot()

        assertEquals(ConnectionQualityLevel.MEASURING, snapshot.level)
        assertEquals(32, snapshot.bitrateKbps)
        assertEquals(3, snapshot.jitterTargetFrames)
        assertEquals(40L, snapshot.jitterWaitMs)
    }

    @Test
    fun `high measured RTT lowers transmit bitrate without inflating receive jitter buffer`() {
        val controller = AdaptiveAudioController()

        val result = controller.observeRoundTrip(700L)

        assertEquals(ConnectionQualityLevel.POOR, result.level)
        assertEquals(16, result.bitrateKbps)
        assertEquals(35, result.expectedPacketLossPercent)
        assertEquals(3, result.jitterTargetFrames)
        assertEquals(40L, result.jitterWaitMs)
    }

    @Test
    fun `moderate outbound pressure selects a balanced profile`() {
        val controller = AdaptiveAudioController()

        val result = controller.observeSendWindow(
            queueAverageMs = 60.0,
            queueMaxMs = 90.0,
            sendAverageMs = 12.0,
            sendMaxMs = 20.0,
            droppedFrames = 0L,
        )

        assertEquals(ConnectionQualityLevel.FAIR, result.level)
        assertEquals(24, result.bitrateKbps)
        assertEquals(22, result.expectedPacketLossPercent)
        assertEquals(ConnectionQualityLevel.FAIR, controller.snapshot().level)
        assertEquals(3, result.jitterTargetFrames)
        assertEquals(40L, result.jitterWaitMs)
    }

    @Test
    fun `bitrate recovery is gradual and requires stable windows`() {
        val clock = Clock()
        val controller = AdaptiveAudioController(clock::get)
        val degraded = controller.observeSendWindow(
            queueAverageMs = 60.0,
            queueMaxMs = 90.0,
            sendAverageMs = 10.0,
            sendMaxMs = 15.0,
            droppedFrames = 0L,
        )
        assertEquals(24, degraded.bitrateKbps)

        clock.now += 6_000
        repeat(2) {
            val stable = controller.observeSendWindow(5.0, 10.0, 4.0, 8.0, 0L)
            assertEquals(24, stable.bitrateKbps)
        }
        val recovered = controller.observeSendWindow(5.0, 10.0, 4.0, 8.0, 0L)
        assertEquals(28, recovered.bitrateKbps)
        assertEquals(ConnectionQualityLevel.GOOD, recovered.level)
    }

    @Test
    fun `severe profile recovers in protected stages without oscillating`() {
        val clock = Clock()
        val controller = AdaptiveAudioController(clock::get)
        val severe = controller.observeSendWindow(120.0, 260.0, 5.0, 10.0, 3L)
        assertEquals(16, severe.bitrateKbps)
        assertEquals(35, severe.expectedPacketLossPercent)
        assertEquals(3, severe.jitterTargetFrames)

        // A merely-moderate sample must not immediately relax a severe profile.
        val stillProtected = controller.observeSendWindow(60.0, 90.0, 10.0, 15.0, 0L)
        assertEquals(16, stillProtected.bitrateKbps)
        assertEquals(35, stillProtected.expectedPacketLossPercent)
        assertEquals(3, stillProtected.jitterTargetFrames)

        clock.now += 6_000
        repeat(3) { controller.observeSendWindow(5.0, 10.0, 4.0, 8.0, 0L) }
        val firstRecovery = controller.snapshot()
        assertEquals(20, firstRecovery.bitrateKbps)
        assertEquals(35, firstRecovery.expectedPacketLossPercent)
        assertEquals(3, firstRecovery.jitterTargetFrames)

        clock.now += 6_000
        repeat(3) { controller.observeSendWindow(5.0, 10.0, 4.0, 8.0, 0L) }
        val secondRecovery = controller.snapshot()
        assertEquals(24, secondRecovery.bitrateKbps)
        assertEquals(22, secondRecovery.expectedPacketLossPercent)
        assertEquals(3, secondRecovery.jitterTargetFrames)

        clock.now += 6_000
        repeat(3) { controller.observeSendWindow(5.0, 10.0, 4.0, 8.0, 0L) }
        val healthy = controller.snapshot()
        assertEquals(28, healthy.bitrateKbps)
        assertEquals(15, healthy.expectedPacketLossPercent)
        assertEquals(3, healthy.jitterTargetFrames)
        assertEquals(40L, healthy.jitterWaitMs)
    }

    @Test
    fun `playback underruns increase receive buffer without lowering transmit bitrate`() {
        val controller = AdaptiveAudioController()
        val degraded = controller.observePlaybackUnderruns(3)

        assertEquals(ConnectionQualityLevel.POOR, degraded.level)
        assertEquals(32, degraded.bitrateKbps)
        assertEquals(15, degraded.expectedPacketLossPercent)
        assertEquals(5, degraded.jitterTargetFrames)
        assertEquals(80L, degraded.jitterWaitMs)
    }

    @Test
    fun `incoming cadence jitter adapts receive buffer but not transmit encoder`() {
        val controller = AdaptiveAudioController()
        var arrivalNanos = 1_000_000_000L
        controller.observeAudioArrival(arrivalNanos)
        repeat(40) {
            arrivalNanos += 60_000_000L
            controller.observeAudioArrival(arrivalNanos)
        }
        val degraded = controller.snapshot()

        assertEquals(ConnectionQualityLevel.FAIR, degraded.level)
        assertEquals(32, degraded.bitrateKbps)
        assertEquals(15, degraded.expectedPacketLossPercent)
        assertEquals(4, degraded.jitterTargetFrames)
        assertEquals(60L, degraded.jitterWaitMs)
    }

    @Test
    fun `receive buffer recovers independently after healthy windows`() {
        val clock = Clock()
        val controller = AdaptiveAudioController(clock::get)
        val degraded = controller.observePlaybackUnderruns(1)
        assertEquals(4, degraded.jitterTargetFrames)
        assertEquals(32, degraded.bitrateKbps)

        clock.now += 6_000
        var arrivalNanos = 1_000_000_000L
        repeat(4) {
            repeat(50) {
                arrivalNanos += 20_000_000L
                controller.observeAudioArrival(arrivalNanos)
            }
        }
        val recovered = controller.snapshot()
        assertEquals(3, recovered.jitterTargetFrames)
        assertEquals(40L, recovered.jitterWaitMs)
        assertEquals(32, recovered.bitrateKbps)
        assertEquals(15, recovered.expectedPacketLossPercent)
    }

    @Test
    fun `a newly dropped frame degrades profile without waiting for RTT`() {
        val controller = AdaptiveAudioController()

        val result = controller.observeSendWindow(
            queueAverageMs = 10.0,
            queueMaxMs = 20.0,
            sendAverageMs = 5.0,
            sendMaxMs = 10.0,
            droppedFrames = 1L,
        )

        assertEquals(ConnectionQualityLevel.FAIR, result.level)
        assertEquals(24, result.bitrateKbps)
        assertEquals(3, result.jitterTargetFrames)
    }

    @Test
    fun `round trip smoothing rejects a single extreme spike from dominating next sample`() {
        val controller = AdaptiveAudioController()
        controller.observeRoundTrip(80L)
        val result = controller.observeRoundTrip(800L)

        assertNotNull(result.roundTripMs)
        assertTrue(result.roundTripMs!! < 800)
        assertTrue(result.roundTripMs!! > 80)
    }

    @Test
    fun `audio arrival estimator ignores inter-burst silence`() {
        val controller = AdaptiveAudioController()
        val first = 1_000_000_000L
        controller.observeAudioArrival(first)
        controller.observeAudioArrival(first + 20_000_000L)
        val afterSilence = controller.observeAudioArrival(first + 1_000_000_000L)

        assertEquals(0, afterSilence.jitterMs)
    }
}
