package com.hamseda.walkie.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Starting an already-running stream with a different codec must be
 * rejected visibly, never silently keep streaming through the old codec.
 */
class ActiveStreamIdentityTest {

    @Test
    fun notRunningStartsNew() {
        val identity = ActiveStreamIdentity()
        assertEquals(
            ActiveStreamIdentity.Decision.START_NEW,
            identity.decision(running = false, newCodec = PcmCodec(), newAux = null, auxMustMatch = true),
        )
    }

    @Test
    fun runningWithDifferentCodecIsRejected() {
        val identity = ActiveStreamIdentity()
        val active = PcmCodec()
        identity.bind(active, aux = null, generation = 1L)
        assertEquals(
            ActiveStreamIdentity.Decision.REJECT_DIFFERENT,
            identity.decision(running = true, newCodec = PcmCodec(), newAux = null, auxMustMatch = false),
        )
        assertEquals(
            ActiveStreamIdentity.Decision.REJECT_DIFFERENT,
            identity.decision(running = true, newCodec = PcmCodec(), newAux = null, auxMustMatch = true),
        )
    }

    @Test
    fun runningWithSameCodecIsIdempotentAndCaptureCallbackMaySwap() {
        val identity = ActiveStreamIdentity()
        val codec = PcmCodec()
        val firstCallback: (ByteArray, Float) -> Unit = { _, _ -> }
        val secondCallback: (ByteArray, Float) -> Unit = { _, _ -> }
        identity.bind(codec, firstCallback, generation = 3L)
        // Capture: fresh PTT lambda, same codec -> already running, swap aux.
        assertEquals(
            ActiveStreamIdentity.Decision.ALREADY_RUNNING,
            identity.decision(running = true, newCodec = codec, newAux = secondCallback, auxMustMatch = false),
        )
        identity.updateAux(secondCallback)
        assertSame(secondCallback, identity.aux)
        // Playback: same codec but a different jitter buffer is rejected.
        assertEquals(
            ActiveStreamIdentity.Decision.REJECT_DIFFERENT,
            identity.decision(running = true, newCodec = codec, newAux = JitterBuffer(), auxMustMatch = true),
        )
    }

    @Test
    fun runningWithSameCodecAndBufferIsIdempotent() {
        val identity = ActiveStreamIdentity()
        val codec = PcmCodec()
        val buffer = JitterBuffer()
        identity.bind(codec, buffer, generation = 1L)
        assertEquals(
            ActiveStreamIdentity.Decision.ALREADY_RUNNING,
            identity.decision(running = true, newCodec = codec, newAux = buffer, auxMustMatch = true),
        )
    }

    @Test
    fun zombieGenerationCannotClearReplacementIdentity() {
        val identity = ActiveStreamIdentity()
        val codec = PcmCodec()
        identity.bind(codec, aux = null, generation = 2L)
        identity.clear(generation = 1L) // zombie from the previous worker
        assertSame(codec, identity.codec)
        identity.clear(generation = 2L)
        assertNull(identity.codec)
        // Running with no bound identity is a mismatch, not a silent pass.
        assertEquals(
            ActiveStreamIdentity.Decision.REJECT_DIFFERENT,
            identity.decision(running = true, newCodec = codec, newAux = null, auxMustMatch = false),
        )
    }
}
