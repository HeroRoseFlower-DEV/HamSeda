package com.hamseda.walkie

import com.hamseda.walkie.proto.CodecId
import com.hamseda.walkie.proto.DisconnectReason
import com.hamseda.walkie.proto.Frame
import com.hamseda.walkie.proto.MessageType
import com.hamseda.walkie.proto.Protocol
import com.hamseda.walkie.session.SessionManager
import com.hamseda.walkie.transport.PeerDevice
import com.hamseda.walkie.transport.TransportError
import com.hamseda.walkie.transport.TransportState
import com.hamseda.walkie.transport.TransportType
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bounded session-layer re-listen: a forged/garbage unauthenticated
 * incoming attempt must not burn the user's listen intent. The manager
 * re-listens on the same transport (phase never emits IDLE, so
 * VoiceService does not stopSelf), at most 8 recoveries per 15 minutes
 * with 0.5/1/2/4/8s backoff. User cancel, SAS-phase/authenticated
 * failure, outgoing failure, and radio-off are terminal.
 */
class SessionRelistenTest {

    private fun plainFrame(type: Byte, payload: ByteArray, seq: Long = 0): ByteArray =
        Frame(
            type = type,
            sessionId = ByteArray(8),
            seq = seq,
            timestamp = 0L,
            codecId = 0xFF.toByte(),
            payload = payload,
        ).encode()

    private fun hello(version: Byte = Protocol.VERSION, pref: Byte = CodecId.OPUS): ByteArray =
        plainFrame(MessageType.HELLO, byteArrayOf(version, pref))

    /** Start an incoming attempt and drive the transport to CONNECTED. */
    private fun kotlinx.coroutines.test.TestScope.startIncomingConnected(
        sm: SessionManager,
        t: LoopbackTransport,
        readyCount: AtomicInteger? = null,
    ) {
        if (readyCount != null) {
            sm.acceptIncoming(t) { readyCount.incrementAndGet() }
        } else {
            sm.acceptIncoming(t)
        }
        runCurrent()
        assertEquals(1, t.listenCount.get())
        t.setState(TransportState.CONNECTED)
        runCurrent()
        assertEquals(SessionManager.Phase.HANDSHAKE, sm.phase.value)
    }

    @Test
    fun `forged hello variants re-listen once and phase never idles`() {
        val variants: List<Pair<String, (LoopbackTransport) -> Unit>> = listOf(
            "invalid HELLO version" to { t ->
                t.inject(hello(version = (Protocol.VERSION + 1).toByte()))
            },
            "unsupported codec preference" to { t ->
                t.inject(hello(pref = 0x7F))
            },
            "duplicate HELLO" to { t ->
                t.inject(hello())
                t.inject(hello())
            },
            "malformed garbage" to { t ->
                t.inject(byteArrayOf(0x01, 0x02, 0x03))
            },
            "out-of-order KEY_COMMIT before HELLO" to { t ->
                t.inject(plainFrame(MessageType.KEY_COMMIT, ByteArray(32)))
            },
            "plaintext DISCONNECT" to { t ->
                t.inject(
                    plainFrame(
                        MessageType.DISCONNECT,
                        byteArrayOf(DisconnectReason.USER_HANGUP),
                    ),
                )
            },
        )
        for ((name, attack) in variants) {
            runTest {
                val t = LoopbackTransport()
                val sm = SessionManager(
                    this, FakeAudioPipeline(),
                    elapsedClock = { testScheduler.currentTime },
                )
                val phases = Collections.synchronizedList(mutableListOf<SessionManager.Phase>())
                val collectJob = backgroundScope.launch { sm.phase.collect { phases.add(it) } }
                val readyCount = AtomicInteger(0)
                startIncomingConnected(sm, t, readyCount)
                assertEquals("$name: ready fired once", 1, readyCount.get())

                attack(t)
                runCurrent()
                // Backoff is 500ms for the first recovery (plus the
                // 150ms endSession flush delay on the DISCONNECT path).
                advanceTimeBy(1_000)
                runCurrent()

                assertEquals("$name: re-listened", 2, t.listenCount.get())
                assertEquals("$name: reset once", 1, t.resetForRelistenCount.get())
                assertEquals("$name: gate noted", 1, t.noteUnauthenticatedCount.get())
                assertEquals(
                    "$name: waiting again",
                    SessionManager.Phase.CONNECTING_TRANSPORT, sm.phase.value,
                )
                assertEquals("$name: role", SessionManager.Role.INCOMING, sm.role.value)
                assertNull("$name: no user-visible error", sm.error.value)
                assertEquals(
                    "$name: onListeningReady not re-fired", 1, readyCount.get(),
                )
                val afterStart = phases.dropWhile { it == SessionManager.Phase.IDLE }
                assertFalse(
                    "$name: phase never IDLE after start ($phases)",
                    afterStart.contains(SessionManager.Phase.IDLE),
                )
                collectJob.cancel()
                sm.close()
                advanceTimeBy(1_000)
                runCurrent()
            }
        }
    }

    @Test
    fun `budget exhaustion after 8 recoveries goes idle with error`() = runTest {
        val t = LoopbackTransport()
        val sm = SessionManager(
            this, FakeAudioPipeline(),
            elapsedClock = { testScheduler.currentTime },
        )
        sm.acceptIncoming(t)
        runCurrent()
        // Initial attempt + 8 recoveries = 9 listens; the 9th forged
        // HELLO exhausts the budget and ends IDLE with the error.
        repeat(9) { attempt ->
            t.setState(TransportState.CONNECTED)
            runCurrent()
            assertEquals(
                "attempt $attempt handshaking",
                SessionManager.Phase.HANDSHAKE, sm.phase.value,
            )
            t.inject(hello(version = (Protocol.VERSION + 1).toByte()))
            runCurrent()
            advanceTimeBy(9_000) // covers max 8s backoff
            runCurrent()
        }
        assertEquals(9, t.listenCount.get())
        assertEquals(8, t.resetForRelistenCount.get())
        assertEquals(SessionManager.Phase.IDLE, sm.phase.value)
        assertEquals(SessionManager.SessionError.PROTOCOL_ERROR, sm.error.value)
        assertEquals(SessionManager.Role.NONE, sm.role.value)
        sm.close()
        advanceTimeBy(1_000)
        runCurrent()
    }

    @Test
    fun `user cancel during backoff does not resurrect listener`() = runTest {
        val t = LoopbackTransport()
        val sm = SessionManager(
            this, FakeAudioPipeline(),
            elapsedClock = { testScheduler.currentTime },
        )
        startIncomingConnected(sm, t)
        t.inject(hello(version = (Protocol.VERSION + 1).toByte()))
        runCurrent()
        assertEquals(SessionManager.Phase.ENDED, sm.phase.value)
        // Cancel while the recovery backoff is being served.
        sm.endSession()
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(1, t.listenCount.get())
        assertEquals(SessionManager.Phase.IDLE, sm.phase.value)
        sm.close()
        advanceTimeBy(1_000)
        runCurrent()
    }

    @Test
    fun `user cancel while waiting does not re-listen`() = runTest {
        val t = LoopbackTransport()
        val sm = SessionManager(
            this, FakeAudioPipeline(),
            elapsedClock = { testScheduler.currentTime },
        )
        sm.acceptIncoming(t)
        runCurrent()
        sm.endSession()
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(1, t.listenCount.get())
        assertEquals(SessionManager.Phase.IDLE, sm.phase.value)
        sm.close()
        advanceTimeBy(1_000)
        runCurrent()
    }

    @Test
    fun `sas mismatch does not re-listen`() = runTest {
        val (ta, tb) = LoopbackTransport.pair()
        val smA = SessionManager(
            this, FakeAudioPipeline(),
            elapsedClock = { testScheduler.currentTime },
        )
        val smB = SessionManager(
            this, FakeAudioPipeline(),
            elapsedClock = { testScheduler.currentTime },
        )
        smB.acceptIncoming(tb)
        smA.startOutgoing(ta, PeerDevice("b", "B", TransportType.WIFI_DIRECT))
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(SessionManager.Phase.AWAITING_SAS_CONFIRM, smB.phase.value)
        val listensBefore = tb.listenCount.get()
        smB.confirmSas(false)
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(SessionManager.Phase.IDLE, smB.phase.value)
        assertEquals(listensBefore, tb.listenCount.get())
        smA.close(); smB.close()
        advanceTimeBy(1_000)
        runCurrent()
    }

    @Test
    fun `outgoing forged hello does not re-listen`() = runTest {
        val t = LoopbackTransport()
        val sm = SessionManager(
            this, FakeAudioPipeline(),
            elapsedClock = { testScheduler.currentTime },
        )
        sm.startOutgoing(t, PeerDevice("b", "B", TransportType.WIFI_DIRECT))
        runCurrent()
        assertEquals(SessionManager.Phase.HANDSHAKE, sm.phase.value)
        t.inject(hello(version = (Protocol.VERSION + 1).toByte()))
        runCurrent()
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(0, t.listenCount.get())
        assertEquals(SessionManager.Phase.IDLE, sm.phase.value)
        assertEquals(SessionManager.SessionError.PROTOCOL_ERROR, sm.error.value)
        sm.close()
        advanceTimeBy(1_000)
        runCurrent()
    }

    @Test
    fun `radio disabled mid-listen is terminal`() = runTest {
        val t = LoopbackTransport()
        val sm = SessionManager(
            this, FakeAudioPipeline(),
            elapsedClock = { testScheduler.currentTime },
        )
        sm.acceptIncoming(t)
        runCurrent()
        assertEquals(SessionManager.Phase.CONNECTING_TRANSPORT, sm.phase.value)
        // Bluetooth-off: FAILED + RadioDisabled must not loop re-listening
        // into a dead radio.
        t.setError(TransportError.RadioDisabled(TransportType.BLUETOOTH))
        t.setState(TransportState.FAILED)
        runCurrent()
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(1, t.listenCount.get())
        assertEquals(SessionManager.Phase.IDLE, sm.phase.value)
        assertTrue(sm.error.value != null)
        sm.close()
        advanceTimeBy(1_000)
        runCurrent()
    }

    @Test
    fun `transport loss during handshake re-listens`() = runTest {
        val t = LoopbackTransport()
        val sm = SessionManager(
            this, FakeAudioPipeline(),
            elapsedClock = { testScheduler.currentTime },
        )
        startIncomingConnected(sm, t)
        t.setError(TransportError.ConnectionLost("peer vanished"))
        t.setState(TransportState.IDLE)
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(2, t.listenCount.get())
        assertEquals(SessionManager.Phase.CONNECTING_TRANSPORT, sm.phase.value)
        sm.close()
        advanceTimeBy(1_000)
        runCurrent()
    }
}
