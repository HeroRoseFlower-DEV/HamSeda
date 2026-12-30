package com.hamseda.walkie.data.msg

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.hamseda.walkie.data.security.DecryptCache
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Room DAO verification on a real Android runtime (emulator in CI):
 * transactional outbox, idempotent inbox, forward-only state transitions.
 */
@RunWith(AndroidJUnit4::class)
class MessageDaoTest {

    private lateinit var db: MessageDatabase
    private lateinit var dao: MessageDao

    @Before
    fun createDb() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            MessageDatabase::class.java,
        ).allowMainThreadQueries().build()
        dao = db.messageDao()
    }

    @After
    fun closeDb() {
        db.close()
    }

    private fun msg(
        id: String,
        peerId: String = "peer1",
        fromMe: Boolean = true,
        seq: Long = 1L,
        state: Int = MessageState.QUEUED,
    ) = MessageEntity(
        id = id,
        peerId = peerId,
        peerName = SecureText("Peer"),
        isFromMe = fromMe,
        senderSeq = seq,
        body = SecureText("hello $id"),
        timestamp = 1_700_000_000_000L,
        state = state,
    )

    @Test
    fun insertOutgoing_isAtomic() = runTest {
        dao.insertOutgoing(msg("m1"), OutboxEntity("m1"))
        assertEquals(1, dao.outboxCount())
        val due = dao.dueOutbox("peer1", Long.MAX_VALUE, 10)
        assertEquals(1, due.size)
        assertEquals("m1", due[0].msgId)
        assertEquals("hello m1", due[0].body.value)
    }

    /**
     * Round-6 C1 regression: the outbox drain is scoped to the connected
     * peer. A session with peer B must neither see (and thus send) nor be
     * able to drop a message queued for peer A — before the fix the drain
     * query had no peer predicate and applied B's HELLO cursor globally,
     * leaking A's text to B or silently marking it delivered.
     */
    @Test
    fun dueOutbox_neverReturnsOtherPeersRows() = runTest {
        dao.insertOutgoing(msg("forA", peerId = "peerA", seq = 1L), OutboxEntity("forA"))
        dao.insertOutgoing(msg("forB", peerId = "peerB", seq = 1L), OutboxEntity("forB"))

        // A session with B drains only B's row.
        val forB = dao.dueOutbox("peerB", Long.MAX_VALUE, 10)
        assertEquals(listOf("forB"), forB.map { it.msgId })
        // A session with A drains only A's row.
        val forA = dao.dueOutbox("peerA", Long.MAX_VALUE, 10)
        assertEquals(listOf("forA"), forA.map { it.msgId })
        // An unknown peer drains nothing.
        assertTrue(dao.dueOutbox("peerC", Long.MAX_VALUE, 10).isEmpty())
        // Both rows are still queued afterwards: scoping must not have
        // consumed or dropped either one.
        assertEquals(2, dao.outboxCount())
    }

    /**
     * Round-6 M5 regression: the conversation list takes the latest
     * message PER PEER, so a quiet peer's thread can never fall out of a
     * global "recent N" window once other chats get busy.
     *
     * Round-7 L20: scaled past the old window size. The original test
     * used 4 messages, so a regression to any global LIMIT >= 4 would
     * have passed it; with 350 messages on peer1 alone, peer2/peer3 sit
     * outside ANY global recent-N window up to 350 and must still
     * appear.
     */
    @Test
    fun latestPerPeer_coversEveryPeer() = runTest {
        dao.insertIncomingDedup(msg("p2a", peerId = "peer2").copy(createdAt = 200L))
        dao.insertIncomingDedup(msg("p3a", peerId = "peer3").copy(createdAt = 50L))
        for (i in 1..350) {
            dao.insertIncomingDedup(msg("p1-$i", peerId = "peer1").copy(createdAt = 1_000L + i))
        }

        val latest = dao.observeLatestPerPeer().first()
        assertEquals(3, latest.size)
        // Newest activity first; one row per peer; peer1's row is its
        // LATEST message, not its first.
        assertEquals(listOf("p1-350", "p2a", "p3a"), latest.map { it.id })
    }

    @Test
    fun inboxDedup_secondInsertIsIgnored() = runTest {
        assertTrue(dao.insertIncomingDedup(msg("m2", fromMe = false)))
        assertFalse(dao.insertIncomingDedup(msg("m2", fromMe = false)))
        val conv = dao.observeConversation("peer1").first()
        assertEquals(1, conv.size)
    }

    @Test
    fun ackAdvancesForwardOnly() = runTest {
        dao.insertOutgoing(msg("m3"), OutboxEntity("m3"))
        dao.advanceToDelivered("m3")
        assertEquals(
            MessageState.DELIVERED,
            dao.observeConversation("peer1").first().single().state,
        )
        // A READ must never be downgraded by a late ACK.
        dao.setState("m3", MessageState.READ)
        dao.advanceToDelivered("m3")
        assertEquals(
            MessageState.READ,
            dao.observeConversation("peer1").first().single().state,
        )
    }

    @Test
    fun outboxRetryScheduling() = runTest {
        dao.insertOutgoing(msg("m4"), OutboxEntity("m4"))
        val future = System.currentTimeMillis() + 60_000L
        dao.scheduleOutboxRetry("m4", 2, future)
        // Not due yet.
        assertTrue(dao.dueOutbox("peer1", System.currentTimeMillis(), 10).isEmpty())
        // Due after the retry timestamp.
        assertEquals(1, dao.dueOutbox("peer1", future + 1, 10).size)
    }

    @Test
    fun maxSeqTracksPerDirection() = runTest {
        dao.insertOutgoing(msg("a", seq = 1L), OutboxEntity("a"))
        dao.insertOutgoing(msg("b", seq = 2L), OutboxEntity("b"))
        dao.insertIncomingDedup(msg("c", fromMe = false, seq = 5L))
        assertEquals(2L, dao.maxOwnSeq("peer1"))
        assertEquals(5L, dao.maxPeerSeq("peer1"))
    }

    @Test
    fun outgoingSequenceStaysMonotonicAfterLocalDeletion() = runTest {
        assertEquals(
            1L,
            dao.insertOutgoingWithNextSequence(msg("seq-1", seq = 0L), OutboxEntity("seq-1")),
        )
        assertEquals(
            2L,
            dao.insertOutgoingWithNextSequence(msg("seq-2", seq = 0L), OutboxEntity("seq-2")),
        )

        // Deleting the latest outgoing message must not release its sequence.
        assertEquals(1, dao.deleteMessageLocally("peer1", "seq-2"))
        assertEquals(
            3L,
            dao.insertOutgoingWithNextSequence(msg("seq-3", seq = 0L), OutboxEntity("seq-3")),
        )
        assertEquals(3L, dao.lastOwnSeq("peer1"))
        assertEquals(3L, dao.maxOwnSeq("peer1"))
    }

    @Test
    fun unreadCountsAndMarkRead() = runTest {
        dao.insertIncomingDedup(msg("u1", fromMe = false))
        dao.insertIncomingDedup(msg("u2", fromMe = false))
        val unread = dao.observeUnread().first()
        assertEquals(1, unread.size)
        assertEquals(2, unread[0].unread)
        assertEquals(listOf("u1", "u2"), dao.unreadIncomingIds("peer1").sorted())
        dao.markPeerRead("peer1")
        assertTrue(dao.observeUnread().first().isEmpty())
    }

    @Test
    fun peer_upsertAndObserve() = runTest {
        val fp = "aa".repeat(32)
        dao.upsertPeer(PeerEntity(fingerprint = fp, displayName = SecureText("Ali")))
        val got = dao.getPeer(fp)
        assertEquals("Ali", got?.displayName?.value)
        // Latest received name wins (REPLACE).
        dao.upsertPeer(PeerEntity(fingerprint = fp, displayName = SecureText("Ali R.")))
        assertEquals("Ali R.", dao.getPeer(fp)?.displayName?.value)
        // Denormalized message names follow the profile.
        dao.insertOutgoing(msg("m9", peerId = fp), OutboxEntity("m9"))
        dao.updatePeerName(fp, SecureText("Ali R."))
        val conv = dao.observeConversation(fp).first()
        assertTrue(conv.all { it.peerName.value == "Ali R." })
    }

    private suspend fun stateOf(id: String, peerId: String = "peer1"): Int =
        dao.observeConversation(peerId).first().single { it.id == id }.state

    @Test
    fun ackDelivered_isAtomicAndForwardOnly() = runTest {
        dao.insertOutgoing(msg("a1"), OutboxEntity("a1"))
        dao.ackDelivered("a1")
        // Both writes happened: outbox drained AND state advanced.
        assertEquals(0, dao.outboxCount())
        assertEquals(MessageState.DELIVERED, stateOf("a1"))
        // A READ is never downgraded by a (late/duplicate) ACK.
        dao.setState("a1", MessageState.READ)
        dao.ackDelivered("a1")
        assertEquals(MessageState.READ, stateOf("a1"))
    }

    @Test
    fun failOutbox_isAtomic() = runTest {
        dao.insertOutgoing(msg("f1"), OutboxEntity("f1"))
        dao.failOutbox("f1")
        assertEquals(0, dao.outboxCount())
        assertEquals(MessageState.FAILED, stateOf("f1"))
    }

    /**
     * Round-7 M4 regression: failing the outbox must never downgrade a
     * message that already reached DELIVERED or READ — an inbound read
     * receipt does not take the engine's send mutex, so it can land
     * after a drain pass decided this row exceeded its attempts. The
     * outbox row is still removed (delivery obligation ends).
     */
    @Test
    fun failOutbox_neverDowngradesDeliveredOrRead() = runTest {
        dao.insertOutgoing(msg("f2", state = MessageState.DELIVERED), OutboxEntity("f2"))
        dao.failOutbox("f2")
        assertEquals(MessageState.DELIVERED, stateOf("f2"))

        dao.insertOutgoing(msg("f3", state = MessageState.READ), OutboxEntity("f3"))
        dao.failOutbox("f3")
        assertEquals(MessageState.READ, stateOf("f3"))

        // Both outbox rows were still deleted.
        assertEquals(0, dao.outboxCount())
        // SENT (not yet delivered) still fails normally.
        dao.insertOutgoing(msg("f4", state = MessageState.SENT), OutboxEntity("f4"))
        dao.failOutbox("f4")
        assertEquals(MessageState.FAILED, stateOf("f4"))
    }

    /**
     * Round-7 L4: markReadByIds marks exactly the given ids — a message
     * that arrived after the caller's snapshot stays unread (no receipt
     * was sent for it), and outgoing rows are never touched.
     */
    @Test
    fun markReadByIds_marksExactlyTheSnapshot() = runTest {
        dao.insertIncomingDedup(msg("k1", fromMe = false, state = MessageState.DELIVERED))
        dao.insertIncomingDedup(msg("k2", fromMe = false, state = MessageState.DELIVERED))
        dao.markReadByIds(listOf("k1"))
        val conv = dao.observeConversation("peer1").first().associateBy { it.id }
        assertEquals(MessageState.READ, conv.getValue("k1").state)
        assertEquals(MessageState.DELIVERED, conv.getValue("k2").state)
        // Outgoing ids are ignored even when listed.
        dao.insertOutgoing(msg("k3"), OutboxEntity("k3"))
        dao.markReadByIds(listOf("k3"))
        assertEquals(MessageState.QUEUED, stateOf("k3"))
    }

    @Test
    fun markReadByIds_batchesBeyondLegacySqliteBindLimit() = runTest {
        val ids = (1..1_100).map { "bulk-$it" }
        ids.forEach { id ->
            dao.insertIncomingDedup(msg(id, fromMe = false, state = MessageState.DELIVERED))
        }

        assertEquals(ids.size, dao.markReadByIds(ids))
        val remaining = dao.observeConversation("peer1").first()
            .count { it.state != MessageState.READ }
        assertEquals(0, remaining)
    }

    @Test
    fun advanceToSent_neverDowngrades() = runTest {
        dao.insertOutgoing(msg("s1"), OutboxEntity("s1"))
        dao.advanceToSent("s1")
        assertEquals(MessageState.SENT, stateOf("s1"))
        // A resend racing a delivered/read receipt must not move it back.
        dao.setState("s1", MessageState.DELIVERED)
        dao.advanceToSent("s1")
        assertEquals(MessageState.DELIVERED, stateOf("s1"))
        dao.setState("s1", MessageState.READ)
        dao.advanceToSent("s1")
        assertEquals(MessageState.READ, stateOf("s1"))
    }

    @Test
    fun markReadByPeer_onlyAdvancesOwnOutgoing() = runTest {
        // Own SENT message -> READ.
        dao.insertOutgoing(msg("r1", state = MessageState.SENT), OutboxEntity("r1"))
        dao.markReadByPeer("r1")
        assertEquals(MessageState.READ, stateOf("r1"))
        // Idempotent: already READ stays READ.
        dao.markReadByPeer("r1")
        assertEquals(MessageState.READ, stateOf("r1"))
        // Incoming messages are never touched by a peer's read receipt.
        dao.insertIncomingDedup(msg("r2", fromMe = false, state = MessageState.DELIVERED))
        dao.markReadByPeer("r2")
        assertEquals(MessageState.DELIVERED, stateOf("r2"))
        // FAILED is terminal: a read receipt must not resurrect it.
        dao.insertOutgoing(msg("r3", state = MessageState.FAILED), OutboxEntity("r3"))
        dao.markReadByPeer("r3")
        assertEquals(MessageState.FAILED, stateOf("r3"))
        // Unknown id: no-op, no crash.
        dao.markReadByPeer("no-such-id")
    }

    @Test
    fun chatActions_persistFlagsReactionsAndCascadeLocalDelete() = runTest {
        dao.insertOutgoing(msg("actions"), OutboxEntity("actions"))
        assertEquals(1, dao.setPinned("peer1", "actions", true))
        assertEquals(1, dao.setStarred("peer1", "actions", true))
        val row = dao.getMessage("actions")
        assertTrue(row?.isPinned == true)
        assertTrue(row?.isStarred == true)

        dao.upsertReaction(
            MessageReactionEntity(
                peerId = "peer1",
                messageId = "actions",
                reactorId = MessageReactionEntity.LOCAL_REACTOR_ID,
                emoji = "👍",
                updatedAt = 123L,
            ),
        )
        assertEquals(1, dao.observeReactions("peer1").first().size)
        assertEquals(1, dao.deleteMessageLocally("peer1", "actions"))
        assertNull(dao.getMessage("actions"))
        assertTrue(dao.observeReactions("peer1").first().isEmpty())
        assertEquals(0, dao.outboxCount())
    }

    @Test
    fun updatePeerPhoto_linksOnlyOnHashMatch() = runTest {
        val fp = "bb".repeat(32)
        val h1 = ByteArray(32) { 1 }
        val h2 = ByteArray(32) { 2 }
        dao.upsertPeer(PeerEntity(fingerprint = fp, displayName = SecureText("Ali"), photoHash = h1))
        // Matching hash: links, returns 1.
        assertEquals(1, dao.updatePeerPhoto(fp, "/p/1.jpg", 1000L, h1))
        assertEquals("/p/1.jpg", dao.getPeer(fp)?.photoPath)
        // A PROFILE frame changed the hash mid-transfer. The real
        // onProfileFrame resets photoPath to null on hash change; the stale
        // conditional update must then be a no-op (returns 0) and must not
        // re-link anything.
        dao.upsertPeer(
            PeerEntity(
                fingerprint = fp,
                displayName = SecureText("Ali"),
                photoHash = h2,
                photoPath = null,
                lastSeen = 2000L,
            ),
        )
        assertEquals(0, dao.updatePeerPhoto(fp, "/p/2.jpg", 2000L, h1))
        assertNull(dao.getPeer(fp)?.photoPath)
        assertTrue(dao.getPeer(fp)?.photoHash.contentEquals(h2) == true)
        // A fresh transfer under the new hash links again.
        assertEquals(1, dao.updatePeerPhoto(fp, "/p/2.jpg", 3000L, h2))
        assertEquals("/p/2.jpg", dao.getPeer(fp)?.photoPath)
        // Unknown peer: no-op.
        assertEquals(0, dao.updatePeerPhoto("zz", "/p/3.jpg", 4000L, h1))
    }

    /**
     * Pass-3 tombstone regression: deleting a received message must not
     * punch a gap in the HELLO watermark. Before v6 the watermark was
     * derived from surviving message rows, so the sender resent the
     * deleted message on every reconnect and the watermark never
     * advanced past the gap.
     */
    @Test
    fun watermark_survivesLocalDeletion() = runTest {
        for (seq in 1L..3L) {
            assertTrue(dao.insertIncomingDedup(msg("in-$seq", fromMe = false, seq = seq)))
        }
        assertEquals(3L, dao.receivedWatermark("peer1"))

        assertEquals(1, dao.deleteMessageLocally("peer1", "in-2"))
        // Message row gone, tombstone (and watermark) intact.
        assertNull(dao.getMessageMeta("in-2"))
        assertEquals(listOf(1L, 2L, 3L), dao.receivedSeqs("peer1"))
        assertEquals(3L, dao.receivedWatermark("peer1"))

        // Redelivery of the deleted message is deduped, not re-stored.
        assertFalse(dao.insertIncomingDedup(msg("in-2", fromMe = false, seq = 2L)))
        assertNull(dao.getMessageMeta("in-2"))
        assertEquals(3L, dao.receivedWatermark("peer1"))
    }

    @Test
    fun watermark_gapAndMissingAnchor() = runTest {
        dao.insertIncomingDedup(msg("g2", fromMe = false, seq = 2L))
        dao.insertIncomingDedup(msg("g3", fromMe = false, seq = 3L))
        // No seq 1: nothing may be advertised.
        assertEquals(0L, dao.receivedWatermark("peer1"))
        dao.insertIncomingDedup(msg("g1", fromMe = false, seq = 1L))
        dao.insertIncomingDedup(msg("g5", fromMe = false, seq = 5L))
        // Gap at 4 stops the watermark at 3.
        assertEquals(3L, dao.receivedWatermark("peer1"))
        assertEquals(0L, dao.receivedWatermark("unknown-peer"))
    }

    /**
     * A duplicate frame must not fabricate tombstone progress for a
     * peer/seq that does not match the original receipt (UUID collision
     * from another peer), while a legacy (pre-v6) inbox row heals.
     */
    @Test
    fun duplicateHeal_requiresMatchingOrigin() = runTest {
        dao.insertIncomingDedup(msg("dup", fromMe = false, seq = 1L))
        dao.deleteMessageLocally("peer1", "dup")
        // Same id claimed by another peer at seq 9: no tombstone.
        assertFalse(dao.healReceivedTombstone("dup", "peer2", 9L))
        assertEquals(0L, dao.receivedWatermark("peer2"))
        // Matching origin heals (already recorded here, still true).
        assertTrue(dao.healReceivedTombstone("dup", "peer1", 1L))
        assertEquals(1L, dao.receivedWatermark("peer1"))
        // Unknown id: nothing to heal.
        assertFalse(dao.healReceivedTombstone("nope", "peer1", 2L))
    }

    /**
     * Pass-3 corruption isolation: one undecryptable row must not kill
     * the conversation Flow or block metadata actions (including
     * deleting the corrupt row itself).
     */
    @Test
    fun corruptRow_isIsolatedInRawReads() = runTest {
        dao.insertIncomingDedup(msg("good", fromMe = false, seq = 1L))
        dao.insertIncomingDedup(msg("bad", fromMe = false, seq = 2L))
        db.openHelper.writableDatabase.execSQL(
            "UPDATE messages SET body = 'hsenc1:not-real-ciphertext' WHERE id = 'bad'",
        )

        val rows = dao.observeConversationWindowRaw("peer1", 100).first()
        assertEquals(listOf("good", "bad"), rows.map { it.id })
        assertEquals("hello good", DecryptCache.shared.decryptOrNull(rows[0].bodyCipher))
        assertNull(DecryptCache.shared.decryptOrNull(rows[1].bodyCipher))

        // Metadata path never decrypts: the corrupt row stays deletable.
        assertEquals("peer1", dao.getMessageMeta("bad")?.peerId)
        assertEquals(1, dao.deleteMessageLocally("peer1", "bad"))
        // Latest-per-peer raw read also survives.
        assertEquals(1, dao.observeLatestPerPeerRaw().first().size)
    }

    @Test
    fun conversationWindow_returnsNewestOldestFirst() = runTest {
        for (i in 1..10) {
            dao.insertIncomingDedup(
                msg("w$i", fromMe = false, seq = i.toLong()).copy(createdAt = i.toLong()),
            )
        }
        val window = dao.observeConversationWindowRaw("peer1", 3).first()
        assertEquals(listOf("w8", "w9", "w10"), window.map { it.id })
        // A window above the history size returns everything.
        assertEquals(10, dao.observeConversationWindowRaw("peer1", 1_000).first().size)
    }

    @Test
    fun unreadIncomingIds_isCappedOldestFirst() = runTest {
        for (i in 1..5) {
            dao.insertIncomingDedup(
                msg("u$i", fromMe = false, seq = i.toLong()).copy(createdAt = i.toLong()),
            )
        }
        assertEquals(listOf("u1", "u2"), dao.unreadIncomingIds("peer1", limit = 2))
        assertEquals(5, dao.unreadIncomingIds("peer1").size)
    }

    @Test
    fun attachmentAndPhotoPaths_feedOrphanGc() = runTest {
        dao.insertOutgoing(
            msg("att").copy(attachmentPath = "/files/attachments/outgoing/att.bin"),
            OutboxEntity("att"),
        )
        dao.insertOutgoing(msg("plain", seq = 2L), OutboxEntity("plain"))
        assertEquals(
            listOf("/files/attachments/outgoing/att.bin"),
            dao.attachmentPaths(),
        )
        val fp = "cc".repeat(32)
        dao.upsertPeer(
            PeerEntity(
                fingerprint = fp,
                displayName = SecureText("Ali"),
                photoPath = "/files/profile/peers/$fp.jpg",
            ),
        )
        assertEquals(listOf("/files/profile/peers/$fp.jpg"), dao.peerPhotoPaths())
    }

    /**
     * Pass-4 pruning: covered tombstones below watermark-minus-margin
     * are deleted only after the watermark floor is persisted, so the
     * advertised HELLO watermark never regresses and keeps extending
     * as new seqs arrive.
     */
    @Test
    fun prune_advancesFloorAndWatermarkSurvivesTombstoneDeletion() = runTest {
        for (seq in 1L..10L) {
            dao.insertIncomingDedup(msg("in-$seq", fromMe = false, seq = seq))
        }
        val result = dao.pruneReceivedHistory(
            retainBehindWatermark = 3L,
            minInboxAgeMs = Long.MAX_VALUE / 2,
            keepNewestInboxRows = Int.MAX_VALUE,
            batchLimit = 100,
        )
        // Watermark 10, margin 3: tombstones 1..7 pruned, 8..10 kept.
        assertEquals(7, result.tombstonesDeleted)
        assertEquals(0, result.inboxRowsDeleted)
        assertEquals(1, result.watermarkFloorsAdvanced)
        assertEquals(listOf(8L, 9L, 10L), dao.receivedSeqs("peer1"))
        assertEquals(10L, dao.receivedWatermarkFloor("peer1"))
        assertEquals(10L, dao.receivedWatermark("peer1"))

        // The watermark still extends contiguously above the floor,
        // and a gap above the floor still stops it.
        dao.insertIncomingDedup(msg("in-11", fromMe = false, seq = 11L))
        dao.insertIncomingDedup(msg("in-13", fromMe = false, seq = 13L))
        assertEquals(11L, dao.receivedWatermark("peer1"))
        dao.insertIncomingDedup(msg("in-12", fromMe = false, seq = 12L))
        assertEquals(13L, dao.receivedWatermark("peer1"))
    }

    /**
     * Pruning must never touch seqs above the watermark (the sender
     * may still redeliver around the gap), unknown-origin legacy
     * inbox rows, or the outbox.
     */
    @Test
    fun prune_neverTouchesAboveWatermarkUnknownOriginOrOutbox() = runTest {
        for (seq in listOf(1L, 2L, 4L, 5L)) {
            dao.insertIncomingDedup(msg("in-$seq", fromMe = false, seq = seq))
        }
        // Legacy pre-v6 inbox row: origin unknown, message long gone.
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO inbox (msgId, seenAt, peerId, senderSeq) VALUES ('legacy', 1, NULL, NULL)",
        )
        dao.insertOutgoing(msg("out-1", seq = 1L), OutboxEntity("out-1"))
        assertEquals(2L, dao.receivedWatermark("peer1"))

        val result = dao.pruneReceivedHistory(
            retainBehindWatermark = 0L,
            minInboxAgeMs = 0L,
            keepNewestInboxRows = 0,
            batchLimit = 100,
        )
        // Only the covered prefix (seq 1..2) is pruned.
        assertEquals(2, result.tombstonesDeleted)
        assertEquals(2, result.inboxRowsDeleted)
        assertEquals(listOf(4L, 5L), dao.receivedSeqs("peer1"))
        assertEquals(2L, dao.receivedWatermark("peer1"))
        assertFalse(dao.inboxContains("in-1"))
        assertTrue(dao.inboxContains("in-4"))
        assertTrue(dao.inboxContains("in-5"))
        // Unknown origin is never pruned; outbox obligation intact.
        assertTrue(dao.inboxContains("legacy"))
        assertEquals(1, dao.outboxCount())
    }

    @Test
    fun prune_withGapAtAnchorDeletesNothing() = runTest {
        dao.insertIncomingDedup(msg("in-2", fromMe = false, seq = 2L))
        dao.insertIncomingDedup(msg("in-3", fromMe = false, seq = 3L))
        val result = dao.pruneReceivedHistory(
            retainBehindWatermark = 0L,
            minInboxAgeMs = 0L,
            keepNewestInboxRows = 0,
            batchLimit = 100,
        )
        assertEquals(0, result.tombstonesDeleted)
        assertEquals(0, result.inboxRowsDeleted)
        assertEquals(listOf(2L, 3L), dao.receivedSeqs("peer1"))
        assertEquals(0L, dao.receivedWatermark("peer1"))
    }

    /**
     * Inbox rows need coverage AND (age OR count) eligibility: young
     * covered rows inside the keep-newest cap survive; each rule alone
     * can make a covered row eligible.
     */
    @Test
    fun prune_inboxAgeAndCountRules() = runTest {
        for (seq in 1L..6L) {
            dao.insertIncomingDedup(msg("in-$seq", fromMe = false, seq = seq))
        }
        val now = 1_800_000_000_000L
        // seq 1..3 seen long ago; seq 4..6 seen just now (distinct).
        db.openHelper.writableDatabase.execSQL(
            "UPDATE inbox SET seenAt = ${now - 10_000L} WHERE senderSeq <= 3",
        )
        for (seq in 4L..6L) {
            db.openHelper.writableDatabase.execSQL(
                "UPDATE inbox SET seenAt = ${now + seq} WHERE senderSeq = $seq",
            )
        }
        // Age rule only (count cap huge): old covered rows go.
        val aged = dao.pruneReceivedHistory(
            nowMs = now,
            retainBehindWatermark = 0L,
            minInboxAgeMs = 1_000L,
            keepNewestInboxRows = Int.MAX_VALUE,
            batchLimit = 100,
        )
        assertEquals(3, aged.inboxRowsDeleted)
        assertTrue(dao.inboxContains("in-6"))

        // Count rule only (age rule unreachable): beyond newest 1 goes.
        val counted = dao.pruneReceivedHistory(
            nowMs = now,
            retainBehindWatermark = 0L,
            minInboxAgeMs = Long.MAX_VALUE / 2,
            keepNewestInboxRows = 1,
            batchLimit = 100,
        )
        assertEquals(2, counted.inboxRowsDeleted)
        assertFalse(dao.inboxContains("in-4"))
        assertFalse(dao.inboxContains("in-5"))
        assertTrue(dao.inboxContains("in-6"))
        // Watermark unaffected throughout (floor persisted first pass).
        assertEquals(6L, dao.receivedWatermark("peer1"))
    }

    @Test
    fun prune_batchLimitBoundsEachPass() = runTest {
        for (seq in 1L..10L) {
            dao.insertIncomingDedup(msg("in-$seq", fromMe = false, seq = seq))
        }
        val first = dao.pruneReceivedHistory(
            retainBehindWatermark = 0L,
            minInboxAgeMs = Long.MAX_VALUE / 2,
            keepNewestInboxRows = Int.MAX_VALUE,
            batchLimit = 3,
        )
        assertEquals(3, first.tombstonesDeleted)
        val second = dao.pruneReceivedHistory(
            retainBehindWatermark = 0L,
            minInboxAgeMs = Long.MAX_VALUE / 2,
            keepNewestInboxRows = Int.MAX_VALUE,
            batchLimit = 3,
        )
        assertEquals(3, second.tombstonesDeleted)
        // Floor already advanced: second pass does not re-advance it,
        // and the watermark never regressed between passes.
        assertEquals(0, second.watermarkFloorsAdvanced)
        assertEquals(10L, dao.receivedWatermark("peer1"))
    }

    /**
     * After inbox pruning, a redelivery of a message we still hold is
     * deduped via the surviving message row (no PK throw, no
     * duplicate), and a colliding id from another peer fabricates no
     * tombstone progress.
     */
    @Test
    fun dedup_survivesInboxPruneWhileMessageSurvives() = runTest {
        for (seq in 1L..5L) {
            dao.insertIncomingDedup(msg("in-$seq", fromMe = false, seq = seq))
        }
        dao.pruneReceivedHistory(
            retainBehindWatermark = 0L,
            minInboxAgeMs = 0L,
            keepNewestInboxRows = 0,
            batchLimit = 100,
        )
        assertFalse(dao.inboxContains("in-3"))
        assertEquals(5L, dao.receivedWatermark("peer1"))

        // Redelivery: deduped, not re-stored, dedup record restored.
        assertFalse(dao.insertIncomingDedup(msg("in-3", fromMe = false, seq = 3L)))
        assertEquals(5, dao.observeConversation("peer1").first().size)
        assertTrue(dao.inboxContains("in-3"))

        // Same surviving id claimed by another peer: no progress there.
        assertFalse(
            dao.insertIncomingDedup(msg("in-4", peerId = "peer2", fromMe = false, seq = 1L)),
        )
        assertEquals(0L, dao.receivedWatermark("peer2"))
        assertTrue(dao.receivedSeqs("peer2").isEmpty())
    }

    @Test
    fun recentReactionsByParticipant_boundedNewestFirst() = runTest {
        for (i in 1..3) {
            dao.insertOutgoing(msg("r$i", seq = i.toLong()), OutboxEntity("r$i"))
        }
        fun reaction(messageId: String, reactorId: String, updatedAt: Long) =
            MessageReactionEntity("peer1", messageId, reactorId, "👍", updatedAt)
        dao.upsertReaction(reaction("r1", MessageReactionEntity.LOCAL_REACTOR_ID, 1L))
        dao.upsertReaction(reaction("r2", MessageReactionEntity.LOCAL_REACTOR_ID, 3L))
        dao.upsertReaction(reaction("r3", MessageReactionEntity.LOCAL_REACTOR_ID, 2L))
        // The peer's own reaction is not part of our replay candidates.
        dao.upsertReaction(reaction("r1", "peer1", 99L))

        val recent = dao.recentReactionsByParticipant(
            "peer1",
            MessageReactionEntity.LOCAL_REACTOR_ID,
            limit = 2,
        )
        assertEquals(listOf("r2", "r3"), recent.map { it.messageId })
    }

    @Test
    fun updatePeerPhotoState_preservesNameCiphertext() = runTest {
        val fp = "dd".repeat(32)
        dao.upsertPeer(PeerEntity(fingerprint = fp, displayName = SecureText("Ali")))
        val before = dao.getPeerRaw(fp)?.displayNameCipher
        assertEquals(1, dao.updatePeerPhotoState(fp, ByteArray(32) { 7 }, null, 42L))
        val after = dao.getPeerRaw(fp)
        assertEquals(before, after?.displayNameCipher)
        assertEquals("Ali", dao.getPeer(fp)?.displayName?.value)
        assertEquals(42L, after?.lastSeen)
    }
}
