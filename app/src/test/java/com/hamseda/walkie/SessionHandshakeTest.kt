package com.hamseda.walkie

import com.hamseda.walkie.crypto.MemoryPeerIdentityStore
import com.hamseda.walkie.crypto.PeerIdentityEncoding
import com.hamseda.walkie.crypto.PeerIdentityStore
import com.hamseda.walkie.proto.Frame
import com.hamseda.walkie.proto.MessageType
import com.hamseda.walkie.proto.Protocol
import com.hamseda.walkie.session.FloorController
import com.hamseda.walkie.session.SessionManager
import com.hamseda.walkie.transport.PeerDevice
import com.hamseda.walkie.transport.TransportType
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.util.Collections
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import org.junit.Test

/**
 * End-to-end session tests over the in-memory loopback transport pair:
 * handshake, SAS confirmation, floor control, and live audio frames —
 * plus MITM and mismatch rejection.
 */
class SessionHandshakeTest {

    private data class Rig(
        val a: SessionManager,
        val b: SessionManager,
        val audioA: FakeAudioPipeline,
        val audioB: FakeAudioPipeline,
        val ta: LoopbackTransport,
        val tb: LoopbackTransport,
        val scopeA: CoroutineScope,
        val scopeB: CoroutineScope,
    )

    private fun newRig(
        interceptA: ((ByteArray) -> ByteArray)? = null,
        interceptB: ((ByteArray) -> ByteArray)? = null,
        dispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
        storeA: PeerIdentityStore = MemoryPeerIdentityStore(),
        storeB: PeerIdentityStore = MemoryPeerIdentityStore(),
    ): Rig {
        val (ta, tb) = LoopbackTransport.pair(interceptA, interceptB)
        val scopeA = CoroutineScope(SupervisorJob() + dispatcher)
        val scopeB = CoroutineScope(SupervisorJob() + dispatcher)
        val audioA = FakeAudioPipeline()
        val audioB = FakeAudioPipeline()
        return Rig(
            SessionManager(scopeA, audioA, peerIdentityStore = storeA),
            SessionManager(scopeB, audioB, peerIdentityStore = storeB),
            audioA, audioB, ta, tb, scopeA, scopeB,
        )
    }

    private fun Rig.start() {
        // Mirror real usage: the waiting phone attaches its inbound frame
        // collector before the initiator can send HELLO on the new socket.
        b.acceptIncoming(tb)
        a.startOutgoing(ta, PeerDevice("b", "B", TransportType.WIFI_DIRECT))
    }

    private fun Rig.close() {
        a.close(); b.close()
        scopeA.cancel(); scopeB.cancel()
    }

    private fun Rig.await(
        what: String,
        timeoutMs: Long = RIG_AWAIT_TIMEOUT_MS,
        cond: () -> Boolean,
    ) {
        val start = System.currentTimeMillis()
        val end = start + timeoutMs
        while (!cond()) {
            val now = System.currentTimeMillis()
            if (now > end) {
                throw AssertionError(
                    "timeout: $what (waited ${now - start}ms of ${timeoutMs}ms budget)",
                )
            }
            Thread.sleep(10)
        }
    }

    companion object {
        /**
         * Budget for [await]. Aligned with the production handshake timeout:
         * on a heavily-loaded CI runner the handshake awaits can exceed 8s
         * with perfectly correct code. Overridable via HSEDA_TEST_AWAIT_MS
         * for constrained runners, hard-capped at 120s: a typo'd override
         * (e.g. 3000000) must never mask a genuine deadlock by hanging the
         * suite for minutes.
         */
        val RIG_AWAIT_TIMEOUT_MS: Long =
            System.getenv("HSEDA_TEST_AWAIT_MS")?.toLongOrNull()?.takeIf { it > 0 }
                ?.coerceAtMost(120_000L)
                ?: 30_000L
    }

    @Test
    fun `key exchange before HELLO is rejected`() {
        val wrongOrder = newRig(interceptB = { bytes ->
            val frame = Frame.decode(bytes)
            if (frame.type == MessageType.HELLO) {
                frame.copy(type = MessageType.KEY_EXCHANGE).encode()
            } else {
                bytes
            }
        })
        wrongOrder.start()
        wrongOrder.await("KEY_EXCHANGE before HELLO rejected") {
            wrongOrder.a.phase.value == SessionManager.Phase.IDLE &&
                wrongOrder.a.error.value == SessionManager.SessionError.PROTOCOL_ERROR
        }
        wrongOrder.close()
    }

    @Test
    fun `first HELLO is handled before transport reports CONNECTED`() {
        val rig = newRig()
        // Model the socket-reader race: the initiator can send a valid HELLO
        // while the waiting transport still reports AUTHENTICATING.
        rig.tb.deferConnectedStateUntilFirstInbound = true
        rig.start()
        rig.await("both peers complete HELLO/key exchange despite delayed CONNECTED") {
            rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                rig.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
        }
        assertEquals(rig.a.sasCode.value, rig.b.sasCode.value)
        rig.close()
    }

    @Test
    fun `handshake startup and first HELLO stay ordered under dispatcher races`() {
        // The real app's state collector and socket reader run on dispatcher
        // threads concurrently. Stress that boundary and assert the local
        // HELLO always enters the wire before the resulting KEY_EXCHANGE.
        repeat(12) { attempt ->
            val outboundB = Collections.synchronizedList(mutableListOf<Byte>())
            val rig = newRig(
                interceptB = { bytes ->
                    outboundB.add(Frame.decode(bytes).type)
                    bytes
                },
                dispatcher = Dispatchers.Default,
            )
            try {
                rig.start()
                rig.await("concurrent handshake attempt $attempt", timeoutMs = 5_000) {
                    rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                        rig.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
                }
                val sent = synchronized(outboundB) { outboundB.toList() }
                val helloIndex = sent.indexOf(MessageType.HELLO)
                val commitIndex = sent.indexOf(MessageType.KEY_COMMIT)
                val exchangeIndex = sent.indexOf(MessageType.KEY_EXCHANGE)
                assertTrue("attempt $attempt: HELLO must be sent", helloIndex >= 0)
                assertTrue("attempt $attempt: KEY_COMMIT must be sent", commitIndex >= 0)
                assertTrue("attempt $attempt: KEY_EXCHANGE must be sent", exchangeIndex >= 0)
                assertTrue(
                    "attempt $attempt: HELLO must precede KEY_COMMIT; sent=$sent",
                    helloIndex < commitIndex,
                )
                assertTrue(
                    "attempt $attempt: commitment must precede reveal; sent=$sent",
                    commitIndex < exchangeIndex,
                )
            } finally {
                rig.close()
            }
        }
    }

    @Test
    fun `unsupported HELLO codec is rejected`() {
        val badCodec = newRig(interceptB = { bytes ->
            val frame = Frame.decode(bytes)
            if (frame.type == MessageType.HELLO && frame.payload.size == 2) {
                frame.copy(payload = frame.payload.copyOf().apply { this[1] = 0x7F.toByte() }).encode()
            } else {
                bytes
            }
        })
        badCodec.start()
        badCodec.await("unsupported HELLO codec rejected") {
            badCodec.a.phase.value == SessionManager.Phase.IDLE &&
                badCodec.a.error.value == SessionManager.SessionError.PROTOCOL_ERROR
        }
        badCodec.close()
    }

    @Test
    fun `full handshake reaches IN_SESSION with matching SAS`() {
        val rig = newRig()
        rig.start()
        rig.await("sas phase") {
            rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                rig.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
        }
        val sasA = rig.a.sasCode.value
        val sasB = rig.b.sasCode.value
        assertNotNull(sasA)
        assertEquals(sasA, sasB)
        assertEquals(6, sasA!!.length)

        rig.a.confirmSas(true)
        rig.b.confirmSas(true)
        rig.await("in session") {
            rig.a.phase.value == SessionManager.Phase.IN_SESSION &&
                rig.b.phase.value == SessionManager.Phase.IN_SESSION
        }
        // Playback path is armed on both sides.
        assertNotNull(rig.audioA.playbackBuffer)
        assertNotNull(rig.audioB.playbackBuffer)
        rig.close()
    }


    @Test
    fun `concurrent SAS confirmations initialize playback exactly once`() {
        val rig = newRig(dispatcher = Dispatchers.Default)
        try {
            rig.start()
            rig.await("both endpoints waiting for SAS") {
                rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                    rig.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
            }

            // Compete the UI confirmation calls with each other on both managers.
            // Peer SAS_CONFIRM frames arrive on the inbound-reader dispatcher at
            // the same time, exercising the same enterSession race as real devices.
            val start = CountDownLatch(1)
            val workers = listOf(
                thread { start.await(); rig.a.confirmSas(true) },
                thread { start.await(); rig.a.confirmSas(true) },
                thread { start.await(); rig.b.confirmSas(true) },
                thread { start.await(); rig.b.confirmSas(true) },
            )
            start.countDown()
            workers.forEach { it.join() }

            rig.await("both endpoints in session") {
                rig.a.phase.value == SessionManager.Phase.IN_SESSION &&
                    rig.b.phase.value == SessionManager.Phase.IN_SESSION
            }
            assertEquals(1, rig.audioA.playbackStartCalls.get())
            assertEquals(1, rig.audioB.playbackStartCalls.get())
        } finally {
            rig.close()
        }
    }

    @Test
    fun `ptt grants floor and audio frames reach the peer`() {
        val rig = newRig()
        rig.start()
        rig.await("sas phase") {
            rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
        }
        rig.a.confirmSas(true)
        rig.b.confirmSas(true)
        rig.await("in session") {
            rig.a.phase.value == SessionManager.Phase.IN_SESSION &&
                rig.b.phase.value == SessionManager.Phase.IN_SESSION
        }

        rig.a.setPttPressed(true)
        rig.await("transmitting") { rig.audioA.isCapturing }
        rig.await("peer holds floor") {
            rig.b.floorHolder.value == FloorController.Holder.PEER
        }

        // Drive three encoded frames through A's capture callback.
        // Session/framing tests treat encoded audio as opaque bytes. Native Opus
        // encode/decode behavior is tested on Android in OpusCodecInstrumentedTest.
        val encoded = ByteArray(48) { (it * 17 + 3).toByte() }
        repeat(3) { rig.audioA.onFrame?.invoke(encoded, 0.5f) }
        rig.await("audio arrived") {
            (rig.audioB.playbackBuffer?.bufferedFrames() ?: 0) >= 1
        }

        rig.a.setPttPressed(false)
        rig.await("capture stopped") { !rig.audioA.isCapturing }
        rig.await("floor free") {
            rig.b.floorHolder.value == FloorController.Holder.NONE
        }
        rig.close()
    }

    @Test
    fun `sas mismatch aborts the session`() {
        val rig = newRig()
        rig.start()
        rig.await("sas phase") {
            rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
        }
        rig.a.confirmSas(false) // codes differ!
        rig.await("a aborted") {
            rig.a.phase.value == SessionManager.Phase.IDLE &&
                rig.a.error.value == SessionManager.SessionError.AUTH_MISMATCH
        }
        rig.close()
    }

    @Test
    fun `mitm cannot alter a revealed key share after commitment`() {
        // Mutate A's revealed nonce in transit without changing A's commitment.
        // B must reject the reveal before deriving keys or displaying a SAS.
        val tamper: (ByteArray) -> ByteArray = { bytes ->
            val frame = Frame.decode(bytes)
            if (frame.type == MessageType.KEY_EXCHANGE) {
                val payload = frame.payload.copyOf()
                val pubLen = ((payload[0].toInt() and 0xFF) shl 8) or
                    (payload[1].toInt() and 0xFF)
                val nonceAt = 2 + pubLen
                if (pubLen > 0 && nonceAt < payload.size) {
                    payload[nonceAt] = (payload[nonceAt].toInt() xor 0xFF).toByte()
                    frame.copy(payload = payload).encode()
                } else bytes
            } else bytes
        }
        val rig = newRig(interceptA = tamper)
        rig.start()
        // Unauthenticated commitment mismatch on the incoming side: the
        // attempt is rejected but the listen intent survives — B
        // re-listens (bounded) instead of going IDLE.
        rig.await("receiver rejects uncommitted change and re-listens") {
            rig.b.phase.value == SessionManager.Phase.CONNECTING_TRANSPORT &&
                rig.b.role.value == SessionManager.Role.INCOMING &&
                rig.tb.listenCount.get() >= 2
        }
        assertNull(rig.b.sasCode.value)
        assertTrue(rig.a.phase.value != SessionManager.Phase.IN_SESSION)
        assertTrue(rig.b.phase.value != SessionManager.Phase.IN_SESSION)
        rig.close()
    }

    @Test
    fun `abrupt transport loss ends the session`() {
        val rig = newRig()
        rig.start()
        rig.await("sas phase") {
            rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
        }
        rig.a.confirmSas(true)
        rig.b.confirmSas(true)
        rig.await("in session") {
            rig.a.phase.value == SessionManager.Phase.IN_SESSION
        }
        // Simulate the radio dropping mid-call.
        kotlinx.coroutines.runBlocking { rig.ta.disconnect() }
        rig.await("session torn down") {
            rig.a.phase.value == SessionManager.Phase.IDLE &&
                rig.a.error.value == SessionManager.SessionError.TRANSPORT_LOST
        }
        assertNull(rig.audioA.playbackBuffer)
        rig.close()
    }

    @Test
    fun `replayed wire frames are rejected end-to-end`() {
        var lastAudioWire: ByteArray? = null
        val rig = newRig(interceptA = { bytes ->
            if (decodeType(bytes) == MessageType.AUDIO) lastAudioWire = bytes.copyOf()
            bytes
        })
        rig.start()
        rig.await("sas phase") {
            rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
        }
        rig.a.confirmSas(true)
        rig.b.confirmSas(true)
        rig.await("in session") {
            rig.a.phase.value == SessionManager.Phase.IN_SESSION &&
                rig.b.phase.value == SessionManager.Phase.IN_SESSION
        }
        rig.a.setPttPressed(true)
        rig.await("transmitting") { rig.audioA.isCapturing }
        // The session security test does not exercise audio compression itself.
        val encoded = ByteArray(48) { (it * 17 + 3).toByte() }
        rig.audioA.onFrame?.invoke(encoded, 0.5f)
        rig.await("wire frame captured") { lastAudioWire != null }

        val failuresBefore = rig.b.authFailures.value
        // Attacker replays the exact wire bytes: B's replay window must drop it.
        kotlinx.coroutines.runBlocking { rig.ta.sendFrame(lastAudioWire!!) }
        rig.await("replay rejected") { rig.b.authFailures.value > failuresBefore }
        // ...and the session is unaffected.
        assertEquals(SessionManager.Phase.IN_SESSION, rig.b.phase.value)
        rig.close()
    }
    @Test
    fun `session can restart on same managers after teardown`() {
        // Generation guards must invalidate the old attempt's collectors/
        // sender without breaking a fresh attempt on the same managers:
        // end one session, then run a second handshake to IN_SESSION.
        val rig = newRig()
        try {
            rig.start()
            rig.await("first sas phase") {
                rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                    rig.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
            }
            rig.a.confirmSas(true)
            rig.b.confirmSas(true)
            rig.await("first session established") {
                rig.a.phase.value == SessionManager.Phase.IN_SESSION &&
                    rig.b.phase.value == SessionManager.Phase.IN_SESSION
            }
            rig.a.endSession()
            rig.await("both back to idle") {
                rig.a.phase.value == SessionManager.Phase.IDLE &&
                    rig.b.phase.value == SessionManager.Phase.IDLE
            }

            val (ta2, tb2) = LoopbackTransport.pair()
            rig.b.acceptIncoming(tb2)
            rig.a.startOutgoing(ta2, PeerDevice("b", "B", TransportType.WIFI_DIRECT))
            // Identities were pinned in the first session, so SAS is skipped.
            rig.await("second session established") {
                rig.a.phase.value == SessionManager.Phase.IN_SESSION &&
                    rig.b.phase.value == SessionManager.Phase.IN_SESSION
            }
            // Floor control still works on the restarted session.
            rig.b.setPttPressed(true)
            rig.await("peer holds floor after restart") {
                rig.a.floorHolder.value == FloorController.Holder.PEER
            }
            rig.b.setPttPressed(false)
            rig.await("floor free after restart") {
                rig.a.floorHolder.value == FloorController.Holder.NONE
            }
        } finally {
            rig.close()
        }
    }

    @Test
    fun tamperingWithSignedIdentityProofIsRejectedBeforeSas() {
        val tamperSignature: (ByteArray) -> ByteArray = { bytes ->
            val frame = Frame.decode(bytes)
            if (frame.type == MessageType.KEY_EXCHANGE && frame.payload.isNotEmpty()) {
                val payload = frame.payload.copyOf()
                payload[payload.lastIndex] = (payload.last().toInt() xor 0x01).toByte()
                frame.copy(payload = payload).encode()
            } else bytes
        }
        val rig = newRig(interceptA = tamperSignature)
        try {
            rig.start()
            rig.await("altered identity signature rejected and re-listens") {
                rig.b.phase.value == SessionManager.Phase.CONNECTING_TRANSPORT &&
                    rig.b.role.value == SessionManager.Role.INCOMING &&
                    rig.tb.listenCount.get() >= 2
            }
            assertNull(rig.b.sasCode.value)
            assertTrue(rig.a.phase.value != SessionManager.Phase.IN_SESSION)
            assertTrue(rig.b.phase.value != SessionManager.Phase.IN_SESSION)
        } finally {
            rig.close()
        }
    }

    @Test
    fun tofuPinsAfterFirstSasConfirmationAndSkipsSasForKnownPeers() {
        val storeA = MemoryPeerIdentityStore()
        val storeB = MemoryPeerIdentityStore()
        val first = newRig(storeA = storeA, storeB = storeB)
        try {
            first.start()
            first.await("first-contact SAS") {
                first.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                    first.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
            }
            assertNotNull(first.a.sasCode.value)
            assertEquals(first.a.sasCode.value, first.b.sasCode.value)
            assertNull(storeA.trustedPublicKey(storeB.localIdentityId()))
            assertNull(storeB.trustedPublicKey(storeA.localIdentityId()))
            first.a.confirmSas(true)
            first.b.confirmSas(true)
            first.await("first session established") {
                first.a.phase.value == SessionManager.Phase.IN_SESSION &&
                    first.b.phase.value == SessionManager.Phase.IN_SESSION
            }
            val keyB = storeB.localPublicKey()
            val keyA = storeA.localPublicKey()
            assertTrue(keyB.contentEquals(storeA.trustedPublicKey(storeB.localIdentityId())!!))
            assertTrue(keyA.contentEquals(storeB.trustedPublicKey(storeA.localIdentityId())!!))
        } finally {
            first.close()
        }

        val second = newRig(storeA = storeA, storeB = storeB)
        try {
            second.start()
            second.await("trusted identities auto-authenticate") {
                second.a.phase.value == SessionManager.Phase.IN_SESSION &&
                    second.b.phase.value == SessionManager.Phase.IN_SESSION
            }
            assertNull(second.a.sasCode.value)
            assertNull(second.b.sasCode.value)
        } finally {
            second.close()
        }

        // If one device loses its peer pin, both sides must show the same
        // SAS again so the first-contact side has a value to compare.
        assertTrue(storeB.forgetPeer(PeerIdentityEncoding.toHex(storeA.localIdentityId())))
        val third = newRig(storeA = storeA, storeB = storeB)
        try {
            third.start()
            third.await("asymmetric TOFU falls back to SAS") {
                third.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                    third.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                    third.a.sasCode.value != null && third.b.sasCode.value != null
            }
            assertEquals(third.a.sasCode.value, third.b.sasCode.value)
            assertFalse(third.a.phase.value == SessionManager.Phase.IN_SESSION)
            assertFalse(third.b.phase.value == SessionManager.Phase.IN_SESSION)
            third.a.confirmSas(true)
            third.b.confirmSas(true)
            third.await("asymmetric-trust session established after SAS") {
                third.a.phase.value == SessionManager.Phase.IN_SESSION &&
                    third.b.phase.value == SessionManager.Phase.IN_SESSION
            }
        } finally {
            third.close()
        }
    }

}
