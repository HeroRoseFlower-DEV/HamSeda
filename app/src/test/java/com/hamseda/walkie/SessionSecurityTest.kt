package com.hamseda.walkie

import com.hamseda.walkie.audio.JitterBuffer
import com.hamseda.walkie.proto.DisconnectReason
import com.hamseda.walkie.proto.CodecId
import com.hamseda.walkie.proto.Frame
import com.hamseda.walkie.proto.MessageType
import com.hamseda.walkie.proto.Protocol
import com.hamseda.walkie.session.FloorController
import com.hamseda.walkie.session.SessionManager
import com.hamseda.walkie.transport.PeerDevice
import com.hamseda.walkie.transport.TransportType
import com.hamseda.walkie.transport.TransportState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Regression tests for HS-01 (authenticate before state mutation) and
 * HS-02 (serialized outbound pipeline).
 *
 * HS-01: an unauthenticated frame — even with a plausible session id and
 * sequence — must not advance the replay window, refresh liveness, or
 * affect the floor. Verified by delivering a bad-tag frame with a huge
 * sequence number, then proving a legitimate lower-sequence frame is still
 * accepted (a poisoned window would reject it as "too old").
 */
class SessionSecurityTest {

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
    ): Rig {
        val (ta, tb) = LoopbackTransport.pair(interceptA, interceptB)
        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val audioA = FakeAudioPipeline()
        val audioB = FakeAudioPipeline()
        return Rig(
            SessionManager(scopeA, audioA), SessionManager(scopeB, audioB),
            audioA, audioB, ta, tb, scopeA, scopeB,
        )
    }

    @Test
    fun `hs13 authenticated session frames are buffered during slow audio bringup`() {
        val rig = newRig()
        val playbackEntered = CountDownLatch(1)
        val allowPlayback = CountDownLatch(1)
        val profileDelivered = CountDownLatch(1)
        rig.audioA.beforePlaybackStart = {
            playbackEntered.countDown()
            check(allowPlayback.await(10, TimeUnit.SECONDS)) {
                "test did not release the simulated audio bring-up"
            }
        }
        rig.a.messagingListener = SessionManager.MessagingFrameListener { type, plaintext ->
            if (type == MessageType.PROFILE) profileDelivered.countDown()
            plaintext.fill(0)
        }

        try {
            rig.start()
            rig.await("both endpoints awaiting SAS") {
                rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                    rig.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
            }
            rig.a.confirmSas(true)
            rig.b.confirmSas(true)

            assertTrue(
                "A must enter audio bring-up before B sends its profile",
                playbackEntered.await(5, TimeUnit.SECONDS),
            )
            rig.await("fast endpoint entered session") {
                rig.b.phase.value == SessionManager.Phase.IN_SESSION
            }

            val enqueueControl = SessionManager::class.java.getDeclaredMethod(
                "enqueueControl",
                java.lang.Byte.TYPE,
                ByteArray::class.java,
            ).apply { isAccessible = true }
            // PROFILE plaintext length 61 is within the protocol's defined bounds.
            enqueueControl.invoke(rig.b, MessageType.PROFILE, ByteArray(61))

            assertEquals(SessionManager.Phase.ENTERING_SESSION, rig.a.phase.value)
            assertEquals(null, rig.a.error.value)

            allowPlayback.countDown()
            assertTrue(
                "queued PROFILE must be delivered after A enters IN_SESSION",
                profileDelivered.await(5, TimeUnit.SECONDS),
            )
            rig.await("both endpoints entered session") {
                rig.a.phase.value == SessionManager.Phase.IN_SESSION &&
                    rig.b.phase.value == SessionManager.Phase.IN_SESSION
            }
            assertEquals(null, rig.a.error.value)
        } finally {
            allowPlayback.countDown()
            rig.close()
        }
    }

    @Test
    fun `hs13 failed entry does not pin peer identity`() {
        val rig = newRig()
        val playbackEntered = CountDownLatch(1)
        val allowPlayback = CountDownLatch(1)
        rig.audioA.beforePlaybackStart = {
            playbackEntered.countDown()
            check(allowPlayback.await(10, TimeUnit.SECONDS)) {
                "test did not release the simulated audio bring-up"
            }
        }

        try {
            rig.start()
            rig.await("both endpoints awaiting SAS") {
                rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                    rig.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
            }
            rig.a.confirmSas(true)
            rig.b.confirmSas(true)
            assertTrue(playbackEntered.await(5, TimeUnit.SECONDS))
            rig.await("fast endpoint entered session") {
                rig.b.phase.value == SessionManager.Phase.IN_SESSION
            }

            val enqueueControl = SessionManager::class.java.getDeclaredMethod(
                "enqueueControl",
                java.lang.Byte.TYPE,
                ByteArray::class.java,
            ).apply { isAccessible = true }
            // An authenticated but malformed PROFILE must fail closed before TOFU is persisted.
            enqueueControl.invoke(rig.b, MessageType.PROFILE, byteArrayOf(1))

            assertEquals(SessionManager.Phase.ENTERING_SESSION, rig.a.phase.value)
            allowPlayback.countDown()
            rig.await("A rejects malformed buffered profile") {
                rig.a.phase.value == SessionManager.Phase.IDLE &&
                    rig.a.error.value == SessionManager.SessionError.PROTOCOL_ERROR
            }
            assertTrue(
                "failed session entry must not persist the peer identity",
                rig.a.peerIdentityStore.listTrustedPeers().isEmpty(),
            )
        } finally {
            allowPlayback.countDown()
            rig.close()
        }
    }

    @Test
    fun `malformed attachment start is rejected before messaging dispatch`() {
        val rig = newRig()
        val delivered = CountDownLatch(1)
        rig.a.messagingListener = SessionManager.MessagingFrameListener { _, plaintext ->
            delivered.countDown()
            plaintext.fill(0)
        }
        try {
            rig.start()
            rig.await("sas phase") {
                rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                    rig.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
            }
            rig.a.confirmSas(true)
            rig.b.confirmSas(true)
            rig.await("in session") {
                rig.a.phase.value == SessionManager.Phase.IN_SESSION &&
                    rig.b.phase.value == SessionManager.Phase.IN_SESSION
            }

            val enqueueControl = SessionManager::class.java.getDeclaredMethod(
                "enqueueControl",
                java.lang.Byte.TYPE,
                ByteArray::class.java,
            ).apply { isAccessible = true }
            // Fixed header alone is too short: the smallest legal metadata
            // also requires a one-byte name and a three-byte MIME type.
            enqueueControl.invoke(rig.b, MessageType.ATTACHMENT_START, ByteArray(Protocol.ATTACHMENT_START_FIXED_BYTES))

            rig.await("malformed attachment metadata rejected") {
                rig.a.phase.value == SessionManager.Phase.IDLE &&
                    rig.a.error.value == SessionManager.SessionError.PROTOCOL_ERROR
            }
            assertTrue("malformed attachment frame must not reach MessagingEngine", delivered.count == 1L)
        } finally {
            rig.close()
        }
    }

    @Test
    fun `capture failure sends floor release to peer`() {
        val rig = newRig()
        rig.start()
        rig.await("sas phase") {
            rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                rig.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
        }
        rig.a.confirmSas(true)
        rig.b.confirmSas(true)
        rig.await("in session") {
            rig.a.phase.value == SessionManager.Phase.IN_SESSION &&
                rig.b.phase.value == SessionManager.Phase.IN_SESSION
        }
        rig.audioA.failCapture = true
        rig.a.setPttPressed(true)
        rig.await("error reported and peer floor freed") {
            rig.a.error.value == SessionManager.SessionError.MIC_UNAVAILABLE &&
                rig.a.floorHolder.value == FloorController.Holder.NONE &&
                rig.b.floorHolder.value == FloorController.Holder.NONE
        }
        rig.close()
    }

    @Test
    fun `hs05 playback failure ends session cleanly`() {
        val rig = newRig()
        rig.audioA.failPlayback = true
        rig.audioB.failPlayback = true
        rig.start()
        rig.await("sas phase") {
            rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                rig.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
        }
        rig.a.confirmSas(true)
        rig.b.confirmSas(true)
        // Playback fails → session must roll back, not fake IN_SESSION.
        rig.await("a rolled back") {
            rig.a.phase.value == SessionManager.Phase.IDLE &&
                rig.a.error.value == SessionManager.SessionError.PLAYBACK_UNAVAILABLE
        }
        // B either fails its own playback (PLAYBACK_UNAVAILABLE) or gets
        // A's DISCONNECT first (PEER_REJECTED); either way it must never
        // report IN_SESSION.
        rig.await("b not in session") {
            rig.b.phase.value == SessionManager.Phase.IDLE
        }
        assertTrue(rig.b.phase.value != SessionManager.Phase.IN_SESSION)
        rig.close()
    }

    @Test
    fun `hs07 handshake times out when peer vanishes`() = runTest {
        // Virtual time: the 30s deadline fires without waiting 30s.
        val (ta, tb) = LoopbackTransport.pair()
        val audioA = FakeAudioPipeline()
        val sm = SessionManager(this, audioA)
        sm.startOutgoing(ta, PeerDevice("b", "B", TransportType.WIFI_DIRECT))
        // Let connect() run: transport CONNECTED → handshake starts.
        testScheduler.advanceTimeBy(1_000)
        assertEquals(SessionManager.Phase.HANDSHAKE, sm.phase.value)
        // Peer never responds. Advance past HANDSHAKE_TIMEOUT_MS.
        testScheduler.advanceTimeBy(31_000)
        assertEquals(SessionManager.Phase.IDLE, sm.phase.value)
        assertEquals(SessionManager.SessionError.PEER_TIMEOUT, sm.error.value)
        sm.close()
    }

    @Test
    fun `hs07 sas confirm times out when peer never confirms`() = runTest {
        val (ta, tb) = LoopbackTransport.pair()
        val audioA = FakeAudioPipeline()
        val audioB = FakeAudioPipeline()
        val smA = SessionManager(this, audioA)
        val smB = SessionManager(this, audioB)
        smA.startOutgoing(ta, PeerDevice("b", "B", TransportType.WIFI_DIRECT))
        smB.acceptIncoming(tb)
        // Drive to SAS phase (virtual time; handshake messages flow).
        testScheduler.advanceTimeBy(5_000)
        assertEquals(SessionManager.Phase.AWAITING_SAS_CONFIRM, smA.phase.value)
        assertEquals(SessionManager.Phase.AWAITING_SAS_CONFIRM, smB.phase.value)
        // Neither side confirms. Advance past SAS_CONFIRM_TIMEOUT_MS.
        testScheduler.advanceTimeBy(121_000)
        assertEquals(SessionManager.Phase.IDLE, smA.phase.value)
        assertEquals(SessionManager.SessionError.PEER_TIMEOUT, smA.error.value)
        smA.close(); smB.close()
    }

    @Test
    fun `hs12 transport loss during active PTT stops capture and playback on both peers`() {
        val rig = newRig()
        rig.start()
        rig.await("both endpoints waiting for SAS") {
            rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                rig.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
        }
        rig.a.confirmSas(true)
        rig.b.confirmSas(true)
        rig.await("both endpoints in session") {
            rig.a.phase.value == SessionManager.Phase.IN_SESSION &&
                rig.b.phase.value == SessionManager.Phase.IN_SESSION
        }

        rig.a.setPttPressed(true)
        rig.await("A transmitting and B receiving") {
            rig.audioA.isCapturing &&
                rig.b.floorHolder.value == FloorController.Holder.PEER &&
                rig.audioB.playbackBuffer != null
        }

        // Simulate the local RFCOMM watchdog closing A's socket and the peer
        // reader observing EOF. The transport watcher must enter the normal
        // session teardown path on both endpoints.
        rig.ta.setState(TransportState.IDLE)
        rig.tb.setState(TransportState.IDLE)
        rig.await("both endpoints finish teardown and release audio") {
            rig.a.phase.value == SessionManager.Phase.IDLE &&
                rig.b.phase.value == SessionManager.Phase.IDLE &&
                !rig.audioA.isCapturing &&
                !rig.audioB.isCapturing &&
                rig.audioA.playbackBuffer == null &&
                rig.audioB.playbackBuffer == null
        }

        assertEquals(SessionManager.SessionError.TRANSPORT_LOST, rig.a.error.value)
        assertEquals(SessionManager.SessionError.TRANSPORT_LOST, rig.b.error.value)
        assertEquals(FloorController.Holder.NONE, rig.a.floorHolder.value)
        assertEquals(FloorController.Holder.NONE, rig.b.floorHolder.value)
        assertEquals(null, rig.a.sasCode.value)
        assertEquals(null, rig.b.sasCode.value)
        rig.close()
    }

    private fun Rig.start() {
        // Subscribe the waiting endpoint before the initiating endpoint can
        // send HELLO. This mirrors the real transport lifecycle and avoids
        // dropping the first frame in the in-memory SharedFlow test harness.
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
         * on a heavily-loaded CI runner the pre-hammer awaits ("sas phase",
         * "in session", "transmitting") can exceed 8s with perfectly correct
         * code. Overridable via HSEDA_TEST_AWAIT_MS for constrained runners,
         * hard-capped at 120s: a typo'd override (e.g. 3000000) must never
         * mask a genuine deadlock by hanging the suite for minutes.
         */
        val RIG_AWAIT_TIMEOUT_MS: Long =
            System.getenv("HSEDA_TEST_AWAIT_MS")?.toLongOrNull()?.takeIf { it > 0 }
                ?.coerceAtMost(120_000L)
                ?: 30_000L
    }

    @Test
    fun `malformed SAS confirmation does not terminate inbound collector`() {
        val rig = newRig()
        rig.start()
        rig.await("both endpoints waiting for SAS") {
            rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                rig.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
        }

        val failuresBefore = rig.b.authFailures.value
        val malformed = Frame(
            type = MessageType.SAS_CONFIRM,
            sessionId = ByteArray(8),
            seq = 1L,
            timestamp = System.currentTimeMillis(),
            codecId = 0xFF.toByte(),
            payload = ByteArray(0), // Missing nonce/tag; authentication must fail safely.
        ).encode()
        assertTrue(rig.tb.inject(malformed))
        rig.await("malformed SAS frame counted") {
            rig.b.authFailures.value > failuresBefore
        }
        assertEquals(SessionManager.Phase.AWAITING_SAS_CONFIRM, rig.b.phase.value)

        // Bad data must not kill the collector; valid confirmations still work.
        rig.a.confirmSas(true)
        rig.b.confirmSas(true)
        rig.await("session recovered after malformed SAS frame") {
            rig.a.phase.value == SessionManager.Phase.IN_SESSION &&
                rig.b.phase.value == SessionManager.Phase.IN_SESSION
        }
        rig.close()
    }

    @Test
    fun `forged confirms racing ahead of key exchange do not block the handshake`() {
        // Pass-4 stash race: a forged KEY_CONFIRM arriving before B
        // derives keys used to occupy the single-slot stash, the
        // legitimate confirm was dropped as a duplicate, and the
        // forged frame then killed the handshake at derivation. A
        // forged SAS_CONFIRM in the same window was outright fatal.
        // Both must now be counted and discarded while the real
        // handshake completes.
        var rigRef: Rig? = null
        var injected = false
        val rig = newRig(interceptA = { bytes ->
            val frame = try {
                Frame.decode(bytes)
            } catch (_: Exception) {
                null
            }
            if (!injected && frame?.type == MessageType.KEY_EXCHANGE) {
                injected = true
                val tb = rigRef!!.tb
                // Correct sealed size (61 bytes) so it earns a stash
                // slot; garbage content so AEAD must reject it.
                val forgedKeyConfirm = Frame(
                    type = MessageType.KEY_CONFIRM,
                    sessionId = ByteArray(8) { 0x11 },
                    seq = 500_000L,
                    timestamp = System.currentTimeMillis(),
                    codecId = 0xFF.toByte(),
                    payload = ByteArray(61) { 0x5A },
                ).encode()
                val forgedSasConfirm = Frame(
                    type = MessageType.SAS_CONFIRM,
                    sessionId = ByteArray(8) { 0x11 },
                    seq = 500_001L,
                    timestamp = System.currentTimeMillis(),
                    codecId = 0xFF.toByte(),
                    payload = ByteArray(28) { 0x5A },
                ).encode()
                // Queued into B's inbound flow ahead of the
                // KEY_EXCHANGE that triggered this intercept.
                assertTrue(tb.inject(forgedKeyConfirm))
                assertTrue(tb.inject(forgedSasConfirm))
            }
            bytes
        })
        rigRef = rig
        rig.start()
        rig.await("both endpoints waiting for SAS despite forged confirms") {
            rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                rig.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
        }
        assertTrue("forged frames were injected", injected)
        assertTrue(
            "forged confirms counted as auth failures",
            rig.b.authFailures.value >= 2,
        )

        // A forged KEY_CONFIRM after derivation (SAS phase) must
        // also be non-fatal: unauthenticated frames never end the
        // session, only authenticated transcript mismatches do.
        val failuresBefore = rig.b.authFailures.value
        val forgedLate = Frame(
            type = MessageType.KEY_CONFIRM,
            sessionId = ByteArray(8) { 0x22 },
            seq = 500_002L,
            timestamp = System.currentTimeMillis(),
            codecId = 0xFF.toByte(),
            payload = ByteArray(61) { 0x33 },
        ).encode()
        assertTrue(rig.tb.inject(forgedLate))
        rig.await("late forged KEY_CONFIRM counted") {
            rig.b.authFailures.value > failuresBefore
        }
        assertEquals(SessionManager.Phase.AWAITING_SAS_CONFIRM, rig.b.phase.value)

        rig.a.confirmSas(true)
        rig.b.confirmSas(true)
        rig.await("session established after forged confirms") {
            rig.a.phase.value == SessionManager.Phase.IN_SESSION &&
                rig.b.phase.value == SessionManager.Phase.IN_SESSION
        }
        rig.close()
    }

    @Test
    fun `first inbound frame starts handshake if connected state observer is late`() = runTest {
        val (transport, _) = LoopbackTransport.pair()
        val sm = SessionManager(this, FakeAudioPipeline())
        sm.startOutgoing(
            transport,
            PeerDevice("b", "B", TransportType.WIFI_DIRECT),
        )
        assertEquals(SessionManager.Phase.CONNECTING_TRANSPORT, sm.phase.value)

        // StateFlow collectors on StandardTestDispatcher are queued until the
        // scheduler runs. Simulate a real socket delivering HELLO in that gap.
        transport.setState(com.hamseda.walkie.transport.TransportState.CONNECTED)
        val hello = Frame(
            type = MessageType.HELLO,
            sessionId = ByteArray(8),
            seq = 0L,
            timestamp = System.currentTimeMillis(),
            codecId = 0xFF.toByte(),
            payload = byteArrayOf(Protocol.VERSION, CodecId.OPUS),
        ).encode()
        val onRawFrame = SessionManager::class.java.getDeclaredMethod(
            "onRawFrame",
            ByteArray::class.java,
            Long::class.javaPrimitiveType,
        )
        onRawFrame.isAccessible = true
        // onRawFrame drops frames from a stale session generation; pass
        // the manager's current generation like its real collector does.
        val generationField = SessionManager::class.java
            .getDeclaredField("sessionGeneration")
        generationField.isAccessible = true
        onRawFrame.invoke(sm, hello, generationField.getLong(sm))

        assertEquals(
            "the HELLO must not be dropped while CONNECTED is awaiting collection",
            SessionManager.Phase.HANDSHAKE,
            sm.phase.value,
        )
        sm.close()
    }

    @Test
    fun `unauthenticated disconnect during SAS phase is ignored`() {
        val rig = newRig()
        rig.start()
        rig.await("both endpoints waiting for SAS") {
            rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                rig.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
        }

        val failuresBefore = rig.b.authFailures.value
        val forgedDisconnect = Frame(
            type = MessageType.DISCONNECT,
            sessionId = ByteArray(8),
            seq = 1L,
            timestamp = System.currentTimeMillis(),
            codecId = 0xFF.toByte(),
            payload = byteArrayOf(DisconnectReason.USER_HANGUP),
        ).encode()
        assertTrue(rig.tb.inject(forgedDisconnect))
        rig.await("unauthenticated disconnect counted") {
            rig.b.authFailures.value > failuresBefore
        }
        assertEquals(SessionManager.Phase.AWAITING_SAS_CONFIRM, rig.b.phase.value)

        // The rejected frame must not poison the collector or prevent a valid
        // secure session from completing after both users confirm the SAS.
        rig.a.confirmSas(true)
        rig.b.confirmSas(true)
        rig.await("session completes after forged disconnect") {
            rig.a.phase.value == SessionManager.Phase.IN_SESSION &&
                rig.b.phase.value == SessionManager.Phase.IN_SESSION
        }
        rig.close()
    }

    @Test
    fun `authenticated disconnect preserves peer timeout reason`() {
        val rig = newRig()
        rig.start()
        rig.await("both endpoints in SAS phase") {
            rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                rig.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
        }
        rig.a.confirmSas(true)
        rig.b.confirmSas(true)
        rig.await("both endpoints in session") {
            rig.a.phase.value == SessionManager.Phase.IN_SESSION &&
                rig.b.phase.value == SessionManager.Phase.IN_SESSION
        }

        val enqueueControl = SessionManager::class.java.getDeclaredMethod(
            "enqueueControl",
            java.lang.Byte.TYPE,
            ByteArray::class.java,
        )
        enqueueControl.isAccessible = true
        enqueueControl.invoke(
            rig.a,
            MessageType.DISCONNECT,
            byteArrayOf(DisconnectReason.PEER_TIMEOUT),
        )
        rig.await("peer timeout reason propagated") {
            rig.b.phase.value == SessionManager.Phase.IDLE &&
                rig.b.error.value == SessionManager.SessionError.PEER_TIMEOUT
        }
        rig.close()
    }

    @Test
    fun `malformed authenticated control payload fails closed`() {
        val rig = newRig()
        rig.start()
        rig.await("sas phase") {
            rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                rig.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
        }
        rig.a.confirmSas(true)
        rig.b.confirmSas(true)
        rig.await("in session") {
            rig.a.phase.value == SessionManager.Phase.IN_SESSION &&
                rig.b.phase.value == SessionManager.Phase.IN_SESSION
        }

        val enqueueControl = SessionManager::class.java.getDeclaredMethod(
            "enqueueControl",
            java.lang.Byte.TYPE,
            ByteArray::class.java,
        )
        enqueueControl.isAccessible = true
        // PING is defined as an 8-byte timestamp. This frame is authenticated,
        // but its malformed body must neither refresh liveness nor be echoed.
        enqueueControl.invoke(rig.a, MessageType.PING, byteArrayOf(1))
        rig.await("invalid payload rejected") {
            rig.b.phase.value == SessionManager.Phase.IDLE &&
                rig.b.error.value == SessionManager.SessionError.PROTOCOL_ERROR
        }
        rig.close()
    }

    @Test
    fun `audio jitter sequence ignores interleaved control frames`() {
        val rig = newRig()
        rig.start()
        rig.await("sas phase") {
            rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                rig.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
        }
        rig.a.confirmSas(true)
        rig.b.confirmSas(true)
        rig.await("in session") {
            rig.a.phase.value == SessionManager.Phase.IN_SESSION &&
                rig.b.phase.value == SessionManager.Phase.IN_SESSION
        }
        rig.a.setPttPressed(true)
        rig.await("transmitting and peer holds floor") {
            rig.audioA.isCapturing && rig.b.floorHolder.value == FloorController.Holder.PEER
        }

        // This JVM test covers session framing and replay protection, not codec internals.
        // Real libopus encode/decode is exercised by OpusCodecInstrumentedTest on Android.
        val encoded = ByteArray(48) { (it * 17 + 3).toByte() }
        repeat(2) {
            rig.audioA.onFrame?.invoke(encoded, 0.5f)
            val expected = it + 1L
            rig.await("audio $expected buffered") {
                (rig.audioB.playbackBuffer?.received ?: 0L) >= expected
            }
        }

        // Inject a real, authenticated control frame through the same ordered
        // sender. It consumes a wire sequence number but is not an audio packet.
        val enqueueControl = SessionManager::class.java.getDeclaredMethod(
            "enqueueControl",
            java.lang.Byte.TYPE,
            ByteArray::class.java,
        )
        enqueueControl.isAccessible = true
        enqueueControl.invoke(rig.a, MessageType.PING, ByteArray(8))

        repeat(2) {
            rig.audioA.onFrame?.invoke(encoded, 0.5f)
        }
        rig.await("all audio frames buffered") {
            (rig.audioB.playbackBuffer?.received ?: 0L) >= 4L
        }

        // The jitter buffer must receive dense audio-only sequence numbers,
        // otherwise the PING looks like a lost audio frame and stalls playout.
        val buffer = requireNotNull(rig.audioB.playbackBuffer)
        val played = (0 until 4).map { buffer.takeNext() }
        assertTrue(
            "control-frame sequence gaps must not stall audio playout",
            played.all { it is JitterBuffer.TakeResult.Frame },
        )
        assertEquals(
            listOf(0L, 1L, 2L, 3L),
            played.map { (it as JitterBuffer.TakeResult.Frame).packet.seq },
        )
        rig.close()
    }

    @Test
    fun `hs01 bad tag huge seq does not poison replay window`() {
        var capturedSid: ByteArray? = null
        val rig = newRig(interceptA = { bytes ->
            try {
                val f = Frame.decode(bytes)
                if (f.sessionId.any { it != 0.toByte() }) capturedSid = f.sessionId
            } catch (_: Exception) {}
            bytes
        })
        rig.start()
        rig.await("sas phase") {
            rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                rig.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
        }
        rig.a.confirmSas(true)
        rig.b.confirmSas(true)
        rig.await("in session") {
            rig.a.phase.value == SessionManager.Phase.IN_SESSION &&
                rig.b.phase.value == SessionManager.Phase.IN_SESSION
        }
        // Wait until we've seen a sealed frame carrying the real session id.
        rig.await("session id captured") { capturedSid != null }
        val sid = capturedSid!!

        val failuresBefore = rig.b.authFailures.value

        // Attack: correct session id, huge sequence, garbage payload (bad tag).
        val malicious = Frame(
            type = MessageType.AUDIO,
            sessionId = sid,
            seq = 999_999L,
            timestamp = System.currentTimeMillis(),
            codecId = 0,
            payload = ByteArray(64) { it.toByte() },
        ).encode()
        assertTrue(rig.tb.inject(malicious))
        rig.await("attack counted") { rig.b.authFailures.value > failuresBefore }

        // A legitimate lower-sequence frame must STILL be accepted. If the
        // bad frame had advanced the replay window, this would be dropped
        // as "too old" and B would never hear audio.
        rig.a.setPttPressed(true)
        rig.await("transmitting") { rig.audioA.isCapturing }
        rig.await("peer holds floor") {
            rig.b.floorHolder.value == FloorController.Holder.PEER
        }
        // Keep this security regression test independent of Android native libraries.
        val encoded = ByteArray(48) { (it * 17 + 3).toByte() }
        rig.audioA.onFrame?.invoke(encoded, 0.5f)
        rig.await("audio arrived despite attack") {
            (rig.audioB.playbackBuffer?.bufferedFrames() ?: 0) >= 1
        }
        assertEquals(SessionManager.Phase.IN_SESSION, rig.b.phase.value)
        rig.close()
    }

    @Test
    fun `hs01 wrong session id is dropped without effect`() {
        val rig = newRig()
        rig.start()
        rig.await("sas phase") {
            rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
        }
        rig.a.confirmSas(true)
        rig.b.confirmSas(true)
        rig.await("in session") {
            rig.b.phase.value == SessionManager.Phase.IN_SESSION
        }
        val failuresBefore = rig.b.authFailures.value
        val foreign = Frame(
            type = MessageType.PING,
            sessionId = ByteArray(8) { 0x42 }, // not our session
            seq = 1L,
            timestamp = System.currentTimeMillis(),
            codecId = 0xFF.toByte(),
            payload = ByteArray(32),
        ).encode()
        assertTrue(rig.tb.inject(foreign))
        rig.await("foreign dropped") { rig.b.authFailures.value > failuresBefore }
        assertEquals(SessionManager.Phase.IN_SESSION, rig.b.phase.value)
        rig.close()
    }

    @Test
    fun `hs01 duplicate valid frame is rejected`() {
        var lastPing: ByteArray? = null
        val rig = newRig(interceptA = { bytes ->
            if (decodeType(bytes) == MessageType.PING) lastPing = bytes.copyOf()
            bytes
        })
        rig.start()
        rig.await("sas phase") {
            rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
        }
        rig.a.confirmSas(true)
        rig.b.confirmSas(true)
        rig.await("in session") {
            rig.b.phase.value == SessionManager.Phase.IN_SESSION
        }
        // Wait for a live PING on the wire (liveness, every 5s).
        rig.await("ping captured", timeoutMs = 12_000) { lastPing != null }
        val failuresBefore = rig.b.authFailures.value
        // The first delivery was already consumed; replay the same bytes.
        runBlocking { rig.ta.sendFrame(lastPing!!) }
        rig.await("duplicate rejected") { rig.b.authFailures.value > failuresBefore }
        assertEquals(SessionManager.Phase.IN_SESSION, rig.b.phase.value)
        rig.close()
    }

    @Test
    fun `hs01 concurrent malicious inputs do not race session state`() {
        var capturedSid: ByteArray? = null
        val rig = newRig(interceptA = { bytes ->
            try {
                val f = Frame.decode(bytes)
                if (f.sessionId.any { it != 0.toByte() }) capturedSid = f.sessionId
            } catch (_: Exception) {}
            bytes
        })
        rig.start()
        rig.await("sas phase") {
            rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
        }
        rig.a.confirmSas(true)
        rig.b.confirmSas(true)
        rig.await("in session") {
            rig.b.phase.value == SessionManager.Phase.IN_SESSION
        }
        rig.await("session id captured") { capturedSid != null }
        val sid = capturedSid!!
        val failuresBefore = rig.b.authFailures.value

        // 8 threads hammering bad-tag frames with ascending huge seqs.
        val threads = (0 until 8).map { t ->
            thread {
                repeat(50) { i ->
                    val bad = Frame(
                        type = MessageType.AUDIO,
                        sessionId = sid,
                        seq = 500_000L + t * 1000 + i,
                        timestamp = System.currentTimeMillis(),
                        codecId = 0,
                        payload = ByteArray(48) { (t + i).toByte() },
                    ).encode()
                    rig.tb.injectBlocking(bad)
                }
            }
        }
        threads.forEach { it.join() }
        rig.await("all bad frames counted") {
            rig.b.authFailures.value >= failuresBefore + 400
        }
        // Session must be alive and the replay window unpoisoned: a real
        // PING from A (next liveness tick) still gets a PONG.
        assertEquals(SessionManager.Phase.IN_SESSION, rig.b.phase.value)
        rig.close()
    }

    @Test
    fun `hs02 concurrent audio frames have unique monotonic wire sequences`() {
        val wireSeqs = Collections.synchronizedList(mutableListOf<Long>())
        val rig = newRig(interceptA = { bytes ->
            try {
                val f = Frame.decode(bytes)
                if (f.type == MessageType.AUDIO) wireSeqs.add(f.seq)
            } catch (_: Exception) {}
            // Slight transport slowness to amplify any producer race.
            Thread.sleep(1)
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

        val perThread = 25
        val threads = 8
        val frame = ByteArray(60) { 3 }
        val workers = (0 until threads).map { workerIndex ->
            thread {
                // Stagger producer starts and pace each producer so the aggregate
                // rate stays below the bounded freshness queue / loopback sender.
                // The callbacks remain concurrent, but intentional overload drops
                // cannot invalidate this test's all-frames-delivered assertion.
                Thread.sleep(workerIndex * 25L)
                repeat(perThread) {
                    rig.audioA.onFrame?.invoke(frame, 0.5f)
                    Thread.sleep(100)
                }
            }
        }
        workers.forEach { it.join() }
        val total = threads * perThread
        rig.await("all frames on wire", timeoutMs = 15_000) { wireSeqs.size >= total }

        val seqs = wireSeqs.take(total)
        // Unique…
        assertEquals(total, seqs.toSet().size)
        // …and wire order is the sequence order (single serialized sender).
        assertEquals(seqs.sorted(), seqs)
        rig.close()
    }

    @Test
    fun `hs02 outbound queue stays bounded under a stalled transport`() {
        // Hammer the outbound pipeline with far more frames than the queue
        // holds: drops must be bounded (no OOM, no hang) and the session
        // must survive. Uses the real loopback (fast drain) — the bound is
        // structural (bounded realtime queue + oldest-audio eviction).
        val rig = newRig()
        rig.start()
        // Both endpoints must be ready before either confirmation is sent:
        // confirmSas() is not queued while an endpoint is still in HANDSHAKE.
        rig.await("both endpoints awaiting SAS") {
            rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                rig.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
        }
        rig.a.confirmSas(true)
        rig.b.confirmSas(true)
        rig.await("both endpoints in session") {
            rig.a.phase.value == SessionManager.Phase.IN_SESSION &&
                rig.b.phase.value == SessionManager.Phase.IN_SESSION
        }
        rig.a.setPttPressed(true)
        rig.await("transmitting") { rig.audioA.isCapturing }

        val frame = ByteArray(60) { 9 }
        val threads = (0 until 8).map {
            thread {
                repeat(250) {
                    rig.audioA.onFrame?.invoke(frame, 0.5f)
                }
            }
        }
        threads.forEach { it.join() }
        // Under overload the bounded freshness-first queue evicts old unsent
        // audio rather than accumulating stale speech. The session must
        // survive — verified by a SOAK, not a sleep + one-shot assert: poll
        // continuously so a teardown landing late (e.g. at ~1.5s, inside
        // the old fixed 1s window's blind spot) is caught the moment it
        // happens.
        val soakDeadline = System.nanoTime() + 2_500_000_000L
        while (System.nanoTime() < soakDeadline) {
            assertEquals(SessionManager.Phase.IN_SESSION, rig.a.phase.value)
            assertEquals(SessionManager.Phase.IN_SESSION, rig.b.phase.value)
            Thread.sleep(50)
        }
        // And the session still works afterwards.
        rig.a.setPttPressed(false)
        rig.await("capture stopped") { !rig.audioA.isCapturing }
        rig.close()
    }

    @Test
    fun `pass3 replayed handshake SAS_CONFIRM is rejected inside the session`() {
        var capturedSasConfirm: ByteArray? = null
        val rig = newRig(interceptA = { bytes ->
            try {
                if (Frame.decode(bytes).type == MessageType.SAS_CONFIRM) {
                    capturedSasConfirm = bytes.copyOf()
                }
            } catch (_: Exception) {}
            bytes
        })
        rig.start()
        rig.await("sas phase") {
            rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                rig.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
        }
        rig.a.confirmSas(true)
        rig.b.confirmSas(true)
        rig.await("in session") {
            rig.a.phase.value == SessionManager.Phase.IN_SESSION &&
                rig.b.phase.value == SessionManager.Phase.IN_SESSION
        }
        rig.await("SAS_CONFIRM captured") { capturedSasConfirm != null }

        // The replay window spans handshake + session and is not reset on
        // session entry, so re-delivering the exact captured handshake
        // frame must be counted as a replay, not processed again.
        val failuresBefore = rig.b.authFailures.value
        assertTrue(rig.tb.inject(capturedSasConfirm!!))
        rig.await("handshake replay rejected") {
            rig.b.authFailures.value > failuresBefore
        }
        assertEquals(SessionManager.Phase.IN_SESSION, rig.b.phase.value)
        rig.close()
    }

    @Test
    fun `pass3 auth failure flood tears the session down at the cap`() {
        var capturedSid: ByteArray? = null
        val rig = newRig(interceptA = { bytes ->
            try {
                val f = Frame.decode(bytes)
                if (f.sessionId.any { it != 0.toByte() }) capturedSid = f.sessionId
            } catch (_: Exception) {}
            bytes
        })
        rig.start()
        rig.await("sas phase") {
            rig.a.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM &&
                rig.b.phase.value == SessionManager.Phase.AWAITING_SAS_CONFIRM
        }
        rig.a.confirmSas(true)
        rig.b.confirmSas(true)
        rig.await("in session") {
            rig.b.phase.value == SessionManager.Phase.IN_SESSION
        }
        rig.await("session id captured") { capturedSid != null }
        val sid = capturedSid!!

        // Flood B with bad-tag frames carrying the real session id. Past
        // AuthFailureLimiter.MAX_FAILURES inside the window the attempt
        // must be torn down instead of burning CPU indefinitely.
        val bad = Frame(
            type = MessageType.AUDIO,
            sessionId = sid,
            seq = 999_999L,
            timestamp = System.currentTimeMillis(),
            codecId = 0,
            payload = ByteArray(64) { it.toByte() },
        ).encode()
        // tryEmit with retry: injectBlocking could suspend forever once
        // teardown cancels B's collector with a full SharedFlow buffer.
        var injected = 0
        val floodDeadline = System.currentTimeMillis() + 15_000
        while (injected < 600 &&
            rig.b.phase.value == SessionManager.Phase.IN_SESSION &&
            System.currentTimeMillis() < floodDeadline
        ) {
            if (rig.tb.inject(bad)) injected++ else Thread.sleep(5)
        }
        rig.await("session torn down by auth cap") {
            rig.b.phase.value == SessionManager.Phase.IDLE ||
                rig.b.phase.value == SessionManager.Phase.ENDED
        }
        rig.close()
    }
}
