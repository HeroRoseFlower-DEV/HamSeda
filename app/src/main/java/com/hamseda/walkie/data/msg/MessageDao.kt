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

/**
 * Raw message row: secure columns are still ciphertext. Decoding goes
 * through DecryptCache so (a) unchanged rows are not re-decrypted on
 * every Flow emission and (b) one corrupt row yields a placeholder
 * instead of throwing inside Room's cursor mapping and killing the
 * whole Flow (which is what the SecureText converter does).
 */
data class MessageRowRaw(
    val id: String,
    val peerId: String,
    val peerNameCipher: String,
    val isFromMe: Boolean,
    val senderSeq: Long,
    val bodyCipher: String,
    val timestamp: Long,
    val replyToMessageId: String?,
    val isPinned: Boolean,
    val isStarred: Boolean,
    val attachmentPath: String?,
    val attachmentNameCipher: String?,
    val attachmentMimeType: String?,
    val attachmentSizeBytes: Long?,
    val attachmentSha256: String?,
    val state: Int,
    val createdAt: Long,
)

/** Latest message per peer plus the peer's current profile-name ciphertext. */
data class LatestConversationRowRaw(
    val id: String,
    val peerId: String,
    val peerNameCipher: String,
    val profileNameCipher: String?,
    val isFromMe: Boolean,
    val bodyCipher: String,
    val timestamp: Long,
    val attachmentNameCipher: String?,
)

/**
 * Everything callers need to authorize/route an action on a message
 * WITHOUT decrypting its body. Using getMessage() for a peerId check
 * meant one corrupt body bricked ACKs, reactions, retry and even
 * deleting the corrupt row itself.
 */
data class MessageMeta(
    val id: String,
    val peerId: String,
    val isFromMe: Boolean,
    val senderSeq: Long,
    val state: Int,
    val attachmentPath: String?,
    val attachmentNameCipher: String?,
    val attachmentMimeType: String?,
    val attachmentSizeBytes: Long?,
    val attachmentSha256: String?,
)

/** Raw peer row; displayName is still ciphertext. */
data class PeerRowRaw(
    val fingerprint: String,
    val displayNameCipher: String,
    val photoHash: ByteArray,
    val photoPath: String?,
    val lastSeen: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PeerRowRaw) return false
        return fingerprint == other.fingerprint &&
            displayNameCipher == other.displayNameCipher &&
            photoHash.contentEquals(other.photoHash) &&
            photoPath == other.photoPath && lastSeen == other.lastSeen
    }

    override fun hashCode(): Int {
        var r = fingerprint.hashCode()
        r = 31 * r + displayNameCipher.hashCode()
        r = 31 * r + photoHash.contentHashCode()
        r = 31 * r + (photoPath?.hashCode() ?: 0)
        r = 31 * r + lastSeen.hashCode()
        return r
    }
}

/** Raw outbox row joined with its message; secure columns are ciphertext. */
data class OutboxRowRaw(
    val msgId: String,
    val peerId: String,
    val senderSeq: Long,
    val bodyCipher: String,
    val replyToMessageId: String?,
    val attachmentPath: String?,
    val attachmentNameCipher: String?,
    val attachmentMimeType: String?,
    val attachmentSizeBytes: Long?,
    val attachmentSha256: String?,
    val timestamp: Long,
    val attempts: Int,
    val nextRetryAt: Long,
)

private const val MESSAGE_RAW_COLUMNS =
    "id, peerId, peerName AS peerNameCipher, isFromMe, senderSeq, " +
        "body AS bodyCipher, timestamp, replyToMessageId, isPinned, isStarred, " +
        "attachmentPath, attachmentName AS attachmentNameCipher, attachmentMimeType, " +
        "attachmentSizeBytes, attachmentSha256, state, createdAt"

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
     * Idempotent receive: returns true if newly stored, false if this
     * msgId was seen before. Callers must still ACK duplicates
     * (at-least-once sender).
     *
     * The received-seq tombstone is written in the same transaction, so
     * the HELLO watermark can never lose a seq whose message was stored
     * (or later deleted locally). On a duplicate, the tombstone is
     * re-recorded only when the frame's peer/seq match the original
     * receipt recorded in the inbox (or the inbox row predates v6 and
     * has no peer/seq — the one-time healing path for gaps punched by
     * pre-v6 local deletions).
     */
    @Transaction
    suspend fun insertIncomingDedup(msg: MessageEntity): Boolean {
        val existing = inboxEntry(msg.id)
        if (existing != null) {
            healTombstoneFor(existing, msg.peerId, msg.senderSeq)
            return false
        }
        insertInbox(InboxEntity(msg.id, peerId = msg.peerId, senderSeq = msg.senderSeq))
        insertMessage(msg)
        recordReceivedSeqFor(msg.peerId, msg.senderSeq)
        return true
    }

    /**
     * Re-records the tombstone for a redelivery whose message row is
     * gone (deleted locally), e.g. an attachment duplicate detected at
     * START before any bytes are re-transferred. Same peer/seq match
     * rule as [insertIncomingDedup]. Returns true if the tombstone is
     * now recorded.
     */
    @Transaction
    suspend fun healReceivedTombstone(msgId: String, peerId: String, senderSeq: Long): Boolean {
        val existing = inboxEntry(msgId) ?: return false
        return healTombstoneFor(existing, peerId, senderSeq)
    }

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertReceivedSeq(entry: ReceivedSeqEntity)

    @Query("SELECT * FROM inbox WHERE msgId = :msgId")
    suspend fun inboxEntry(msgId: String): InboxEntity?

    @Query("UPDATE inbox SET peerId = :peerId, senderSeq = :senderSeq WHERE msgId = :msgId")
    suspend fun backfillInboxOrigin(msgId: String, peerId: String, senderSeq: Long)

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

    /**
     * Raw form of [dueOutbox]. The drain uses this so a single corrupt
     * queued row can be quarantined (marked FAILED, message row kept)
     * instead of throwing inside the converter on every drain pass and
     * head-of-line blocking every later seq for the peer forever.
     */
    @Query(
        "SELECT m.id AS msgId, m.peerId AS peerId, m.senderSeq AS senderSeq, " +
            "m.body AS bodyCipher, m.replyToMessageId AS replyToMessageId, " +
            "m.attachmentPath AS attachmentPath, m.attachmentName AS attachmentNameCipher, " +
            "m.attachmentMimeType AS attachmentMimeType, m.attachmentSizeBytes AS attachmentSizeBytes, " +
            "m.attachmentSha256 AS attachmentSha256, m.timestamp AS timestamp, o.attempts AS attempts, " +
            "o.nextRetryAt AS nextRetryAt " +
            "FROM outbox o INNER JOIN messages m ON o.msgId = m.id " +
            "WHERE m.peerId = :peerId AND o.nextRetryAt <= :now " +
            "ORDER BY m.senderSeq ASC LIMIT :limit",
    )
    suspend fun dueOutboxRaw(peerId: String, now: Long, limit: Int): List<OutboxRowRaw>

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

    /**
     * Oldest unread incoming ids, capped at [limit]: a huge unread
     * backlog must not materialize (and then emit one read-receipt
     * frame per id) in a single pass. Callers re-invoke while the chat
     * stays visible, draining batch by batch; normal backlogs are
     * far below the cap and behave exactly as before.
     */
    @Query(
        "SELECT id FROM messages WHERE peerId = :peerId AND isFromMe = 0 " +
            "AND state < " + MessageState.READ + " ORDER BY createdAt ASC, id ASC LIMIT :limit",
    )
    suspend fun unreadIncomingIds(peerId: String, limit: Int = 1_000): List<String>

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

    /**
     * All seqs ever received from this peer, ascending, from the
     * tombstone table — local deletion of a message must not remove
     * its seq here (that punched permanent HELLO watermark gaps).
     */
    @Query(
        "SELECT senderSeq FROM received_seqs WHERE peerId = :peerId " +
            "ORDER BY senderSeq ASC",
    )
    suspend fun receivedSeqs(peerId: String): List<Long>

    /**
     * Contiguous HELLO watermark computed in SQL over the tombstones:
     * the largest N such that every seq 1..N was received, 0 when seq 1
     * itself is missing. Equivalent to
     * MessagingEngine.contiguousWatermark(receivedSeqs(peerId)) without
     * materializing the full history on every session setup.
     */
    @Query(
        "SELECT CASE WHEN NOT EXISTS (" +
            "SELECT 1 FROM received_seqs WHERE peerId = :peerId AND senderSeq = 1" +
            ") THEN 0 ELSE COALESCE((" +
            "SELECT MIN(r.senderSeq) FROM received_seqs r " +
            "WHERE r.peerId = :peerId AND r.senderSeq < 9223372036854775807 AND NOT EXISTS (" +
            "SELECT 1 FROM received_seqs n " +
            "WHERE n.peerId = r.peerId AND n.senderSeq = r.senderSeq + 1" +
            ")), 0) END",
    )
    suspend fun receivedWatermark(peerId: String): Long

    @Query("SELECT * FROM messages WHERE id = :id")
    suspend fun getMessage(id: String): MessageEntity?

    /** Metadata-only lookup; never decrypts. Prefer this over [getMessage]. */
    @Query(
        "SELECT id, peerId, isFromMe, senderSeq, state, attachmentPath, " +
            "attachmentName AS attachmentNameCipher, attachmentMimeType, " +
            "attachmentSizeBytes, attachmentSha256 FROM messages WHERE id = :id",
    )
    suspend fun getMessageMeta(id: String): MessageMeta?

    /** Every attachment file path referenced by a message row (GC input). */
    @Query("SELECT attachmentPath FROM messages WHERE attachmentPath IS NOT NULL")
    suspend fun attachmentPaths(): List<String>

    /** Every peer photo path referenced by a peer row (GC input). */
    @Query("SELECT photoPath FROM peers WHERE photoPath IS NOT NULL")
    suspend fun peerPhotoPaths(): List<String>

    // ------------------------------------------------------------------ read

    /**
     * One conversation's messages, oldest first. Legacy entity form:
     * decrypts every row through the converter on every emission and
     * throws on the first corrupt row. Production reads use
     * [observeConversationWindowRaw]; this remains for tests/tools.
     */
    @Query("SELECT * FROM messages WHERE peerId = :peerId ORDER BY createdAt ASC, id ASC")
    fun observeConversation(peerId: String): Flow<List<MessageEntity>>

    /**
     * The newest [limit] messages of one conversation, oldest first,
     * as raw ciphertext rows. The window bounds both the query and the
     * per-emission mapping cost no matter how long the history grows;
     * callers raise [limit] to page older history in.
     */
    @Query(
        "SELECT " + MESSAGE_RAW_COLUMNS + " FROM (" +
            "SELECT * FROM messages WHERE peerId = :peerId " +
            "ORDER BY createdAt DESC, id DESC LIMIT :limit" +
            ") ORDER BY createdAt ASC, id ASC",
    )
    fun observeConversationWindowRaw(peerId: String, limit: Int): Flow<List<MessageRowRaw>>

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

    /**
     * Raw form of [observeLatestPerPeer], additionally joining the
     * peer's CURRENT profile name. The conversation list must show the
     * latest profile name without rewriting peerName on every message
     * row of the peer on every PROFILE frame (the old updatePeerName
     * path re-encrypted the peer's whole history per session).
     */
    @Query(
        "SELECT m.id AS id, m.peerId AS peerId, m.peerName AS peerNameCipher, " +
            "p.displayName AS profileNameCipher, m.isFromMe AS isFromMe, " +
            "m.body AS bodyCipher, m.timestamp AS timestamp, " +
            "m.attachmentName AS attachmentNameCipher " +
            // Drive from the distinct peer set (covering-index scan)
            // with one index lookup per peer, instead of evaluating a
            // correlated subquery for every message row ever stored.
            "FROM (SELECT DISTINCT peerId FROM messages) d " +
            "JOIN messages m ON m.id = (" +
            "SELECT id FROM messages WHERE peerId = d.peerId " +
            "ORDER BY createdAt DESC, id DESC LIMIT 1" +
            ") LEFT JOIN peers p ON p.fingerprint = m.peerId " +
            "ORDER BY m.createdAt DESC, m.id DESC",
    )
    fun observeLatestPerPeerRaw(): Flow<List<LatestConversationRowRaw>>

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

    /**
     * Reactions only for the newest [limit] messages of the peer —
     * the same window [observeConversationWindowRaw] shows, so a long
     * history does not re-emit every reaction ever made per change.
     */
    @Query(
        "SELECT * FROM message_reactions WHERE peerId = :peerId AND messageId IN (" +
            "SELECT id FROM messages WHERE peerId = :peerId " +
            "ORDER BY createdAt DESC, id DESC LIMIT :limit" +
            ") ORDER BY updatedAt ASC",
    )
    fun observeReactionsWindow(peerId: String, limit: Int): Flow<List<MessageReactionEntity>>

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

    /** Raw peer lookup; a corrupt display name must not brick PROFILE handling. */
    @Query(
        "SELECT fingerprint, displayName AS displayNameCipher, photoHash, photoPath, lastSeen " +
            "FROM peers WHERE fingerprint = :fingerprint",
    )
    suspend fun getPeerRaw(fingerprint: String): PeerRowRaw?

    @Query(
        "SELECT fingerprint, displayName AS displayNameCipher, photoHash, photoPath, lastSeen " +
            "FROM peers WHERE fingerprint = :fingerprint",
    )
    fun observePeerRaw(fingerprint: String): Flow<PeerRowRaw?>

    /**
     * Refreshes the denormalized display name on a peer's messages.
     * Retained for compatibility only — production code must not call
     * this per PROFILE frame: it rewrites (and re-encrypts) every row
     * of the peer. The conversation list joins the current profile
     * name instead (see [observeLatestPerPeerRaw]).
     */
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
    /**
     * Updates photo state without touching displayName ciphertext.
     * Used when a PROFILE frame carries an empty name: the stored name
     * (which may even be undecryptable) is preserved verbatim instead
     * of being decrypted and re-encrypted — or lost — on every session.
     */
    @Query(
        "UPDATE peers SET photoHash = :photoHash, photoPath = :photoPath, " +
            "lastSeen = :lastSeen WHERE fingerprint = :fingerprint",
    )
    suspend fun updatePeerPhotoState(
        fingerprint: String,
        photoHash: ByteArray,
        photoPath: String?,
        lastSeen: Long,
    ): Int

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

/**
 * Tombstone helpers as file-level extensions so Room's DAO processor only
 * sees abstract queries and @Transaction defaults. Callers are
 * @Transaction methods, so these writes join the caller's transaction.
 */
private suspend fun MessageDao.healTombstoneFor(
    existing: InboxEntity,
    peerId: String,
    senderSeq: Long,
): Boolean {
    val legacy = existing.peerId == null || existing.senderSeq == null
    if (!legacy && (existing.peerId != peerId || existing.senderSeq != senderSeq)) {
        return false
    }
    if (legacy) backfillInboxOrigin(existing.msgId, peerId, senderSeq)
    recordReceivedSeqFor(peerId, senderSeq)
    return true
}

private suspend fun MessageDao.recordReceivedSeqFor(peerId: String, senderSeq: Long) {
    // Codec already rejects seq < 1; the upper bound keeps the
    // watermark SQL's senderSeq + 1 from overflowing SQLite int64.
    if (senderSeq in 1 until Long.MAX_VALUE) {
        insertReceivedSeq(ReceivedSeqEntity(peerId, senderSeq))
    }
}
