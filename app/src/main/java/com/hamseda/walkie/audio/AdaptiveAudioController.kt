package com.hamseda.walkie.audio

import kotlin.math.abs
import kotlin.math.roundToInt

/** User-facing connection quality derived from measured end-to-end/session metrics. */
enum class ConnectionQualityLevel {
    MEASURING,
    EXCELLENT,
    GOOD,
    FAIR,
    POOR,
}

data class ConnectionQuality(
    val level: ConnectionQualityLevel = ConnectionQualityLevel.MEASURING,
    val roundTripMs: Int? = null,
    /** Smoothed receive-cadence variation during continuous speech bursts. */
    val jitterMs: Int? = null,
    /** Current target for the local transmit encoder. Each phone adapts its own uplink. */
    val bitrateBps: Int = DEFAULT_BITRATE_BPS,
    val adaptiveEnabled: Boolean = true,
    val expectedPacketLossPercent: Int = DEFAULT_PACKET_LOSS_PERCENT,
    val jitterTargetFrames: Int = DEFAULT_JITTER_TARGET_FRAMES,
    val jitterWaitMs: Long = DEFAULT_JITTER_WAIT_MS,
) {
    val bitrateKbps: Int get() = bitrateBps / 1_000

    companion object {
        const val DEFAULT_BITRATE_BPS = 32_000
        const val DEFAULT_PACKET_LOSS_PERCENT = 15
        const val DEFAULT_JITTER_TARGET_FRAMES = 3
        const val DEFAULT_JITTER_WAIT_MS = 40L
    }
}

/**
 * Conservative, hysteretic voice adaptation for a direct two-phone stream.
 *
 * Inputs are measurements already available in the app: authenticated PING/PONG
 * RTT, incoming 20 ms frame cadence, outbound queue age/write duration, freshness
 * drops, and AudioTrack underruns. It deliberately does not infer link quality
 * from RSSI alone: RSSI is not consistently exposed for Wi-Fi Direct, Bluetooth
 * transports are heterogeneous, and neither signal strength nor the selected
 * radio predicts actual mouth-to-ear performance by itself.
 *
 * TX Opus and RX playout are adapted independently: sender queue/RTT metrics
 * tune the local uplink encoder, while incoming frame cadence and playback
 * underruns tune the local receive jitter buffer. No new wire message or
 * protocol-version negotiation is needed. Opus bitrate changes are applied
 * in place by libopus, without destroying encoder state.
 */
class AdaptiveAudioController(
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private var rttEstimateMs: Double? = null
    private var rttVariationMs = 0.0
    private var receiveJitterMs: Double? = null
    private var lastAudioArrivalNanos = 0L

    private var hasSendWindow = false
    private var sendQueueAverageMs = 0.0
    private var sendQueueMaxMs = 0.0
    private var sendDurationAverageMs = 0.0
    private var sendDurationMaxMs = 0.0
    private var recentDroppedFrames = 0L
    private var underrunsSinceWindow = 0

    private var bitrateBps = ConnectionQuality.DEFAULT_BITRATE_BPS
    private var qualityLevel = ConnectionQualityLevel.MEASURING
    private var packetLossPercent = ConnectionQuality.DEFAULT_PACKET_LOSS_PERCENT
    private var jitterTargetFrames = ConnectionQuality.DEFAULT_JITTER_TARGET_FRAMES
    private var jitterWaitMs = ConnectionQuality.DEFAULT_JITTER_WAIT_MS
    private var healthyWindows = 0
    /** 0=healthy, 1=moderate, 2=severe. Recovery is deliberately staged. */
    private var adaptationSeverity = 0
    private var lastProfileChangeMs = -PROFILE_CHANGE_COOLDOWN_MS

    @Synchronized
    fun reset(): ConnectionQuality {
        rttEstimateMs = null
        rttVariationMs = 0.0
        receiveJitterMs = null
        lastAudioArrivalNanos = 0L
        hasSendWindow = false
        sendQueueAverageMs = 0.0
        sendQueueMaxMs = 0.0
        sendDurationAverageMs = 0.0
        sendDurationMaxMs = 0.0
        recentDroppedFrames = 0L
        underrunsSinceWindow = 0
        bitrateBps = ConnectionQuality.DEFAULT_BITRATE_BPS
        qualityLevel = ConnectionQualityLevel.MEASURING
        packetLossPercent = ConnectionQuality.DEFAULT_PACKET_LOSS_PERCENT
        jitterTargetFrames = ConnectionQuality.DEFAULT_JITTER_TARGET_FRAMES
        jitterWaitMs = ConnectionQuality.DEFAULT_JITTER_WAIT_MS
        healthyWindows = 0
        adaptationSeverity = 0
        lastProfileChangeMs = nowMs() - PROFILE_CHANGE_COOLDOWN_MS
        return snapshotLocked()
    }

    /** Record a matched, authenticated PING/PONG round trip in milliseconds. */
    @Synchronized
    fun observeRoundTrip(sampleMs: Long): ConnectionQuality {
        if (sampleMs < 0L || sampleMs > MAX_VALID_RTT_MS) return snapshotLocked()
        val sample = sampleMs.toDouble()
        val previous = rttEstimateMs
        if (previous == null) {
            rttEstimateMs = sample
            rttVariationMs = 0.0
        } else {
            rttVariationMs += (abs(sample - previous) - rttVariationMs) * RTT_VARIATION_ALPHA
            rttEstimateMs = previous + (sample - previous) * RTT_SMOOTHING_ALPHA
        }
        return recomputeLocked(allowRecovery = false)
    }

    /**
     * Record the time of an authenticated incoming speech frame. Inter-burst
     * gaps are excluded; only cadence within a continuous speech burst counts.
     */
    @Synchronized
    fun observeAudioArrival(nowNanos: Long): ConnectionQuality {
        val previous = lastAudioArrivalNanos
        lastAudioArrivalNanos = nowNanos
        if (previous <= 0L || nowNanos <= previous) return snapshotLocked()
        val intervalMs = (nowNanos - previous) / NANOS_PER_MILLISECOND
        if (intervalMs !in 1.0..MAX_SPEECH_BURST_GAP_MS) return snapshotLocked()

        val deviation = abs(intervalMs - EXPECTED_FRAME_INTERVAL_MS)
        val old = receiveJitterMs ?: 0.0
        receiveJitterMs = old + (deviation - old) * JITTER_SMOOTHING_ALPHA
        return recomputeLocked(allowRecovery = false)
    }

    /**
     * Publish one bounded sender telemetry window (normally 50 speech frames).
     * Queue age is measured from enqueue to send completion; send duration is
     * the transport write time amortized across a coalesced batch.
     */
    @Synchronized
    fun observeSendWindow(
        queueAverageMs: Double,
        queueMaxMs: Double,
        sendAverageMs: Double,
        sendMaxMs: Double,
        droppedFrames: Long,
    ): ConnectionQuality {
        hasSendWindow = true
        sendQueueAverageMs = queueAverageMs.coerceAtLeast(0.0)
        sendQueueMaxMs = queueMaxMs.coerceAtLeast(0.0)
        sendDurationAverageMs = sendAverageMs.coerceAtLeast(0.0)
        sendDurationMaxMs = sendMaxMs.coerceAtLeast(0.0)
        recentDroppedFrames = droppedFrames.coerceAtLeast(0L)

        val result = recomputeLocked(allowRecovery = true)
        // Playback underruns are consumed once per sender window. A one-off
        // HAL scheduling hiccup therefore cannot hold the link in a degraded
        // profile indefinitely.
        underrunsSinceWindow = 0
        return result
    }

    /** AudioTrack reports a cumulative count for the active playback track. */
    @Synchronized
    fun observePlaybackUnderruns(newUnderruns: Int): ConnectionQuality {
        underrunsSinceWindow += newUnderruns.coerceAtLeast(0)
        return recomputeLocked(allowRecovery = false)
    }

    @Synchronized
    fun snapshot(): ConnectionQuality = snapshotLocked()

    private fun recomputeLocked(allowRecovery: Boolean): ConnectionQuality {
        val rtt = rttEstimateMs
        // Use the worse of receive-cadence variation and RTT variation for
        // adaptation decisions, but expose receive jitter alone to the UI.
        val receiveVariation = receiveJitterMs
        val rttVariation = if (rtt != null) rttVariationMs else null
        val linkVariationMs = when {
            receiveVariation == null -> rttVariation
            rttVariation == null -> receiveVariation
            else -> maxOf(receiveVariation, rttVariation)
        }

        val severe = (rtt != null && rtt >= SEVERE_RTT_MS) ||
            (linkVariationMs != null && linkVariationMs >= SEVERE_JITTER_MS) ||
            sendQueueAverageMs >= SEVERE_QUEUE_AVERAGE_MS ||
            sendQueueMaxMs >= SEVERE_QUEUE_MAX_MS ||
            sendDurationAverageMs >= SEVERE_SEND_AVERAGE_MS ||
            sendDurationMaxMs >= SEVERE_SEND_MAX_MS ||
            recentDroppedFrames >= SEVERE_DROPPED_FRAMES ||
            underrunsSinceWindow >= SEVERE_UNDERRUNS

        val moderate = !severe && (
            (rtt != null && rtt >= MODERATE_RTT_MS) ||
                (linkVariationMs != null && linkVariationMs >= MODERATE_JITTER_MS) ||
                sendQueueAverageMs >= MODERATE_QUEUE_AVERAGE_MS ||
                sendQueueMaxMs >= MODERATE_QUEUE_MAX_MS ||
                sendDurationAverageMs >= MODERATE_SEND_AVERAGE_MS ||
                sendDurationMaxMs >= MODERATE_SEND_MAX_MS ||
                recentDroppedFrames > 0L ||
                underrunsSinceWindow > 0
            )

        val now = nowMs()
        when {
            severe -> {
                adaptationSeverity = 2
                healthyWindows = 0
                applyProfileLocked(
                    bitrate = SEVERE_BITRATE_BPS,
                    lossPercent = SEVERE_PACKET_LOSS_PERCENT,
                    targetFrames = SEVERE_JITTER_TARGET_FRAMES,
                    waitMs = SEVERE_JITTER_WAIT_MS,
                    now = now,
                )
            }
            moderate -> {
                healthyWindows = 0
                // A severe profile is not relaxed by one merely-moderate
                // sample. This hysteresis protects speech through fading links.
                if (adaptationSeverity < 2) {
                    adaptationSeverity = 1
                    applyProfileLocked(
                        bitrate = MODERATE_BITRATE_BPS,
                        lossPercent = MODERATE_PACKET_LOSS_PERCENT,
                        targetFrames = MODERATE_JITTER_TARGET_FRAMES,
                        waitMs = MODERATE_JITTER_WAIT_MS,
                        now = now,
                    )
                }
            }
            allowRecovery -> {
                healthyWindows++
                if (healthyWindows >= HEALTHY_WINDOWS_TO_RECOVER &&
                    now - lastProfileChangeMs >= PROFILE_CHANGE_COOLDOWN_MS
                ) {
                    val nextBitrate = (bitrateBps + BITRATE_RECOVERY_STEP_BPS)
                        .coerceAtMost(ConnectionQuality.DEFAULT_BITRATE_BPS)
                    // Severe -> moderate -> healthy. Bitrate rises in 4 kbps
                    // steps; FEC hint and jitter protection change only at
                    // these confirmed recovery stages, never on a single dip.
                    adaptationSeverity = when {
                        // Keep the severe FEC/jitter protection while bitrate
                        // climbs from 16 to 20 kbps. Only after reaching the
                        // moderate 24 kbps stage may protection be relaxed.
                        adaptationSeverity >= 2 && nextBitrate < MODERATE_BITRATE_BPS -> 2
                        adaptationSeverity >= 2 -> 1
                        adaptationSeverity == 1 -> 0
                        else -> 0
                    }
                    val lossPercent = when (adaptationSeverity) {
                        2 -> SEVERE_PACKET_LOSS_PERCENT
                        1 -> MODERATE_PACKET_LOSS_PERCENT
                        else -> HEALTHY_PACKET_LOSS_PERCENT
                    }
                    val targetFrames = when (adaptationSeverity) {
                        2 -> SEVERE_JITTER_TARGET_FRAMES
                        1 -> MODERATE_JITTER_TARGET_FRAMES
                        else -> ConnectionQuality.DEFAULT_JITTER_TARGET_FRAMES
                    }
                    val waitMs = when (adaptationSeverity) {
                        2 -> SEVERE_JITTER_WAIT_MS
                        1 -> MODERATE_JITTER_WAIT_MS
                        else -> ConnectionQuality.DEFAULT_JITTER_WAIT_MS
                    }
                    applyProfileLocked(
                        bitrate = nextBitrate,
                        lossPercent = lossPercent,
                        targetFrames = targetFrames,
                        waitMs = waitMs,
                        now = now,
                    )
                    healthyWindows = 0
                }
            }
        }

        val hasMeasurements = rtt != null || linkVariationMs != null || hasSendWindow || underrunsSinceWindow > 0
        qualityLevel = when {
            !hasMeasurements -> ConnectionQualityLevel.MEASURING
            severe -> ConnectionQualityLevel.POOR
            moderate -> ConnectionQualityLevel.FAIR
            rtt != null && rtt <= EXCELLENT_RTT_MS &&
                (linkVariationMs == null || linkVariationMs <= EXCELLENT_JITTER_MS) &&
                sendQueueAverageMs <= EXCELLENT_QUEUE_MS &&
                recentDroppedFrames == 0L && underrunsSinceWindow == 0 ->
                ConnectionQualityLevel.EXCELLENT
            else -> ConnectionQualityLevel.GOOD
        }

        return ConnectionQuality(
            level = qualityLevel,
            roundTripMs = rtt?.roundToInt(),
            jitterMs = receiveJitterMs?.roundToInt(),
            bitrateBps = bitrateBps,
            expectedPacketLossPercent = packetLossPercent,
            jitterTargetFrames = jitterTargetFrames,
            jitterWaitMs = jitterWaitMs,
        )
    }

    private fun applyProfileLocked(
        bitrate: Int,
        lossPercent: Int,
        targetFrames: Int,
        waitMs: Long,
        now: Long,
    ) {
        val changed = bitrateBps != bitrate ||
            packetLossPercent != lossPercent ||
            jitterTargetFrames != targetFrames ||
            jitterWaitMs != waitMs
        bitrateBps = bitrate
        packetLossPercent = lossPercent
        jitterTargetFrames = targetFrames
        jitterWaitMs = waitMs
        if (changed) lastProfileChangeMs = now
    }

    private fun snapshotLocked(): ConnectionQuality = ConnectionQuality(
        level = qualityLevel,
        roundTripMs = rttEstimateMs?.roundToInt(),
        jitterMs = receiveJitterMs?.roundToInt(),
        bitrateBps = bitrateBps,
        expectedPacketLossPercent = packetLossPercent,
        jitterTargetFrames = jitterTargetFrames,
        jitterWaitMs = jitterWaitMs,
    )

    private companion object {
        const val NANOS_PER_MILLISECOND = 1_000_000.0
        const val EXPECTED_FRAME_INTERVAL_MS = 20.0
        const val MAX_SPEECH_BURST_GAP_MS = 250.0
        const val MAX_VALID_RTT_MS = 10_000L
        const val RTT_SMOOTHING_ALPHA = 0.125
        const val RTT_VARIATION_ALPHA = 0.25
        const val JITTER_SMOOTHING_ALPHA = 0.0625

        const val EXCELLENT_RTT_MS = 90.0
        const val MODERATE_RTT_MS = 240.0
        const val SEVERE_RTT_MS = 500.0
        const val EXCELLENT_JITTER_MS = 8.0
        const val MODERATE_JITTER_MS = 18.0
        const val SEVERE_JITTER_MS = 40.0
        const val EXCELLENT_QUEUE_MS = 25.0
        const val MODERATE_QUEUE_AVERAGE_MS = 45.0
        const val MODERATE_QUEUE_MAX_MS = 120.0
        const val SEVERE_QUEUE_AVERAGE_MS = 100.0
        const val SEVERE_QUEUE_MAX_MS = 250.0
        const val MODERATE_SEND_AVERAGE_MS = 25.0
        const val MODERATE_SEND_MAX_MS = 60.0
        const val SEVERE_SEND_AVERAGE_MS = 55.0
        const val SEVERE_SEND_MAX_MS = 100.0
        const val SEVERE_DROPPED_FRAMES = 3L
        const val SEVERE_UNDERRUNS = 3

        const val SEVERE_BITRATE_BPS = 16_000
        const val MODERATE_BITRATE_BPS = 24_000
        const val BITRATE_RECOVERY_STEP_BPS = 4_000
        const val HEALTHY_WINDOWS_TO_RECOVER = 3
        const val PROFILE_CHANGE_COOLDOWN_MS = 5_000L
        const val SEVERE_PACKET_LOSS_PERCENT = 35
        const val MODERATE_PACKET_LOSS_PERCENT = 22
        const val HEALTHY_PACKET_LOSS_PERCENT = 15
        const val SEVERE_JITTER_TARGET_FRAMES = 5
        const val MODERATE_JITTER_TARGET_FRAMES = 4
        const val SEVERE_JITTER_WAIT_MS = 80L
        const val MODERATE_JITTER_WAIT_MS = 60L
    }
}
