package com.hamseda.walkie.data.msg

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Delivery states for a chat message. Ordinals are persisted; do not reorder.
 * Transitions only move forward: QUEUED → SENT → DELIVERED → READ.
 * FAILED is terminal (message exceeded retry budget or was rejected).
 */
object MessageState {
    const val QUEUED = 0
    const val SENT = 1
    const val DELIVERED = 2
    const val READ = 3
    const val FAILED = 4
}

/**
 * One chat message, either direction. `id` is the UUIDv7 string shared with
 * the peer (dedup key); `senderSeq` is the per-sender monotonic sequence used
 * for ordering and HELLO resync. `peerId` groups messages into conversations
 * (the peer's identity fingerprint, or transport name fallback).
 */
@Entity(
    tableName = "messages",
    indices = [
        // Conversation window + latest-per-peer ordering.
        Index(value = ["peerId", "createdAt", "id"]),
        // Per-peer sequence lookups (max seq, watermark backfill).
        Index(value = ["peerId", "isFromMe", "senderSeq"]),
        // Unread badge aggregation re-runs on every messages change.
        Index(value = ["isFromMe", "state", "peerId"]),
    ],
)
data class MessageEntity(
    @PrimaryKey val id: String,
    val peerId: String,
    /** Display name captured at insert time (denormalized for offline list rendering). */
    val peerName: SecureText = SecureText(""),
    val isFromMe: Boolean,
    val senderSeq: Long,
    val body: SecureText,
    /** Sender wall-clock millis; display only — ordering uses senderSeq. */
    val timestamp: Long,
    val replyToMessageId: String? = null,
    @ColumnInfo(defaultValue = "0") val isPinned: Boolean = false,
    @ColumnInfo(defaultValue = "0") val isStarred: Boolean = false,
    /** Local app-private path; never transmitted to the peer. */
    val attachmentPath: String? = null,
    /** Filename is encrypted at rest by SecureTextConverter. */
    val attachmentName: SecureText? = null,
    val attachmentMimeType: String? = null,
    val attachmentSizeBytes: Long? = null,
    /** Lowercase SHA-256 hex of the exact transferred bytes. */
    val attachmentSha256: String? = null,
    val state: Int = MessageState.QUEUED,
    /** Local insert time; conversation ordering key. */
    val createdAt: Long = System.currentTimeMillis(),
)

/**
 * Transactional outbox: a row here means "must still be delivered".
 * Inserted in the SAME Room transaction as the message; removed ONLY when
 * the peer ACKs (at-least-once). The idempotent inbox on the receiving side
 * turns this into exactly-once effects.
 */
@Entity(
    tableName = "outbox",
    foreignKeys = [
        ForeignKey(
            entity = MessageEntity::class,
            parentColumns = ["id"],
            childColumns = ["msgId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class OutboxEntity(
    @PrimaryKey val msgId: String,
    val attempts: Int = 0,
    /** Epoch millis after which this entry is eligible for (re)send. */
    val nextRetryAt: Long = 0L,
)

/**
 * Dedup inbox: every message ID ever received, kept well beyond any
 * plausible redelivery window (rows are tiny). INSERT … ON CONFLICT IGNORE
 * makes the consumer idempotent. Rows are pruned only under the
 * conservative covered-range policy in [ReceivedHistoryPruning]; rows
 * with unknown origin (null peerId/senderSeq) are never pruned.
 *
 * [peerId]/[senderSeq] record who sent it (v6+; null on rows written by
 * older builds). They let a redelivery of a locally-deleted message
 * re-record its [ReceivedSeqEntity] tombstone only when the frame's
 * peer/seq match the original receipt, so a UUID collision from another
 * peer cannot fabricate watermark progress.
 */
@Entity(tableName = "inbox")
data class InboxEntity(
    @PrimaryKey val msgId: String,
    val seenAt: Long = System.currentTimeMillis(),
    val peerId: String? = null,
    val senderSeq: Long? = null,
)

/**
 * Received-sequence tombstone: one row per (peer, senderSeq) ever fully
 * received, retained after the message itself is deleted locally.
 *
 * The HELLO watermark must be derived from this table, never from
 * surviving message rows: deleting a received message used to punch a
 * permanent gap in the contiguous watermark, so the sender resent the
 * deleted message (and everything queued above the gap was never
 * HELLO-ack-dropped) on every reconnect. No foreign key to messages —
 * surviving local deletion is the entire point. Tombstones far below
 * the persisted watermark floor may be pruned (see
 * [ReceivedHistoryPruning]); tombstones above the watermark never are.
 */
@Entity(tableName = "received_seqs", primaryKeys = ["peerId", "senderSeq"])
data class ReceivedSeqEntity(
    val peerId: String,
    val senderSeq: Long,
)

/**
 * Persisted HELLO watermark floor per peer (v7+): the highest contiguous
 * received seq ever proven for this peer. It only ever advances, and
 * only to a watermark computed from the tombstones in the same
 * transaction that persists it.
 *
 * This is what makes tombstone pruning safe: once the floor covers a
 * prefix of the seq space, tombstones far below it (see
 * [ReceivedHistoryPruning]) can be deleted and the watermark is
 * recomputed as floor + the contiguous run above it. Without a floor,
 * deleting any tombstone at or below the watermark would punch a gap
 * and regress the advertised HELLO cursor to below it.
 */
@Entity(tableName = "received_watermarks")
data class ReceivedWatermarkEntity(
    @PrimaryKey val peerId: String,
    val watermark: Long,
)


/**
 * One reaction per participant per message. Empty emoji is a persisted
 * tombstone so clears made offline can be replayed after reconnection.
 */
@Entity(
    tableName = "message_reactions",
    primaryKeys = ["messageId", "reactorId"],
    indices = [Index("peerId"), Index("messageId")],
    foreignKeys = [
        ForeignKey(
            entity = MessageEntity::class,
            parentColumns = ["id"],
            childColumns = ["messageId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class MessageReactionEntity(
    val peerId: String,
    val messageId: String,
    /** "self" for this device, otherwise the verified peer identity. */
    val reactorId: String,
    /** Empty string means the participant explicitly cleared their reaction. */
    val emoji: String,
    val updatedAt: Long,
) {
    companion object {
        const val LOCAL_REACTOR_ID = "self"
    }
}

/**
 * Known peers, keyed by identity fingerprint (TOFU). The display name and
 * photo arrive over the sealed control channel via PROFILE frames; the
 * latest received name wins. `photoHash` is the SHA-256 advertised in the
 * latest PROFILE frame (zeros = no photo); `photoPath` is the app-private
 * file of the verified photo, if any.
 */
@Entity(tableName = "peers")
data class PeerEntity(
    @PrimaryKey val fingerprint: String,
    val displayName: SecureText = SecureText(""),
    val photoHash: ByteArray = ByteArray(0),
    val photoPath: String? = null,
    val lastSeen: Long = System.currentTimeMillis(),
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PeerEntity) return false
        return fingerprint == other.fingerprint && displayName == other.displayName &&
            photoHash.contentEquals(other.photoHash) && photoPath == other.photoPath &&
            lastSeen == other.lastSeen
    }

    override fun hashCode(): Int {
        var r = fingerprint.hashCode()
        r = 31 * r + displayName.hashCode()
        r = 31 * r + photoHash.contentHashCode()
        r = 31 * r + (photoPath?.hashCode() ?: 0)
        r = 31 * r + lastSeen.hashCode()
        return r
    }
}


/**
 * Per-peer outgoing sequence high-water mark. It deliberately has no foreign
 * key to messages: local message deletion must never make a senderSeq reusable.
 */
@Entity(tableName = "peer_sequences")
data class PeerSequenceEntity(
    @PrimaryKey val peerId: String,
    val lastOwnSeq: Long,
)

/**
 * Records the local at-rest encryption migration:
 * 1 = legacy text encrypted; 2 = empty values also use authenticated AES-GCM.
 * The singleton row advances only after each migration transaction completes.
 */
@Entity(tableName = "content_security")
data class ContentSecurityEntity(
    @PrimaryKey val id: Int = 1,
    val version: Int = 2,
)
