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
    private var receiveFramesInWindow = 0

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
    /** Outbound encoder state: 0=healthy, 1=moderate, 2=severe. */
    private var adaptationSeverity = 0
    private var lastProfileChangeMs = -PROFILE_CHANGE_COOLDOWN_MS
    /** Receive playout state is independent of the local transmit encoder. */
    private var jitterSeverity = 0
    private var jitterHealthyWindows = 0
    private var lastJitterProfileChangeMs = -PROFILE_CHANGE_COOLDOWN_MS

    @Synchronized
    fun reset(): ConnectionQuality {
        rttEstimateMs = null
        rttVariationMs = 0.0
        receiveJitterMs = null
        lastAudioArrivalNanos = 0L
        receiveFramesInWindow = 0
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
        jitterSeverity = 0
        jitterHealthyWindows = 0
        lastJitterProfileChangeMs = nowMs() - PROFILE_CHANGE_COOLDOWN_MS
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
        return recomputeLocked(
            allowTransmitRecovery = false,
            allowReceiveRecovery = false,
        )
    }

    /**
     * Record the time of an authenticated incoming speech frame. Inter-burst
     * gaps are excluded; only cadence within a continuous speech burst counts.
     */
    @Synchronized
    fun observeAudioArrival(nowNanos: Long): ConnectionQuality {
        val previous = lastAudioArrivalNanos
        lastAudioArrivalNanos = nowNanos
        if (previous <= 0L || nowNanos <= previous) {
            receiveFramesInWindow = 1
            return snapshotLocked()
        }
        val intervalMs = (nowNanos - previous) / NANOS_PER_MILLISECOND
        if (intervalMs !in 1.0..MAX_SPEECH_BURST_GAP_MS) {
            // Start a fresh observation window after silence or a burst gap;
            // do not classify normal PTT pauses as jitter or recovery time.
            receiveFramesInWindow = 1
            return snapshotLocked()
        }

        val deviation = abs(intervalMs - EXPECTED_FRAME_INTERVAL_MS)
        val old = receiveJitterMs ?: 0.0
        receiveJitterMs = old + (deviation - old) * JITTER_SMOOTHING_ALPHA
        receiveFramesInWindow++
        val receiveWindowReady = receiveFramesInWindow >= RECEIVE_FRAMES_PER_WINDOW
        if (receiveWindowReady) receiveFramesInWindow = 0

        val result = recomputeLocked(
            allowTransmitRecovery = false,
            allowReceiveRecovery = receiveWindowReady,
        )
        // Playback underruns are consumed by a receive window, not a local
        // transmit window, because they belong to the playout direction.
        if (receiveWindowReady) underrunsSinceWindow = 0
        return result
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

        return recomputeLocked(
            allowTransmitRecovery = true,
            allowReceiveRecovery = false,
        )
    }

    /** AudioTrack reports a cumulative count for the active playback track. */
    @Synchronized
    fun observePlaybackUnderruns(newUnderruns: Int): ConnectionQuality {
        underrunsSinceWindow += newUnderruns.coerceAtLeast(0)
        return recomputeLocked(
            allowTransmitRecovery = false,
            allowReceiveRecovery = false,
        )
    }

    @Synchronized
    fun snapshot(): ConnectionQuality = snapshotLocked()

    private fun recomputeLocked(
        allowTransmitRecovery: Boolean,
        allowReceiveRecovery: Boolean,
    ): ConnectionQuality {
        val rtt = rttEstimateMs
        // Keep directional measurements separate:
        // - RTT variation + local sender queue/write/drop metrics drive TX Opus.
        // - incoming frame cadence + AudioTrack underruns drive the RX jitter buffer.
        // A bad peer-to-local stream must not unnecessarily lower this phone's uplink.
        val receiveVariationMs = receiveJitterMs
        val rttVariationForTxMs = if (rtt != null) rttVariationMs else null
        val overallVariationMs = when {
            receiveVariationMs == null -> rttVariationForTxMs
            rttVariationForTxMs == null -> receiveVariationMs
            else -> maxOf(receiveVariationMs, rttVariationForTxMs)
        }

        val severeTx = (rtt != null && rtt >= SEVERE_RTT_MS) ||
            (rttVariationForTxMs != null && rttVariationForTxMs >= SEVERE_JITTER_MS) ||
            sendQueueAverageMs >= SEVERE_QUEUE_AVERAGE_MS ||
            sendQueueMaxMs >= SEVERE_QUEUE_MAX_MS ||
            sendDurationAverageMs >= SEVERE_SEND_AVERAGE_MS ||
            sendDurationMaxMs >= SEVERE_SEND_MAX_MS ||
            recentDroppedFrames >= SEVERE_DROPPED_FRAMES

        val moderateTx = !severeTx && (
            (rtt != null && rtt >= MODERATE_RTT_MS) ||
                (rttVariationForTxMs != null && rttVariationForTxMs >= MODERATE_JITTER_MS) ||
                sendQueueAverageMs >= MODERATE_QUEUE_AVERAGE_MS ||
                sendQueueMaxMs >= MODERATE_QUEUE_MAX_MS ||
                sendDurationAverageMs >= MODERATE_SEND_AVERAGE_MS ||
                sendDurationMaxMs >= MODERATE_SEND_MAX_MS ||
                recentDroppedFrames > 0L
            )

        val severeRx = (receiveVariationMs != null && receiveVariationMs >= SEVERE_JITTER_MS) ||
            underrunsSinceWindow >= SEVERE_UNDERRUNS
        val moderateRx = !severeRx && (
            (receiveVariationMs != null && receiveVariationMs >= MODERATE_JITTER_MS) ||
                underrunsSinceWindow > 0
            )

        val severe = severeTx || severeRx
        val moderate = !severe && (moderateTx || moderateRx)
        val now = nowMs()

        // TX adaptation is driven only by outbound pressure and RTT. The encoder
        // is the local uplink, so receive jitter and speaker underruns are excluded.
        when {
            severeTx -> {
                adaptationSeverity = 2
                healthyWindows = 0
                applyTransmitProfileLocked(
                    bitrate = SEVERE_BITRATE_BPS,
                    lossPercent = SEVERE_PACKET_LOSS_PERCENT,
                    now = now,
                )
            }
            moderateTx -> {
                healthyWindows = 0
                // A severe profile is not relaxed by one merely-moderate sample.
                if (adaptationSeverity < 2) {
                    adaptationSeverity = 1
                    applyTransmitProfileLocked(
                        bitrate = MODERATE_BITRATE_BPS,
                        lossPercent = MODERATE_PACKET_LOSS_PERCENT,
                        now = now,
                    )
                }
            }
            allowTransmitRecovery && adaptationSeverity > 0 -> {
                healthyWindows++
                if (healthyWindows >= HEALTHY_WINDOWS_TO_RECOVER &&
                    now - lastProfileChangeMs >= PROFILE_CHANGE_COOLDOWN_MS
                ) {
                    val nextBitrate = (bitrateBps + BITRATE_RECOVERY_STEP_BPS)
                        .coerceAtMost(ConnectionQuality.DEFAULT_BITRATE_BPS)
                    // Severe -> moderate -> healthy. Keep the severe loss hint
                    // until 24 kbps, then step to the moderate hint; recover
                    // from moderate to healthy only after another stable window set.
                    adaptationSeverity = when {
                        adaptationSeverity >= 2 && nextBitrate < MODERATE_BITRATE_BPS -> 2
                        adaptationSeverity >= 2 -> 1
                        else -> 0
                    }
                    val lossPercent = when (adaptationSeverity) {
                        2 -> SEVERE_PACKET_LOSS_PERCENT
                        1 -> MODERATE_PACKET_LOSS_PERCENT
                        else -> HEALTHY_PACKET_LOSS_PERCENT
                    }
                    applyTransmitProfileLocked(
                        bitrate = nextBitrate,
                        lossPercent = lossPercent,
                        now = now,
                    )
                    healthyWindows = 0
                }
            }
            allowTransmitRecovery -> healthyWindows = 0
        }

        // RX buffer adaptation is independent. A poor incoming cadence or local
        // playback starvation increases buffering; healthy windows reduce it
        // gradually without touching the transmit Opus profile.
        when {
            severeRx -> {
                jitterSeverity = 2
                jitterHealthyWindows = 0
                applyReceiveBufferProfileLocked(jitterSeverity, now)
            }
            moderateRx -> {
                jitterHealthyWindows = 0
                if (jitterSeverity < 2) {
                    jitterSeverity = 1
                    applyReceiveBufferProfileLocked(jitterSeverity, now)
                }
            }
            allowReceiveRecovery && jitterSeverity > 0 -> {
                jitterHealthyWindows++
                if (jitterHealthyWindows >= HEALTHY_WINDOWS_TO_RECOVER &&
                    now - lastJitterProfileChangeMs >= PROFILE_CHANGE_COOLDOWN_MS
                ) {
                    jitterSeverity = (jitterSeverity - 1).coerceAtLeast(0)
                    applyReceiveBufferProfileLocked(jitterSeverity, now)
                    jitterHealthyWindows = 0
                }
            }
            allowReceiveRecovery -> jitterHealthyWindows = 0
        }

        val hasMeasurements = rtt != null || overallVariationMs != null || hasSendWindow || underrunsSinceWindow > 0
        qualityLevel = when {
            !hasMeasurements -> ConnectionQualityLevel.MEASURING
            severe -> ConnectionQualityLevel.POOR
            moderate -> ConnectionQualityLevel.FAIR
            rtt != null && rtt <= EXCELLENT_RTT_MS &&
                (overallVariationMs == null || overallVariationMs <= EXCELLENT_JITTER_MS) &&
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

    private fun applyTransmitProfileLocked(
        bitrate: Int,
        lossPercent: Int,
        now: Long,
    ) {
        val changed = bitrateBps != bitrate || packetLossPercent != lossPercent
        bitrateBps = bitrate
        packetLossPercent = lossPercent
        if (changed) lastProfileChangeMs = now
    }

    private fun applyReceiveBufferProfileLocked(severity: Int, now: Long) {
        val targetFrames = when (severity) {
            2 -> SEVERE_JITTER_TARGET_FRAMES
            1 -> MODERATE_JITTER_TARGET_FRAMES
            else -> ConnectionQuality.DEFAULT_JITTER_TARGET_FRAMES
        }
        val waitMs = when (severity) {
            2 -> SEVERE_JITTER_WAIT_MS
            1 -> MODERATE_JITTER_WAIT_MS
            else -> ConnectionQuality.DEFAULT_JITTER_WAIT_MS
        }
        val changed = jitterTargetFrames != targetFrames || jitterWaitMs != waitMs
        jitterTargetFrames = targetFrames
        jitterWaitMs = waitMs
        if (changed) lastJitterProfileChangeMs = now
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
        const val RECEIVE_FRAMES_PER_WINDOW = 50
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
