package com.hamseda.walkie.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpusComplexityControllerTest {

    @Test
    fun everySupportedApiStartsAtLibopusMaximumAndAdaptsToTheDevice() {
        listOf(26, 28, 29, 30, 31, 32, 33, 36, 37, 100).forEach { api ->
            assertEquals(10, OpusCodec.recommendedEncoderComplexity(api))
        }
        assertEquals(4, OpusComplexityController.MIN_COMPLEXITY)
        assertEquals(10, OpusComplexityController.MAX_COMPLEXITY)
    }

    @Test
    fun oneModeratePressureWindowDoesNotCauseAFlappingDowngrade() {
        val controller = OpusComplexityController(initialComplexity = 10)

        val first = feedWindow(
            controller,
            cpuMs = 7.0,
            wallMs = 9.0,
            active = true,
        )

        assertNotNull(first)
        assertEquals(10, first!!.recommendedComplexity)
        assertEquals("pressure-watch", first.decision)
        assertEquals(10, controller.currentComplexity)
    }

    @Test
    fun sustainedPressureLowersComplexityByOneWithoutResettingCodec() {
        val controller = OpusComplexityController(initialComplexity = 10)

        feedWindow(controller, cpuMs = 7.0, wallMs = 9.0, active = true)
        val second = feedWindow(controller, cpuMs = 7.0, wallMs = 9.0, active = true)!!

        assertEquals(9, second.recommendedComplexity)
        assertEquals("sustained-pressure-down", second.decision)
        controller.confirmAppliedComplexity(second.recommendedComplexity)
        assertEquals(9, controller.currentComplexity)
    }

    @Test
    fun oneFrameAboveEightyPercentOfDeadlineTriggersImmediateEmergencyDownshift() {
        val controller = OpusComplexityController(initialComplexity = 10)

        val window = controller.observeFrame(
            cpuTimeNanos = 4_000_000L,
            wallTimeNanos = 16_000_000L,
            hasVoiceActivity = true,
            cpuClockReliable = false,
        )!!

        assertEquals(10, window.complexityBefore)
        assertEquals(8, window.recommendedComplexity)
        assertNull(window.cpuMetricMillis)
        assertEquals(16.0, window.wallMetricMillis, 0.0001)
        assertEquals(1, window.sampleCount)
        assertEquals(1, window.activeFrames)
        assertFalse(window.cpuClockReliable)
        assertEquals("single-frame-hard-pressure-down", window.decision)
        controller.confirmAppliedComplexity(window.recommendedComplexity)
        assertEquals(8, controller.currentComplexity)
    }

    @Test
    fun oneFrameCpuPressureTriggersImmediateEmergencyDownshift() {
        val controller = OpusComplexityController(initialComplexity = 10)

        val window = controller.observeFrame(
            cpuTimeNanos = 12_000_000L,
            wallTimeNanos = 13_000_000L,
            hasVoiceActivity = true,
            cpuClockReliable = true,
        )!!

        assertEquals(8, window.recommendedComplexity)
        assertEquals(12.0, window.cpuMetricMillis!!, 0.0001)
        assertEquals("single-frame-hard-pressure-down", window.decision)
        assertTrue(window.cpuClockReliable)
        assertEquals(1, window.sampleCount)
    }

    @Test
    fun schedulerDelayDoesNotLowerComplexityWhenCpuClockIsReliable() {
        val controller = OpusComplexityController(initialComplexity = 10)

        val window = feedWindow(
            controller,
            cpuMs = 1.0,
            wallMs = 18.0,
            active = true,
            cpuClockReliable = true,
        )!!

        assertEquals(10, window.recommendedComplexity)
        // At complexity 10 there is no higher level to promote to, even though
        // reliable CPU timing shows headroom. The scheduler delay is ignored.
        assertEquals("at-maximum", window.decision)
    }

    @Test
    fun wallTimeFallbackIsUsedOnlyWhenCpuClockIsUnavailable() {
        val controller = OpusComplexityController(initialComplexity = 10)

        feedWindow(
            controller,
            cpuMs = 1.0,
            wallMs = 11.0,
            active = true,
            cpuClockReliable = false,
        )
        val second = feedWindow(
            controller,
            cpuMs = 1.0,
            wallMs = 11.0,
            active = true,
            cpuClockReliable = false,
        )!!

        assertEquals(9, second.recommendedComplexity)
        assertEquals("sustained-pressure-down", second.decision)
    }

    @Test
    fun sustainedHeadroomRaisesComplexityOneLevelAtATime() {
        val controller = OpusComplexityController(initialComplexity = 8)

        repeat(7) {
            val window = feedWindow(controller, cpuMs = 1.0, wallMs = 2.0, active = true)!!
            assertEquals(8, window.recommendedComplexity)
            assertEquals(8, controller.currentComplexity)
        }

        val eighth = feedWindow(controller, cpuMs = 1.0, wallMs = 2.0, active = true)!!
        assertEquals(9, eighth.recommendedComplexity)
        controller.confirmAppliedComplexity(eighth.recommendedComplexity)

        // The next level needs a fresh eight-window headroom period.
        repeat(8) {
            val window = feedWindow(controller, cpuMs = 1.0, wallMs = 2.0, active = true)!!
            if (it == 7) {
                assertEquals(10, window.recommendedComplexity)
                controller.confirmAppliedComplexity(window.recommendedComplexity)
            } else {
                assertEquals(9, window.recommendedComplexity)
            }
        }
        assertEquals(10, controller.currentComplexity)
    }

    @Test
    fun silenceDoesNotCauseAnUpgradeEvenWhenEncodeIsCheap() {
        val controller = OpusComplexityController(initialComplexity = 8)

        repeat(20) {
            val window = feedWindow(controller, cpuMs = 0.5, wallMs = 1.0, active = false)!!
            assertEquals(8, window.recommendedComplexity)
            assertEquals("hold", window.decision)
        }
    }

    @Test
    fun complexityNeverFallsBelowTheQualityFloor() {
        val controller = OpusComplexityController(initialComplexity = 8)

        repeat(2) {
            val window = controller.observeFrame(
                cpuTimeNanos = 13_000_000L,
                wallTimeNanos = 15_000_000L,
                hasVoiceActivity = true,
                cpuClockReliable = true,
            )!!
            controller.confirmAppliedComplexity(window.recommendedComplexity)
        }

        assertEquals(OpusComplexityController.MIN_COMPLEXITY, controller.currentComplexity)
        val floorWindow = controller.observeFrame(
            cpuTimeNanos = 13_000_000L,
            wallTimeNanos = 15_000_000L,
            hasVoiceActivity = true,
            cpuClockReliable = true,
        )!!
        assertEquals(OpusComplexityController.MIN_COMPLEXITY, floorWindow.recommendedComplexity)
        assertEquals("single-frame-hard-pressure-at-floor", floorWindow.decision)
    }

    @Test
    fun measurementsAreCollectedInOneSecondWindows() {
        val controller = OpusComplexityController(initialComplexity = 9)
        repeat(OpusComplexityController.WINDOW_FRAMES - 1) {
            assertNull(controller.observeFrame(1_000_000L, 2_000_000L, true))
        }
        val completed = controller.observeFrame(1_000_000L, 2_000_000L, true)
        assertNotNull(completed)
        assertEquals(50, completed!!.sampleCount)
        assertTrue(completed.cpuClockReliable)
        assertEquals(50, completed.activeFrames)
        assertTrue(completed.cpuMetricMillis!! <= 1.0)
        assertTrue(completed.wallMetricMillis <= 2.0)
    }

    @Test
    fun zeroElapsedCpuSampleIsValidNotUnreliable() {
        // Fast encode on a coarse clock: elapsed 0 must count as a real
        // (cheap) CPU sample, not flip the reliability flag.
        assertEquals(0L, cpuClockElapsedNanos(1_000L, 1_000L))
        assertEquals(5L, cpuClockElapsedNanos(1_000L, 1_005L))
        assertNull(cpuClockElapsedNanos(-1L, 1_000L)) // unsupported clock
        assertNull(cpuClockElapsedNanos(1_000L, -1L))
        assertNull(cpuClockElapsedNanos(1_005L, 1_000L)) // backwards
    }

    @Test
    fun alternatingClockFlagsStillCompleteWindowInEstablishedMode() {
        val controller = OpusComplexityController(initialComplexity = 10)
        var result: OpusComplexityWindow? = null
        // Alternate reliable/unreliable every frame. The first sample
        // establishes CPU mode; unreliable flips are excluded, never
        // discarding the window, so 50 counted samples need 99 frames
        // (the 50 reliable ones at even indices 0..98).
        for (frame in 0 until 99) {
            val reliable = frame % 2 == 0
            val window = controller.observeFrame(
                cpuTimeNanos = 1_000_000L,
                wallTimeNanos = 2_000_000L,
                hasVoiceActivity = true,
                cpuClockReliable = reliable,
            )
            if (frame < 98) {
                assertNull("window completed early at frame $frame", window)
            } else {
                result = window
            }
        }
        assertNotNull(result)
        assertEquals(50, result!!.sampleCount)
        assertTrue(result.cpuClockReliable)
        assertEquals(50, result.activeFrames)
    }

    @Test
    fun singleClockFlipDoesNotDiscardPartialWindow() {
        val controller = OpusComplexityController(initialComplexity = 10)
        repeat(OpusComplexityController.WINDOW_FRAMES - 1) {
            assertNull(controller.observeFrame(1_000_000L, 2_000_000L, true, cpuClockReliable = true))
        }
        // One flipped flag: excluded, window intact.
        assertNull(controller.observeFrame(2_000_000L, 2_000_000L, true, cpuClockReliable = false))
        val completed = controller.observeFrame(1_000_000L, 2_000_000L, true, cpuClockReliable = true)
        assertNotNull(completed)
        assertEquals(50, completed!!.sampleCount)
        assertTrue(completed.cpuClockReliable)
    }

    @Test
    fun sustainedClockFlipSwitchesModeAfterHysteresis() {
        val controller = OpusComplexityController(initialComplexity = 10)
        // Establish CPU mode.
        assertNull(controller.observeFrame(1_000_000L, 2_000_000L, true, cpuClockReliable = true))
        // Fewer than CLOCK_MODE_SWITCH_FRAMES unreliable samples: still
        // CPU mode, samples excluded, no window.
        repeat(OpusComplexityController.CLOCK_MODE_SWITCH_FRAMES - 1) {
            assertNull(
                controller.observeFrame(11_000_000L, 11_000_000L, true, cpuClockReliable = false),
            )
        }
        // The switch frame itself counts toward the new wall-mode window;
        // feed the remaining frames to complete it. Wall P95 11 ms is
        // pressure in wall mode, so this is a pressure-watch window.
        var result: OpusComplexityWindow? = null
        repeat(OpusComplexityController.WINDOW_FRAMES) {
            result = controller.observeFrame(
                cpuTimeNanos = 11_000_000L,
                wallTimeNanos = 11_000_000L,
                hasVoiceActivity = true,
                cpuClockReliable = false,
            ) ?: result
        }
        assertNotNull(result)
        assertFalse(result!!.cpuClockReliable)
        assertEquals(50, result.sampleCount)
        assertEquals("pressure-watch", result.decision)
    }

    private fun feedWindow(
        controller: OpusComplexityController,
        cpuMs: Double,
        wallMs: Double,
        active: Boolean,
        cpuClockReliable: Boolean = true,
    ): OpusComplexityWindow? {
        var result: OpusComplexityWindow? = null
        repeat(OpusComplexityController.WINDOW_FRAMES) {
            result = controller.observeFrame(
                cpuTimeNanos = (cpuMs * 1_000_000.0).toLong(),
                wallTimeNanos = (wallMs * 1_000_000.0).toLong(),
                hasVoiceActivity = active,
                cpuClockReliable = cpuClockReliable,
            )
        }
        return result
    }
}
