package com.hamseda.walkie.audio

/**
 * Runtime Opus complexity governor.
 *
 * Android API level is not a CPU-speed proxy. Actual decisions use measured
 * encoder-thread CPU time when the platform exposes it; wall time is the
 * fallback on devices without a usable per-thread CPU clock. Wall timing is
 * always retained for deadline diagnostics, but scheduler pre-emption alone
 * must not lower codec quality when CPU timing is available.
 *
 * The controller samples 50 consecutive 20 ms frames (one second), uses P95
 * rather than a single noisy maximum, drops complexity promptly under load,
 * and raises it slowly after sustained headroom during voiced frames.
 *
 * Clock-mode selection is probe-once with hysteresis: the first sample
 * establishes whether this device's per-thread CPU clock is usable, and
 * the mode only switches after [CLOCK_MODE_SWITCH_FRAMES] *consecutive*
 * samples disagree. A single flipped reliability flag (coarse clock,
 * transient counter failure) neither discards the partial window nor
 * pollutes it — that frame is simply not counted toward the window,
 * though it still gets the single-frame hard-pressure check. Alternating
 * flags therefore still complete a window in the established mode.
 */
internal class OpusComplexityController(
    initialComplexity: Int,
) {
    var currentComplexity: Int = initialComplexity
        private set

    private val cpuSamplesNanos = LongArray(WINDOW_FRAMES)
    private val wallSamplesNanos = LongArray(WINDOW_FRAMES)
    private var frameCount = 0
    private var activeFrames = 0
    /**
     * Established clock mode for this controller's lifetime (null until the
     * first sample probes it). Survives window resets: device clock
     * capability does not change between sessions.
     */
    private var windowUsesCpuClock: Boolean? = null
    /** Consecutive samples whose reliability flag disagrees with the mode. */
    private var oppositeClockStreak = 0
    private var pressureWindows = 0
    private var headroomWindows = 0

    init {
        require(initialComplexity in MIN_COMPLEXITY..MAX_COMPLEXITY) {
            "initial Opus complexity must be in $MIN_COMPLEXITY..$MAX_COMPLEXITY"
        }
    }

    /**
     * Adds one successful encode measurement. Returns a complete one-second
     * window and a target complexity only at the end of each 50-frame window.
     * The caller must apply the target to libopus and then call
     * [confirmAppliedComplexity].
     */
    fun observeFrame(
        cpuTimeNanos: Long,
        wallTimeNanos: Long,
        hasVoiceActivity: Boolean,
        cpuClockReliable: Boolean = true,
    ): OpusComplexityWindow? {
        require(cpuTimeNanos >= 0L) { "CPU encode time cannot be negative" }
        require(wallTimeNanos >= 0L) { "wall encode time cannot be negative" }

        // Probe-once clock mode with hysteresis (see class doc). A sample
        // whose flag disagrees with the established mode is excluded from
        // the percentile window — never mixed in, never discarding it —
        // until enough consecutive disagreements prove the clock really
        // changed state, at which point the mode switches and the partial
        // window (samples of the other metric) starts over.
        val establishedMode = windowUsesCpuClock
        val countsTowardWindow: Boolean
        if (establishedMode == null) {
            windowUsesCpuClock = cpuClockReliable
            oppositeClockStreak = 0
            countsTowardWindow = true
        } else if (establishedMode == cpuClockReliable) {
            oppositeClockStreak = 0
            countsTowardWindow = true
        } else {
            oppositeClockStreak++
            if (oppositeClockStreak >= CLOCK_MODE_SWITCH_FRAMES) {
                windowUsesCpuClock = cpuClockReliable
                oppositeClockStreak = 0
                clearWindowSamples()
                countsTowardWindow = true
            } else {
                countsTowardWindow = false
            }
        }

        val pressureMetricNanos = if (cpuClockReliable) cpuTimeNanos else wallTimeNanos
        val hardPressureNanos = if (cpuClockReliable) {
            HARD_CPU_PRESSURE_NANOS
        } else {
            HARD_WALL_PRESSURE_NANOS
        }

        // Do not wait for a full one-second P95 window if one frame has
        // already consumed at least 80% of its 20 ms real-time budget. Apply
        // an emergency reduction before the next encode to protect cadence.
        // This check uses the sample's own metric even when the frame is
        // excluded from the window by the clock-mode hysteresis above.
        if (pressureMetricNanos >= hardPressureNanos) {
            val before = currentComplexity
            val target = (before - HARD_STEP_DOWN).coerceAtLeast(MIN_COMPLEXITY)
            resetWindow()
            return OpusComplexityWindow(
                complexityBefore = before,
                recommendedComplexity = target,
                cpuMetricNanos = cpuTimeNanos.takeIf { cpuClockReliable },
                wallMetricNanos = wallTimeNanos,
                cpuClockReliable = cpuClockReliable,
                sampleCount = 1,
                activeFrames = if (hasVoiceActivity) 1 else 0,
                decision = if (target < before) {
                    "single-frame-hard-pressure-down"
                } else {
                    "single-frame-hard-pressure-at-floor"
                },
            )
        }

        // Transient clock-flag flip: not counted toward the window (see
        // hysteresis above), and the partial window is left intact.
        if (!countsTowardWindow) return null

        cpuSamplesNanos[frameCount] = cpuTimeNanos
        wallSamplesNanos[frameCount] = wallTimeNanos
        if (hasVoiceActivity) activeFrames++
        frameCount++
        if (frameCount < WINDOW_FRAMES) return null

        val cpuP95 = percentile95(cpuSamplesNanos)
        val wallP95 = percentile95(wallSamplesNanos)
        val active = activeFrames
        val before = currentComplexity
        val pressureP95Nanos = if (windowUsesCpuClock == true) cpuP95 else wallP95
        val pressureThresholdNanos = if (windowUsesCpuClock == true) {
            PRESSURE_CPU_NANOS
        } else {
            PRESSURE_WALL_NANOS
        }
        val headroomThresholdNanos = if (windowUsesCpuClock == true) {
            HEADROOM_CPU_NANOS
        } else {
            HEADROOM_WALL_NANOS
        }
        var target = before
        var decision = "hold"

        when {
            pressureP95Nanos >= pressureThresholdNanos -> {
                pressureWindows++
                headroomWindows = 0
                if (pressureWindows >= PRESSURE_WINDOWS_BEFORE_DOWNGRADE) {
                    target = (before - 1).coerceAtLeast(MIN_COMPLEXITY)
                    pressureWindows = 0
                    decision = if (target < before) "sustained-pressure-down" else "pressure-at-floor"
                } else {
                    decision = "pressure-watch"
                }
            }

            pressureP95Nanos <= headroomThresholdNanos &&
                active >= MIN_ACTIVE_FRAMES_FOR_UPGRADE -> {
                pressureWindows = 0
                if (before < MAX_COMPLEXITY) {
                    headroomWindows++
                    if (headroomWindows >= HEADROOM_WINDOWS_BEFORE_UPGRADE) {
                        target = (before + 1).coerceAtMost(MAX_COMPLEXITY)
                        headroomWindows = 0
                        decision = "sustained-headroom-up"
                    } else {
                        decision = "headroom-watch"
                    }
                } else {
                    headroomWindows = 0
                    decision = "at-maximum"
                }
            }

            else -> {
                pressureWindows = 0
                headroomWindows = 0
            }
        }

        val result = OpusComplexityWindow(
            complexityBefore = before,
            recommendedComplexity = target,
            cpuMetricNanos = cpuP95.takeIf { windowUsesCpuClock == true },
            wallMetricNanos = wallP95,
            cpuClockReliable = windowUsesCpuClock == true,
            sampleCount = WINDOW_FRAMES,
            activeFrames = active,
            decision = decision,
        )
        clearWindowSamples()
        return result
    }

    /** Call only after OPUS_SET_COMPLEXITY returned OPUS_OK. */
    fun confirmAppliedComplexity(complexity: Int) {
        require(complexity in MIN_COMPLEXITY..MAX_COMPLEXITY)
        currentComplexity = complexity
        pressureWindows = 0
        headroomWindows = 0
    }

    /** Clear timing history at session reset while preserving the learned level. */
    fun resetWindow() {
        clearWindowSamples()
        pressureWindows = 0
        headroomWindows = 0
    }

    /**
     * Clears the partial percentile window only. The established clock
     * mode deliberately survives: it describes the device, not the
     * session, and re-probing it every window is what let a single
     * flipped flag discard measurements.
     */
    private fun clearWindowSamples() {
        cpuSamplesNanos.fill(0L)
        wallSamplesNanos.fill(0L)
        frameCount = 0
        activeFrames = 0
        oppositeClockStreak = 0
    }

    private fun percentile95(samples: LongArray): Long {
        val sorted = samples.copyOf().apply { sort() }
        val index = ((sorted.size * 95 + 99) / 100 - 1).coerceIn(0, sorted.lastIndex)
        return sorted[index]
    }

    companion object {
        const val MIN_COMPLEXITY = 4
        const val MAX_COMPLEXITY = 10
        const val WINDOW_FRAMES = 50 // 1 second at 20 ms/frame.

        /**
         * Consecutive samples disagreeing with the established clock mode
         * required before the mode switches (200 ms at 20 ms/frame).
         * Shorter disagreements are treated as transient flag flips.
         */
        const val CLOCK_MODE_SWITCH_FRAMES = 10

        private const val MIN_ACTIVE_FRAMES_FOR_UPGRADE = 20
        private const val PRESSURE_WINDOWS_BEFORE_DOWNGRADE = 2
        private const val HEADROOM_WINDOWS_BEFORE_UPGRADE = 8
        private const val HARD_STEP_DOWN = 2

        // Keep encoder P95 below 30% CPU time / 50% wall time of each 20 ms frame.
        private const val PRESSURE_CPU_NANOS = 6_000_000L
        private const val PRESSURE_WALL_NANOS = 10_000_000L
        private const val HARD_CPU_PRESSURE_NANOS = 12_000_000L
        private const val HARD_WALL_PRESSURE_NANOS = 16_000_000L

        // Upgrade only when the encoder has substantial spare capacity.
        private const val HEADROOM_CPU_NANOS = 2_500_000L
        private const val HEADROOM_WALL_NANOS = 5_000_000L
    }
}

internal data class OpusComplexityWindow(
    val complexityBefore: Int,
    val recommendedComplexity: Int,
    val cpuMetricNanos: Long?,
    val wallMetricNanos: Long,
    val cpuClockReliable: Boolean,
    val sampleCount: Int,
    val activeFrames: Int,
    val decision: String,
) {
    val cpuMetricMillis: Double? get() = cpuMetricNanos?.div(1_000_000.0)
    val wallMetricMillis: Double get() = wallMetricNanos / 1_000_000.0
}

/**
 * Interprets a pair of `Debug.threadCpuTimeNanos()` readings around one
 * encode. Returns the elapsed CPU nanoseconds, or null when the platform
 * clock is unusable (negative reading = unsupported, or end before start).
 *
 * An elapsed time of exactly 0 is a *valid* sample — a fast encode on a
 * coarse-grained clock — not evidence the clock is broken. Treating 0 as
 * unreliable made the reliability flag flip frame-to-frame on such
 * devices and kept resetting the complexity window.
 */
internal fun cpuClockElapsedNanos(startedAtNanos: Long, endedAtNanos: Long): Long? =
    if (startedAtNanos >= 0L && endedAtNanos >= startedAtNanos) {
        endedAtNanos - startedAtNanos
    } else {
        null
    }
