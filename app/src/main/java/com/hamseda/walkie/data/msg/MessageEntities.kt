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

object MessageKind {
    const val TEXT = 0
    const val ATTACHMENT = 1
}

/**
 * One chat message, either direction. `id` is the UUIDv7 string shared with
 * the peer (dedup key); `senderSeq` is the per-sender monotonic sequence used
 * for ordering and HELLO resync. `peerId` groups messages into conversations
 * (the peer's identity fingerprint, or transport name fallback).
 */
@Entity(
    tableName = "messages",
    indices = [Index("peerId"), Index("senderSeq"), Index(value = ["peerId", "createdAt", "id"])],
)
data class MessageEntity(
    @PrimaryKey val id: String,
    val peerId: String,
    /** Display name captured at insert time (denormalized for offline list rendering). */
    val peerName: String = "",
    val isFromMe: Boolean,
    val senderSeq: Long,
    val body: String,
    /** Sender wall-clock millis; display only — ordering uses senderSeq. */
    val timestamp: Long,
    val state: Int = MessageState.QUEUED,
    /** Local insert time; conversation ordering key. */
    val createdAt: Long = System.currentTimeMillis(),
    /** TEXT for normal messages; ATTACHMENT for a verified private file. */
    @ColumnInfo(defaultValue = "0") val kind: Int = MessageKind.TEXT,
    val attachmentName: String? = null,
    val attachmentMimeType: String? = null,
    @ColumnInfo(defaultValue = "0") val attachmentSize: Long = 0L,
    val attachmentSha256: ByteArray? = null,
    /** Local app-private path; never transmitted to the other device. */
    val attachmentPath: String? = null,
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
 * makes the consumer idempotent.
 */
@Entity(tableName = "inbox")
data class InboxEntity(
    @PrimaryKey val msgId: String,
    val seenAt: Long = System.currentTimeMillis(),
)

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
    val displayName: String = "",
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
