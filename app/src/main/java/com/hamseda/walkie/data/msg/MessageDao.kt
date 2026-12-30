package com.hamseda.walkie.data.msg

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/** One outbox row joined with its message, for the drain worker. */
data class OutboxItem(
    val msgId: String,
    val peerId: String,
    val senderSeq: Long,
    val body: SecureText,
    val replyToMessageId: String?,
    val attachmentPath: String?,
    val attachmentName: SecureText?,
    val attachmentMimeType: String?,
    val attachmentSizeBytes: Long?,
    val attachmentSha256: String?,
    val timestamp: Long,
    val attempts: Int,
    val nextRetryAt: Long,
)

/** Per-peer unread badge counts for the conversation list. */
data class UnreadRow(
    val peerId: String,
    val unread: Int,
)

@Dao
interface MessageDao {
    // ---------------------------------------------------------- transactional

    /**
     * Stores an outgoing message AND its outbox row atomically: a message is
     * never visible without a delivery obligation, and never queued without
     * being visible.
     */
    @Transaction
    suspend fun insertOutgoing(msg: MessageEntity, outbox: OutboxEntity) {
        require(msg.isFromMe) { "only outgoing messages belong in the outbox" }
        require(msg.senderSeq > 0L) { "outgoing message sequence must be positive" }
        require(msg.id == outbox.msgId) { "message and outbox ids must match" }
        insertMessage(msg)
        insertOutbox(outbox)
        val current = lastOwnSeq(msg.peerId) ?: 0L
        if (msg.senderSeq > current) {
            upsertPeerSequence(PeerSequenceEntity(msg.peerId, msg.senderSeq))
        }
    }

    /**
     * Allocates the next per-peer sender sequence and persists the message,
     * outbox row, and high-water mark in ONE transaction. A crash cannot
     * consume a sequence without creating its delivery obligation.
     */
    @Transaction
    suspend fun insertOutgoingWithNextSequence(
        msg: MessageEntity,
        outbox: OutboxEntity,
    ): Long {
        require(msg.isFromMe) { "only outgoing messages allocate local sequences" }
        require(msg.id == outbox.msgId) { "message and outbox ids must match" }
        // Reconcile with existing rows as a defensive backstop if a future
        // code path or an older build inserted a message without the ledger.
        val previous = lastOwnSeq(msg.peerId) ?: (maxOwnSeq(msg.peerId) ?: 0L)
        require(previous >= 0L && previous < Long.MAX_VALUE) {
            "outgoing message sequence is exhausted or invalid"
        }
        val next = previous + 1L
        upsertPeerSequence(PeerSequenceEntity(msg.peerId, next))
        insertMessage(msg.copy(senderSeq = next))
        insertOutbox(outbox)
        return next
    }

    /**
     * Idempotent receive: returns the row id, or -1 if this msgId was seen
     * before. Callers must still ACK duplicates (at-least-once sender).
     */
    @Transaction
    suspend fun insertIncomingDedup(msg: MessageEntity): Boolean {
        val inboxRow = insertInbox(InboxEntity(msg.id))
        if (inboxRow == -1L) return false
        insertMessage(msg)
        return true
    }

    // -------------------------------------------------------------- inserts

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertMessage(msg: MessageEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertInbox(entry: InboxEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOutbox(entry: OutboxEntity)

    // ---------------------------------------------------------------- outbox

    /**
     * Due outbox rows for ONE peer only. Delivery is strictly per-peer:
     * senderSeq spaces are independent per peer, and a queued text must
     * never be drained onto another peer's session (it would deliver A's
     * private message to B, or be dropped as "already seen" by B's HELLO
     * cursor). The drain in MessagingEngine relies on this predicate.
     */
    @Query(
        "SELECT m.id AS msgId, m.peerId AS peerId, m.senderSeq AS senderSeq, " +
            "m.body AS body, m.replyToMessageId AS replyToMessageId, " +
            "m.attachmentPath AS attachmentPath, m.attachmentName AS attachmentName, " +
            "m.attachmentMimeType AS attachmentMimeType, m.attachmentSizeBytes AS attachmentSizeBytes, " +
            "m.attachmentSha256 AS attachmentSha256, m.timestamp AS timestamp, o.attempts AS attempts, " +
            "o.nextRetryAt AS nextRetryAt " +
            "FROM outbox o INNER JOIN messages m ON o.msgId = m.id " +
            "WHERE m.peerId = :peerId AND o.nextRetryAt <= :now " +
            "ORDER BY m.senderSeq ASC LIMIT :limit",
    )
    suspend fun dueOutbox(peerId: String, now: Long, limit: Int): List<OutboxItem>

    @Query("DELETE FROM outbox WHERE msgId = :msgId")
    suspend fun deleteOutbox(msgId: String)

    /**
     * Atomically removes the outbox entry and advances the message state.
     * The two writes must not be separated: a crash between them would leave
     * the message queued forever (first) or lose the redelivery guard (second).
     */
    @Transaction
    suspend fun ackDelivered(msgId: String) {
        deleteOutbox(msgId)
        advanceToDelivered(msgId)
    }

    @Transaction
    suspend fun failOutbox(msgId: String) {
        deleteOutbox(msgId)
        advanceToFailed(msgId)
    }

    /**
     * Advances to FAILED only from QUEUED/SENT. The state write must be
     * forward-only like every other transition here: inbound receipts
     * (onAck/onRead) do not take the engine's send mutex, so a message
     * can reach DELIVERED/READ after a drain pass decided to fail it —
     * an unconditional write would then flip a delivered+read message
     * back to FAILED (round-7 M4). Failing still deletes the outbox row
     * (see [failOutbox]): the delivery obligation ends either way.
     */
    @Query(
        "UPDATE messages SET state = " + MessageState.FAILED +
            " WHERE id = :msgId AND state < " + MessageState.DELIVERED,
    )
    suspend fun advanceToFailed(msgId: String)

    @Query("UPDATE outbox SET attempts = :attempts, nextRetryAt = :nextRetryAt WHERE msgId = :msgId")
    suspend fun scheduleOutboxRetry(msgId: String, attempts: Int, nextRetryAt: Long)

    /**
     * Manual retry of a FAILED message: back to QUEUED with a fresh
     * outbox row (attempts reset, due immediately), atomically. The
     * state write is conditional on still being FAILED, so a concurrent
     * delete/ACK cannot be resurrected into the outbox. Returns false
     * when the message was not in FAILED state.
     */
    @Transaction
    suspend fun requeueFailed(msgId: String): Boolean {
        if (resetFailedToQueued(msgId) == 0) return false
        insertOutbox(OutboxEntity(msgId = msgId))
        return true
    }

    @Query(
        "UPDATE messages SET state = " + MessageState.QUEUED +
            " WHERE id = :msgId AND isFromMe = 1 AND state = " + MessageState.FAILED,
    )
    suspend fun resetFailedToQueued(msgId: String): Int

    /**
     * Whether this id was ever fully received (dedup inbox), even if the
     * message itself was later deleted locally. Lets the engine ACK a
     * resent attachment at START instead of re-transferring it.
     */
    @Query("SELECT COUNT(*) FROM inbox WHERE msgId = :msgId")
    suspend fun inboxCount(msgId: String): Int

    suspend fun inboxContains(msgId: String): Boolean = inboxCount(msgId) > 0

    @Query("SELECT COUNT(*) FROM outbox")
    suspend fun outboxCount(): Int

    // ----------------------------------------------------------------- state

    @Query("UPDATE messages SET state = :state WHERE id = :msgId")
    suspend fun setState(msgId: String, state: Int)

    /**
     * Advances to SENT only from QUEUED (a READ/DELIVERED must never be
     * downgraded by a resend that raced the ACK/read receipt).
     */
    @Query(
        "UPDATE messages SET state = " + MessageState.SENT +
            " WHERE id = :msgId AND state < " + MessageState.SENT,
    )
    suspend fun advanceToSent(msgId: String)

    /**
     * Advances to DELIVERED only if the message has not already moved past
     * it (a READ must never be downgraded by a late ACK).
     */
    @Query(
        "UPDATE messages SET state = " + MessageState.DELIVERED +
            " WHERE id = :msgId AND state < " + MessageState.DELIVERED,
    )
    suspend fun advanceToDelivered(msgId: String)

    /**
     * Applies a peer's MSG_READ receipt. Guarded so a remote peer can only
     * move OUR OWN outgoing messages forward to READ: incoming messages,
     * terminal FAILED rows, and unknown ids are never touched.
     */
    @Query(
        "UPDATE messages SET state = " + MessageState.READ +
            " WHERE id = :msgId AND isFromMe = 1 AND state < " + MessageState.READ,
    )
    suspend fun markReadByPeer(msgId: String)

    @Query(
        "SELECT id FROM messages WHERE peerId = :peerId AND isFromMe = 0 " +
            "AND state < " + MessageState.READ + " ORDER BY createdAt ASC",
    )
    suspend fun unreadIncomingIds(peerId: String): List<String>

    /**
     * Marks ALL of this peer's incoming messages READ — including any
     * that arrived after the caller's unread snapshot was taken. The
     * engine's visible-chat path uses [markReadByIds] instead, so local
     * read state covers exactly the set receipts were sent for
     * (round-7 L4); this bulk form remains for callers that genuinely
     * mean "everything from this peer". Returns rows changed.
     */
    @Query(
        "UPDATE messages SET state = " + MessageState.READ +
            " WHERE peerId = :peerId AND isFromMe = 0 AND state < " + MessageState.READ,
    )
    suspend fun markPeerRead(peerId: String): Int

    /**
     * Marks exactly [ids] READ (incoming only, forward-only): a message
     * inserted between the caller's snapshot and this call is NOT
     * silently marked read without a receipt having been sent for it
     * (round-7 L4). Returns rows changed.
     */
    @Transaction
    suspend fun markReadByIds(ids: List<String>): Int {
        var changed = 0
        // Android SQLite versions used on API 26–28 can enforce the
        // historical 999-variable limit. Keep each UPDATE below it.
        for (batch in ids.chunked(400)) {
            changed += markReadByIdsBatch(batch)
        }
        return changed
    }

    @Query(
        "UPDATE messages SET state = " + MessageState.READ +
            " WHERE id IN (:ids) AND isFromMe = 0 AND state < " + MessageState.READ,
    )
    suspend fun markReadByIdsBatch(ids: List<String>): Int

    @Query("SELECT MAX(senderSeq) FROM messages WHERE peerId = :peerId AND isFromMe = 1")
    suspend fun maxOwnSeq(peerId: String): Long?

    @Query("SELECT lastOwnSeq FROM peer_sequences WHERE peerId = :peerId")
    suspend fun lastOwnSeq(peerId: String): Long?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPeerSequence(sequence: PeerSequenceEntity)

    @Query("SELECT MAX(senderSeq) FROM messages WHERE peerId = :peerId AND isFromMe = 0")
    suspend fun maxPeerSeq(peerId: String): Long?

    /** All seqs received from this peer, ascending — HELLO watermark input. */
    @Query(
        "SELECT senderSeq FROM messages WHERE peerId = :peerId AND isFromMe = 0 " +
            "ORDER BY senderSeq ASC",
    )
    suspend fun receivedSeqs(peerId: String): List<Long>

    @Query("SELECT * FROM messages WHERE id = :id")
    suspend fun getMessage(id: String): MessageEntity?

    // ------------------------------------------------------------------ read

    /** One conversation's messages, oldest first. */
    @Query("SELECT * FROM messages WHERE peerId = :peerId ORDER BY createdAt ASC, id ASC")
    fun observeConversation(peerId: String): Flow<List<MessageEntity>>

    /**
     * The latest message of EVERY peer (one row per peer), newest first.
     * The conversation list is built from this — a global "recent N"
     * window would silently drop a peer's whole thread once N newer
     * messages exist elsewhere.
     */
    @Query(
        "SELECT * FROM messages m WHERE m.id = (" +
            "SELECT id FROM messages WHERE peerId = m.peerId " +
            "ORDER BY createdAt DESC, id DESC LIMIT 1" +
            ") ORDER BY m.createdAt DESC, m.id DESC",
    )
    fun observeLatestPerPeer(): Flow<List<MessageEntity>>

    @Query(
        "SELECT peerId, COUNT(*) AS unread FROM messages " +
            "WHERE isFromMe = 0 AND state < " + MessageState.READ +
            " GROUP BY peerId",
    )
    fun observeUnread(): Flow<List<UnreadRow>>


    // ------------------------------------------------------- local chat actions

    @Query("UPDATE messages SET isPinned = :pinned WHERE id = :msgId AND peerId = :peerId")
    suspend fun setPinned(peerId: String, msgId: String, pinned: Boolean): Int

    @Query("UPDATE messages SET isStarred = :starred WHERE id = :msgId AND peerId = :peerId")
    suspend fun setStarred(peerId: String, msgId: String, starred: Boolean): Int

    /** Local deletion cascades to its reactions and pending outbox row. */
    @Query("DELETE FROM messages WHERE id = :msgId AND peerId = :peerId")
    suspend fun deleteMessageLocally(peerId: String, msgId: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertReaction(reaction: MessageReactionEntity)

    @Query("SELECT * FROM message_reactions WHERE peerId = :peerId ORDER BY updatedAt ASC")
    fun observeReactions(peerId: String): Flow<List<MessageReactionEntity>>

    @Query(
        "SELECT * FROM message_reactions WHERE peerId = :peerId " +
            "AND reactorId = :reactorId ORDER BY updatedAt ASC",
    )
    suspend fun reactionsByParticipant(peerId: String, reactorId: String): List<MessageReactionEntity>

    @Query("SELECT * FROM message_reactions WHERE messageId = :messageId AND reactorId = :reactorId")
    suspend fun getReaction(messageId: String, reactorId: String): MessageReactionEntity?

    // ----------------------------------------------------------------- peers

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPeer(peer: PeerEntity)

    @Query("SELECT * FROM peers WHERE fingerprint = :fingerprint")
    suspend fun getPeer(fingerprint: String): PeerEntity?

    @Query("SELECT * FROM peers WHERE fingerprint = :fingerprint")
    fun observePeer(fingerprint: String): Flow<PeerEntity?>

    /** Refreshes the denormalized display name on a peer's messages. */
    @Query("UPDATE messages SET peerName = :name WHERE peerId = :peerId")
    suspend fun updatePeerName(peerId: String, name: SecureText)

    /**
     * Links a verified photo file to a peer without touching the other
     * columns. Used after photo reassembly so a concurrent PROFILE update
     * (new name / changed hash) is never clobbered by a stale snapshot.
     *
     * The link is conditional on [expectedHash]: a PROFILE frame that
     * changed or removed the photo between the save and this update makes
     * it a no-op (returns 0) instead of linking a stale file — this closes
     * the check-then-set race atomically in SQLite. Returns the number of
     * rows updated.
     */
    @Query(
        "UPDATE peers SET photoPath = :photoPath, lastSeen = :lastSeen " +
            "WHERE fingerprint = :fingerprint AND photoHash = :expectedHash",
    )
    suspend fun updatePeerPhoto(
        fingerprint: String,
        photoPath: String?,
        lastSeen: Long,
        expectedHash: ByteArray,
    ): Int
}
