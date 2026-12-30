package com.hamseda.walkie.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the stale-endpoint and commit-flip fixes:
 * a peer endpoint is only ever usable by the exact session object it
 * was tagged with, and a committing/committed upload ticket can never
 * be flipped to FAILED by close/cancel.
 */
class LocalSendSessionGateTest {

    // ------------------------------------------------ SessionTaggedEndpoint

    @Test
    fun earlyEndpointIsAdoptedBySameSessionObject() {
        val gate = SessionTaggedEndpoint<String>()
        val session = Any()
        // Frame dequeued before onSessionStarted: held pending, not usable yet.
        assertTrue(gate.offer(session, "peer-a", "endpoint-a"))
        assertNull(gate.currentFor(session))

        val adopted = gate.beginSession(session, "peer-a", acceptEndpoint = true)
        assertEquals("endpoint-a", adopted)
        assertEquals("endpoint-a", gate.currentFor(session))
        assertTrue(
            gate.isReadyFor(session, sessionActive = true, wifiDirect = true, localServerReady = true),
        )
    }

    @Test
    fun pendingEndpointFromPreviousSessionIsClearedOnBegin() {
        val gate = SessionTaggedEndpoint<String>()
        val oldSession = Any()
        val newSession = Any()
        assertTrue(gate.offer(oldSession, "peer-a", "stale-endpoint"))

        // Next session is a different object: stale endpoint must not carry over.
        assertNull(gate.beginSession(newSession, "peer-a", acceptEndpoint = true))
        assertNull(gate.currentFor(newSession))
        assertNull(gate.currentFor(oldSession))
        assertFalse(
            gate.isReadyFor(newSession, sessionActive = true, wifiDirect = true, localServerReady = true),
        )
    }

    @Test
    fun pendingEndpointForDifferentPeerIsClearedOnBegin() {
        val gate = SessionTaggedEndpoint<String>()
        val session = Any()
        assertTrue(gate.offer(session, "peer-a", "endpoint-a"))
        // Same manager object reused, but the live peer is someone else.
        assertNull(gate.beginSession(session, "peer-b", acceptEndpoint = true))
        assertNull(gate.currentFor(session))
    }

    @Test
    fun staleOfferWhileAnotherSessionActiveIsRejected() {
        val gate = SessionTaggedEndpoint<String>()
        val oldSession = Any()
        val newSession = Any()
        gate.beginSession(newSession, "peer-b", acceptEndpoint = true)
        assertTrue(gate.offer(newSession, "peer-b", "endpoint-b"))

        // Late frame from the previous session must not overwrite the pin.
        assertFalse(gate.offer(oldSession, "peer-a", "stale-endpoint"))
        assertEquals("endpoint-b", gate.currentFor(newSession))
    }

    @Test
    fun bluetoothBeginClearsEndpointAndRefusesOffers() {
        val gate = SessionTaggedEndpoint<String>()
        val session = Any()
        assertTrue(gate.offer(session, "peer-a", "endpoint-a"))
        assertNull(gate.beginSession(session, "peer-a", acceptEndpoint = false))
        assertNull(gate.currentFor(session))
        assertFalse(gate.offer(session, "peer-a", "endpoint-a"))
        assertFalse(
            gate.isReadyFor(session, sessionActive = true, wifiDirect = false, localServerReady = false),
        )
    }

    @Test
    fun invalidateClearsAndRefusesLateOffers() {
        val gate = SessionTaggedEndpoint<String>()
        val session = Any()
        gate.beginSession(session, "peer-a", acceptEndpoint = true)
        assertTrue(gate.offer(session, "peer-a", "endpoint-a"))
        // onSessionStartFailed: nothing may stay pinned, late frames refused.
        gate.invalidate()
        assertNull(gate.currentFor(session))
        assertFalse(gate.offer(session, "peer-a", "endpoint-a"))
    }

    @Test
    fun clearAllDropsEndpointAndAllowsNextPending() {
        val gate = SessionTaggedEndpoint<String>()
        val first = Any()
        val second = Any()
        gate.beginSession(first, "peer-a", acceptEndpoint = true)
        assertTrue(gate.offer(first, "peer-a", "endpoint-a"))
        gate.clearAll()
        assertNull(gate.currentFor(first))
        assertFalse(gate.isActiveSession(first))

        // Next session's early frame becomes pending and is adopted.
        assertTrue(gate.offer(second, "peer-b", "endpoint-b"))
        assertEquals("endpoint-b", gate.beginSession(second, "peer-b", acceptEndpoint = true))
    }

    @Test
    fun peerReadyRequiresActiveWifiAndLocalServer() {
        val gate = SessionTaggedEndpoint<String>()
        val session = Any()
        gate.beginSession(session, "peer-a", acceptEndpoint = true)
        assertTrue(gate.offer(session, "peer-a", "endpoint-a"))
        assertFalse(gate.isReadyFor(session, false, wifiDirect = true, localServerReady = true))
        assertFalse(gate.isReadyFor(session, true, wifiDirect = false, localServerReady = true))
        assertFalse(gate.isReadyFor(session, true, wifiDirect = true, localServerReady = false))
        assertFalse(gate.isReadyFor(Any(), true, wifiDirect = true, localServerReady = true))
        assertFalse(gate.isReadyFor(null, true, wifiDirect = true, localServerReady = true))
        assertTrue(gate.isReadyFor(session, true, wifiDirect = true, localServerReady = true))
    }

    @Test
    fun clearIfCurrentOnlyClearsMatchingEndpoint() {
        val gate = SessionTaggedEndpoint<String>()
        val session = Any()
        gate.beginSession(session, "peer-a", acceptEndpoint = true)
        assertTrue(gate.offer(session, "peer-a", "endpoint-a"))
        gate.clearIfCurrent(session, "other")
        assertEquals("endpoint-a", gate.currentFor(session))
        gate.clearIfCurrent(session, "endpoint-a")
        assertNull(gate.currentFor(session))
    }

    // ------------------------------------------------ UploadTicketState

    @Test
    fun committingTicketCannotBeFailedByCloseOrCancel() {
        val ticket = UploadTicketState()
        assertTrue(ticket.tryClaim())
        assertTrue(ticket.tryBeginCommit())
        assertTrue(ticket.isCommittingOrCommitted)
        assertTrue(ticket.isInFlight)
        // close()/CANCEL racing the publish must skip this ticket.
        assertFalse(ticket.tryFail())
        ticket.markCommitted()
        assertFalse(ticket.tryFail())
        assertEquals(UploadTicketState.State.COMMITTED, ticket.current)
    }

    @Test
    fun closeWinningCasPreventsCommit() {
        val ticket = UploadTicketState()
        assertTrue(ticket.tryClaim())
        // Close/cancel fails the ticket first...
        assertTrue(ticket.tryFail())
        // ...so the upload must not publish afterwards.
        assertFalse(ticket.tryBeginCommit())
        // And the failure is reported exactly once.
        assertFalse(ticket.tryFail())
    }

    @Test
    fun commitErrorFailsTicketAndAllowsRetryClaim() {
        val ticket = UploadTicketState()
        assertTrue(ticket.tryClaim())
        assertTrue(ticket.tryBeginCommit())
        // Publishing itself threw: only the committing owner may fail it.
        assertTrue(ticket.failAfterCommitError())
        assertEquals(UploadTicketState.State.FAILED, ticket.current)
        // Token retry while the upload session still exists.
        assertTrue(ticket.tryClaim())
        assertTrue(ticket.tryBeginCommit())
        ticket.markCommitted()
        assertFalse(ticket.tryClaim())
    }

    @Test
    fun availableTicketFailsOnceAndClaimIsExclusive() {
        val ticket = UploadTicketState()
        assertTrue(ticket.tryFail())
        assertFalse(ticket.tryFail())

        val claimed = UploadTicketState()
        assertTrue(claimed.tryClaim())
        assertFalse(claimed.tryClaim())
        claimed.releaseClaim()
        assertTrue(claimed.tryClaim())
    }
}
