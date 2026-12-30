package com.hamseda.walkie

import com.hamseda.walkie.proto.DenyReason
import com.hamseda.walkie.session.FloorController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FloorControlTest {

    private class Clock(var now: Long = 0) {
        fun get(): Long = now
    }

    private fun controller(clock: Clock): Pair<FloorController, MutableList<FloorController.Event>> {
        val events = mutableListOf<FloorController.Event>()
        val c = FloorController(clock::get, object : FloorController.Listener {
            override fun onFloorEvent(event: FloorController.Event) {
                events.add(event)
            }
        })
        return c to events
    }

    @Test
    fun `self request then grant then release`() {
        val clock = Clock()
        val (c, events) = controller(clock)
        assertTrue(c.requestFloor())
        assertTrue(c.selfRequestPending)
        c.onGrant(30_000)
        assertEquals(FloorController.Holder.SELF, c.holder)
        assertTrue(events[0] is FloorController.Event.GrantedToSelf)
        assertTrue(c.releaseSelf())
        assertEquals(FloorController.Holder.NONE, c.holder)
        assertTrue(events[1] is FloorController.Event.SelfReleased)
    }

    @Test
    fun `deny while peer holds the floor`() {
        val clock = Clock()
        val (c, events) = controller(clock)
        assertTrue(c.onPeerRequest())
        assertEquals(FloorController.Holder.PEER, c.holder)
        assertFalse(c.requestFloor()) // busy -> Denied event
        val denied = events.last() as FloorController.Event.Denied
        assertEquals(DenyReason.PEER_BUSY, denied.reason)
    }

    @Test
    fun `peer request denied while self pending`() {
        val clock = Clock()
        val (c, _) = controller(clock)
        assertTrue(c.requestFloor())
        assertFalse(c.onPeerRequest())
        assertEquals(FloorController.Holder.NONE, c.holder)
    }

    @Test
    fun `peer audio extends lease - silent peer times out`() {
        val clock = Clock()
        val (c, events) = controller(clock)
        assertTrue(c.onPeerRequest())
        clock.now += FloorController.PEER_LEASE_MS - 1_000
        c.onPeerAudio() // extends
        clock.now += FloorController.PEER_LEASE_MS - 1_000
        c.checkTimeouts()
        assertEquals(FloorController.Holder.PEER, c.holder) // still alive
        clock.now += FloorController.PEER_LEASE_MS + 1
        c.checkTimeouts()
        assertEquals(FloorController.Holder.NONE, c.holder)
        assertTrue(events.last() is FloorController.Event.PeerReleasedFloor)
    }

    @Test
    fun `self transmission is capped`() {
        val clock = Clock()
        val (c, _) = controller(clock)
        assertTrue(c.requestFloor())
        c.onGrant(120_000) // peer grants generously...
        clock.now += FloorController.MAX_SELF_TX_MS + 1
        c.checkTimeouts() // ...but our own cap still applies
        assertEquals(FloorController.Holder.NONE, c.holder)
    }

    @Test
    fun `self grant lease lasts to the configured hard cap`() {
        val clock = Clock()
        val (c, _) = controller(clock)
        assertTrue(c.requestFloor())
        c.onGrant(FloorController.MAX_SELF_TX_MS)

        clock.now += FloorController.PEER_LEASE_MS + 1_000
        c.checkTimeouts()
        assertEquals("self lease must not expire at the peer's shorter lease", FloorController.Holder.SELF, c.holder)

        clock.now = FloorController.MAX_SELF_TX_MS + 1
        c.checkTimeouts()
        assertEquals(FloorController.Holder.NONE, c.holder)
    }

    @Test
    fun `double grant is ignored`() {
        val clock = Clock()
        val (c, events) = controller(clock)
        assertTrue(c.requestFloor())
        c.onGrant(30_000)
        c.onGrant(30_000)
        assertEquals(1, events.filterIsInstance<FloorController.Event.GrantedToSelf>().size)
    }

    @Test
    fun `cancel request clears pending`() {
        val clock = Clock()
        val (c, _) = controller(clock)
        assertTrue(c.requestFloor())
        c.cancelRequest()
        assertFalse(c.selfRequestPending)
        c.onGrant(30_000) // late grant ignored
        assertEquals(FloorController.Holder.NONE, c.holder)
    }

    @Test
    fun `peer release frees the floor`() {
        val clock = Clock()
        val (c, events) = controller(clock)
        assertTrue(c.onPeerRequest())
        c.onPeerRelease()
        assertEquals(FloorController.Holder.NONE, c.holder)
        assertTrue(events.last() is FloorController.Event.PeerReleasedFloor)
    }

    @Test
    fun `glare loser yields and grants the peer`() {
        // Both sides pressed PTT at once; we lose the tie-break, so our
        // pending request is cancelled and the peer transmits first —
        // instead of both sides denying each other and nobody talking.
        val clock = Clock()
        val (c, events) = controller(clock)
        assertTrue(c.requestFloor())
        assertTrue(c.onPeerRequest(winsGlare = false))
        assertEquals(FloorController.Holder.PEER, c.holder)
        assertFalse(c.selfRequestPending)
        assertTrue(events.last() is FloorController.Event.PeerTookFloor)
        // The winner's DENY of our original request is then a no-op.
        c.onDeny(DenyReason.PEER_BUSY)
        assertEquals(FloorController.Holder.PEER, c.holder)
    }

    @Test
    fun `glare winner denies the peer and keeps its request`() {
        val clock = Clock()
        val (c, _) = controller(clock)
        assertTrue(c.requestFloor())
        assertFalse(c.onPeerRequest(winsGlare = true))
        assertEquals(FloorController.Holder.NONE, c.holder)
        assertTrue(c.selfRequestPending)
        assertTrue(c.onGrant(30_000))
        assertEquals(FloorController.Holder.SELF, c.holder)
    }

    @Test
    fun `late grant after release is reported not accepted`() {
        // Caller answers FLOOR_RELEASE on false so the peer is freed at
        // once instead of waiting out its lease.
        val clock = Clock()
        val (c, _) = controller(clock)
        assertTrue(c.requestFloor())
        c.cancelRequest() // PTT released before GRANT arrived
        assertFalse(c.onGrant(30_000))
        assertEquals(FloorController.Holder.NONE, c.holder)
    }

    @Test
    fun `peer holding floor with continuous audio is capped`() {
        val clock = Clock()
        val (c, events) = controller(clock)
        assertTrue(c.onPeerRequest())
        // Peer streams continuously, extending its lease every 10 s...
        var elapsed = 0L
        while (elapsed < FloorController.MAX_PEER_HOLD_MS) {
            clock.now += 10_000
            elapsed += 10_000
            if (elapsed < FloorController.MAX_PEER_HOLD_MS) {
                assertTrue("audio before cap must play", c.onPeerAudio())
                assertEquals(FloorController.Holder.PEER, c.holder)
            }
        }
        // ...but past the continuous-hold cap the floor is released
        // locally and further audio is refused.
        assertFalse(c.onPeerAudio())
        assertEquals(FloorController.Holder.NONE, c.holder)
        assertTrue(events.last() is FloorController.Event.PeerReleasedFloor)
        assertFalse(c.onPeerAudio())
    }

    @Test
    fun `cap release starts a cooldown before peer can re-take floor`() {
        val clock = Clock()
        val (c, _) = controller(clock)
        assertTrue(c.onPeerRequest())
        clock.now += FloorController.MAX_PEER_HOLD_MS + 1
        c.checkTimeouts() // cap release even though lease was extended
        assertEquals(FloorController.Holder.NONE, c.holder)
        assertFalse(
            "immediate re-request must be denied during cooldown",
            c.onPeerRequest(),
        )
        clock.now += FloorController.PEER_CAP_COOLDOWN_MS + 1
        assertTrue(c.onPeerRequest())
        assertEquals(FloorController.Holder.PEER, c.holder)
    }

    @Test
    fun `normal peer release has no cooldown`() {
        val clock = Clock()
        val (c, _) = controller(clock)
        assertTrue(c.onPeerRequest())
        clock.now += 5_000
        c.onPeerRelease()
        assertTrue(c.onPeerRequest())
    }

    @Test
    fun `floor retry backoff grows, caps, and includes jitter`() {
        assertEquals(200L, FloorController.retryDelayMs(0, 0))
        assertEquals(450L, FloorController.retryDelayMs(0, 250))
        assertEquals(400L, FloorController.retryDelayMs(1, 0))
        assertEquals(800L, FloorController.retryDelayMs(2, 0))
        assertEquals(1_600L, FloorController.retryDelayMs(3, 0))
        assertEquals(2_000L, FloorController.retryDelayMs(4, 0))
        assertEquals(2_250L, FloorController.retryDelayMs(99, 250))
        assertEquals(200L, FloorController.retryDelayMs(-1, -50))
    }

    @Test
    fun `ptt press racing peer request never grants both sides`() {
        // The audit's M6 scenario: requestFloor() setting selfRequestPending
        // racing onPeerRequest() on another thread. Exactly one side must win:
        // (peer holds, self denied) or (floor free, self pending) — never
        // peer-holds with a live self request.
        repeat(200) {
            val clock = Clock()
            val (c, _) = controller(clock)
            val start = java.util.concurrent.CountDownLatch(1)
            val t1 = Thread {
                start.await()
                c.requestFloor()
            }
            val t2 = Thread {
                start.await()
                c.onPeerRequest()
            }
            t1.start()
            t2.start()
            start.countDown()
            t1.join(5000)
            t2.join(5000)
            // Assert the workers actually FINISHED (round-7 L25): a
            // wedged thread must fail loudly — without this, the
            // surviving thread alone can satisfy the state assertions
            // below and the race goes unobserved.
            assertFalse("requestFloor worker wedged", t1.isAlive)
            assertFalse("onPeerRequest worker wedged", t2.isAlive)
            val peerHolds = c.holder == FloorController.Holder.PEER
            val selfPending = c.selfRequestPending
            assertFalse(
                "both sides granted: holder=PEER with selfRequestPending=true",
                peerHolds && selfPending,
            )
            assertTrue(
                "one side must win arbitration",
                (peerHolds && !selfPending) || (!peerHolds && selfPending),
            )
        }
    }
}
