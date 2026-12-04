package com.hamseda.walkie.proto

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * Binary codec for the offline-messaging control frames. Every payload here
 * travels *inside* the session's sealed control channel (AES-256-GCM with
 * the 29-byte frame header as AAD), so this layer adds no crypto of its own —
 * only compact, bounds-checked framing.
 *
 * Wire layouts (all integers big-endian):
 * ```
 * MSG:       msgId(16) | senderSeq(8) | timestamp(8) | textUtf8
 * CHUNK:     msgId(16) | senderSeq(8) | timestamp(8) | index(4) | total(4) | bytes
 * MSG_ACK:   msgId(16)
 * MSG_READ:  msgId(16)
 * TYPING:    state(1)            // 0 = stopped, 1 = typing
 * MSG_HELLO: lastSeenSeq(8)
 * PROFILE:   nameLen(1) | nameUtf8(0..64) | photoSha256(32; zeros if no photo)
 * PROFILE_PHOTO: photoId(16) | index(4) | total(4) | jpegBytes  // <= 12 chunks
 * ```
 *
 * Size rules (anti-DoS, mirrored in [Protocol]):
 * - a single text message is at most [Protocol.MSG_MAX_BYTES] UTF-8 bytes;
 *   longer input is rejected by [encodeText] before it touches the wire
 * - [chunk] splits into at most [Protocol.MSG_MAX_CHUNKS] plaintext pieces
 *   of at most [Protocol.MSG_CHUNK_PLAINTEXT] bytes each
 */
object MessagingCodec {
    // ------------------------------------------------------------------ MSG

    /** Encodes one message for a single MSG frame. @throws IllegalArgumentException if oversize. */
    fun encodeText(msgId: UUID, senderSeq: Long, timestamp: Long, text: String): ByteArray {
        val textBytes = text.toByteArray(Charsets.UTF_8)
        require(textBytes.size <= Protocol.MSG_CHUNK_PLAINTEXT - Header.SIZE) {
            "single-frame text too large: ${textBytes.size}"
        }
        val buf = ByteBuffer.allocate(Header.SIZE + textBytes.size).order(ByteOrder.BIG_ENDIAN)
        Header.write(buf, msgId, senderSeq, timestamp)
        buf.put(textBytes)
        return buf.array()
    }

    /** Splits a long text into CHUNK payloads. @throws IllegalArgumentException if over [Protocol.MSG_MAX_BYTES]. */
    fun chunk(msgId: UUID, senderSeq: Long, timestamp: Long, text: String): List<ByteArray> {
        check(ChunkHeader.SIZE == Protocol.MSG_CHUNK_HEADER_BYTES) {
            "chunk header size drifted from Protocol constant"
        }
        val textBytes = text.toByteArray(Charsets.UTF_8)
        require(textBytes.isNotEmpty()) { "cannot chunk empty text" }
        require(textBytes.size <= Protocol.MSG_MAX_BYTES) {
            "text exceeds ${Protocol.MSG_MAX_BYTES} bytes: ${textBytes.size}"
        }
        val perChunk = Protocol.MSG_CHUNK_PLAINTEXT - ChunkHeader.SIZE
        val total = (textBytes.size + perChunk - 1) / perChunk
        require(total <= Protocol.MSG_MAX_CHUNKS) { "chunk count $total exceeds limit" }
        return (0 until total).map { index ->
            val from = index * perChunk
            val to = minOf(from + perChunk, textBytes.size)
            val buf = ByteBuffer.allocate(ChunkHeader.SIZE + (to - from))
                .order(ByteOrder.BIG_ENDIAN)
            Header.write(buf, msgId, senderSeq, timestamp)
            buf.putInt(index)
            buf.putInt(total)
            buf.put(textBytes, from, to - from)
            buf.array()
        }
    }

    /** Decodes an MSG payload. */
    fun decodeText(payload: ByteArray): DecodedText {
        val h = Header.read(payload, minSize = Header.SIZE + 1)
        val text = payload.copyOfRange(Header.SIZE, payload.size).toString(Charsets.UTF_8)
        return DecodedText(h.msgId, h.senderSeq, h.timestamp, text)
    }

    // ----------------------------------------------------------------- CHUNK

    /** Decodes a CHUNK payload. */
    fun decodeChunk(payload: ByteArray): DecodedChunk {
        val h = Header.read(payload, minSize = ChunkHeader.SIZE + 1)
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val index = buf.getInt(Header.SIZE)
        val total = buf.getInt(Header.SIZE + 4)
        if (index < 0 || total <= 0 || total > Protocol.MSG_MAX_CHUNKS || index >= total) {
            throw MsgCodecException("bad chunk index/total: $index/$total")
        }
        val bytes = payload.copyOfRange(ChunkHeader.SIZE, payload.size)
        // Cap the per-chunk payload here, not just via the upstream
        // frame budget: the reassembly maps size their buffers from
        // this value (round-7 M5).
        if (bytes.size > Protocol.MSG_CHUNK_PLAINTEXT - ChunkHeader.SIZE) {
            throw MsgCodecException("chunk payload too large: ${bytes.size}")
        }
        return DecodedChunk(h.msgId, h.senderSeq, h.timestamp, index, total, bytes)
    }

    // ---------------------------------------------------------- ATTACHMENTS

    /**
     * Encodes metadata for a file message. The metadata is sent before any
     * data chunk and is bound to the same message id / sender sequence used
     * by the durable inbox/outbox. The receiver ACKs only after hash checks.
     */
    fun encodeAttachmentMeta(
        msgId: UUID,
        senderSeq: Long,
        timestamp: Long,
        fileName: String,
        mimeType: String,
        sizeBytes: Long,
        sha256: ByteArray,
    ): ByteArray {
        val name = fileName.toByteArray(Charsets.UTF_8)
        val mime = mimeType.toByteArray(Charsets.UTF_8)
        require(name.isNotEmpty() && name.size <= Protocol.ATTACHMENT_NAME_MAX_BYTES)
        require(mime.isNotEmpty() && mime.size <= Protocol.ATTACHMENT_MIME_MAX_BYTES)
        require(senderSeq >= 1L)
        require(isSafeAttachmentMime(mimeType))
        require(fileName.none { it.isISOControl() || it == '/' || it == '\\' })
        require(sizeBytes in 1..Protocol.ATTACHMENT_MAX_BYTES.toLong())
        require(sha256.size == Protocol.PROFILE_HASH_BYTES)
        val total = (sizeBytes + Protocol.ATTACHMENT_CHUNK_BYTES - 1) / Protocol.ATTACHMENT_CHUNK_BYTES
        require(total in 1..Protocol.ATTACHMENT_MAX_CHUNKS.toLong())
        val buf = ByteBuffer.allocate(
            Header.SIZE + 8 + 2 + 2 + sha256.size + name.size + mime.size,
        ).order(ByteOrder.BIG_ENDIAN)
        Header.write(buf, msgId, senderSeq, timestamp)
        buf.putLong(sizeBytes)
        buf.putShort(name.size.toShort())
        buf.putShort(mime.size.toShort())
        buf.put(sha256)
        buf.put(name)
        buf.put(mime)
        return buf.array()
    }

    fun decodeAttachmentMeta(payload: ByteArray): DecodedAttachmentMeta {
        if (payload.size < Protocol.ATTACHMENT_META_FIXED_BYTES) {
            throw MsgCodecException("attachment metadata too short")
        }
        val h = Header.read(payload, Protocol.ATTACHMENT_META_FIXED_BYTES)
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val size = buf.getLong(Header.SIZE)
        val nameLen = buf.getShort(Header.SIZE + 8).toInt() and 0xFFFF
        val mimeLen = buf.getShort(Header.SIZE + 10).toInt() and 0xFFFF
        if (size !in 1..Protocol.ATTACHMENT_MAX_BYTES.toLong()) {
            throw MsgCodecException("attachment size out of range: $size")
        }
        if (nameLen !in 1..Protocol.ATTACHMENT_NAME_MAX_BYTES ||
            mimeLen !in 1..Protocol.ATTACHMENT_MIME_MAX_BYTES
        ) throw MsgCodecException("attachment metadata string length out of range")
        val expected = Protocol.ATTACHMENT_META_FIXED_BYTES + nameLen + mimeLen
        if (payload.size != expected) throw MsgCodecException("attachment metadata length mismatch")
        val hashStart = Header.SIZE + 12
        val hash = payload.copyOfRange(hashStart, hashStart + Protocol.PROFILE_HASH_BYTES)
        val nameStart = hashStart + Protocol.PROFILE_HASH_BYTES
        val name = decodeUtf8(payload.copyOfRange(nameStart, nameStart + nameLen))
        val mime = decodeUtf8(payload.copyOfRange(nameStart + nameLen, payload.size))
        if (name.isBlank() || name.any { it.isISOControl() || it == '/' || it == '\\' }) {
            throw MsgCodecException("invalid attachment filename")
        }
        if (!isSafeAttachmentMime(mime)) {
            throw MsgCodecException("invalid attachment MIME type")
        }
        val total = (size + Protocol.ATTACHMENT_CHUNK_BYTES - 1) / Protocol.ATTACHMENT_CHUNK_BYTES
        return DecodedAttachmentMeta(
            h.msgId, h.senderSeq, h.timestamp, name, mime, size, hash, total.toInt(),
        )
    }

    /** Encodes one bounded attachment data chunk; callers stream from disk. */
    fun encodeAttachmentChunk(msgId: UUID, index: Int, total: Int, bytes: ByteArray): ByteArray {
        require(total in 1..Protocol.ATTACHMENT_MAX_CHUNKS)
        require(index in 0 until total)
        require(bytes.isNotEmpty() && bytes.size <= Protocol.ATTACHMENT_CHUNK_BYTES)
        require(index == total - 1 || bytes.size == Protocol.ATTACHMENT_CHUNK_BYTES)
        val buf = ByteBuffer.allocate(Protocol.ATTACHMENT_CHUNK_HEADER_BYTES + bytes.size)
            .order(ByteOrder.BIG_ENDIAN)
        buf.putLong(msgId.mostSignificantBits)
        buf.putLong(msgId.leastSignificantBits)
        buf.putInt(index)
        buf.putInt(total)
        buf.put(bytes)
        return buf.array()
    }

    fun decodeAttachmentChunk(payload: ByteArray): DecodedAttachmentChunk {
        if (payload.size <= Protocol.ATTACHMENT_CHUNK_HEADER_BYTES ||
            payload.size > Protocol.MSG_CHUNK_PLAINTEXT
        ) throw MsgCodecException("attachment chunk size out of range")
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val id = UUID(buf.long, buf.long)
        val index = buf.int
        val total = buf.int
        if (total !in 1..Protocol.ATTACHMENT_MAX_CHUNKS || index !in 0 until total) {
            throw MsgCodecException("bad attachment chunk index/total: $index/$total")
        }
        return DecodedAttachmentChunk(
            id, index, total,
            payload.copyOfRange(Protocol.ATTACHMENT_CHUNK_HEADER_BYTES, payload.size),
        )
    }

    private fun isSafeAttachmentMime(value: String): Boolean {
        if (value.isBlank() || value.length > Protocol.ATTACHMENT_MIME_MAX_BYTES ||
            value.any { it.isISOControl() }
        ) return false
        return Regex(
            "^[A-Za-z0-9][A-Za-z0-9!#    private fun decodeUtf8(bytes: ByteArray): String = try {^_.+-]{0,62}/[A-Za-z0-9][A-Za-z0-9!#    private fun decodeUtf8(bytes: ByteArray): String = try {^_.+-]{0,62}$",
        ).matches(value)
    }

    private fun decodeUtf8(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (e: Exception) {
        throw MsgCodecException("invalid UTF-8 metadata")
    }

    // ------------------------------------------------------------- ACK/READ

    fun encodeId(msgId: UUID): ByteArray {
        val buf = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
        buf.putLong(msgId.mostSignificantBits)
        buf.putLong(msgId.leastSignificantBits)
        return buf.array()
    }

    fun decodeId(payload: ByteArray): UUID {
        if (payload.size != 16) throw MsgCodecException("id payload must be 16 bytes")
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        return UUID(buf.long, buf.long)
    }

    // ---------------------------------------------------------------- TYPING

    fun encodeTyping(typing: Boolean): ByteArray = byteArrayOf(if (typing) 1 else 0)

    fun decodeTyping(payload: ByteArray): Boolean {
        if (payload.size != 1 || (payload[0] != 0.toByte() && payload[0] != 1.toByte())) {
            throw MsgCodecException("bad typing payload")
        }
        return payload[0] == 1.toByte()
    }

    // ----------------------------------------------------------------- HELLO

    fun encodeHello(lastSeenSeq: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(lastSeenSeq).array()

    fun decodeHello(payload: ByteArray): Long {
        if (payload.size != 8) throw MsgCodecException("hello payload must be 8 bytes")
        return ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN).long
    }

    // ---------------------------------------------------------------- PROFILE

    /**
     * Encodes a PROFILE payload. @throws IllegalArgumentException when the
     * name is over [Protocol.PROFILE_MAX_NAME_BYTES] UTF-8 bytes or the hash
     * is not exactly [Protocol.PROFILE_HASH_BYTES] bytes.
     */
    fun encodeProfile(name: String, photoSha256: ByteArray): ByteArray {
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        require(nameBytes.size <= Protocol.PROFILE_MAX_NAME_BYTES) {
            "profile name too large: ${nameBytes.size}"
        }
        require(photoSha256.size == Protocol.PROFILE_HASH_BYTES) {
            "photo hash must be ${Protocol.PROFILE_HASH_BYTES} bytes"
        }
        val buf = ByteBuffer.allocate(1 + nameBytes.size + photoSha256.size)
            .order(ByteOrder.BIG_ENDIAN)
        buf.put(nameBytes.size.toByte())
        buf.put(nameBytes)
        buf.put(photoSha256)
        return buf.array()
    }

    /** Decodes a PROFILE payload. */
    fun decodeProfile(payload: ByteArray): DecodedProfile {
        if (payload.size < Protocol.PROFILE_MIN_BYTES ||
            payload.size > Protocol.PROFILE_MAX_BYTES
        ) {
            throw MsgCodecException("bad profile payload size: ${payload.size}")
        }
        val nameLen = payload[0].toInt() and 0xFF
        if (1 + nameLen + Protocol.PROFILE_HASH_BYTES != payload.size) {
            throw MsgCodecException("profile name length mismatch")
        }
        val name = payload.copyOfRange(1, 1 + nameLen).toString(Charsets.UTF_8)
        val hash = payload.copyOfRange(1 + nameLen, payload.size)
        return DecodedProfile(name, hash)
    }

    // ---------------------------------------------------------- PROFILE_PHOTO

    /**
     * Splits JPEG photo bytes into PROFILE_PHOTO chunk payloads, reusing the
     * 4 KiB chunk pattern. The photoId lets the receiver reassemble photo
     * chunks in the same map as text chunks without collision.
     * @throws IllegalArgumentException when over [Protocol.PROFILE_PHOTO_MAX_BYTES].
     */
    fun chunkPhoto(photoId: UUID, photoBytes: ByteArray): List<ByteArray> {
        check(PhotoChunkHeader.SIZE == Protocol.PROFILE_PHOTO_HEADER_BYTES) {
            "photo chunk header size drifted from Protocol constant"
        }
        require(photoBytes.isNotEmpty()) { "cannot chunk empty photo" }
        require(photoBytes.size <= Protocol.PROFILE_PHOTO_MAX_BYTES) {
            "photo exceeds ${Protocol.PROFILE_PHOTO_MAX_BYTES} bytes: ${photoBytes.size}"
        }
        val perChunk = Protocol.MSG_CHUNK_PLAINTEXT - PhotoChunkHeader.SIZE
        val total = (photoBytes.size + perChunk - 1) / perChunk
        require(total <= Protocol.PROFILE_PHOTO_MAX_CHUNKS) { "photo chunk count $total exceeds limit" }
        return (0 until total).map { index ->
            val from = index * perChunk
            val to = minOf(from + perChunk, photoBytes.size)
            val buf = ByteBuffer.allocate(PhotoChunkHeader.SIZE + (to - from))
                .order(ByteOrder.BIG_ENDIAN)
            buf.putLong(photoId.mostSignificantBits)
            buf.putLong(photoId.leastSignificantBits)
            buf.putInt(index)
            buf.putInt(total)
            buf.put(photoBytes, from, to - from)
            buf.array()
        }
    }

    /** Decodes a PROFILE_PHOTO chunk payload. */
    fun decodePhotoChunk(payload: ByteArray): DecodedPhotoChunk {
        if (payload.size < PhotoChunkHeader.SIZE + 1) {
            throw MsgCodecException("photo chunk too short: ${payload.size}")
        }
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val photoId = UUID(buf.long, buf.long)
        val index = buf.int
        val total = buf.int
        if (index < 0 || total <= 0 || total > Protocol.PROFILE_PHOTO_MAX_CHUNKS || index >= total) {
            throw MsgCodecException("bad photo chunk index/total: $index/$total")
        }
        val bytes = payload.copyOfRange(PhotoChunkHeader.SIZE, payload.size)
        // Same per-chunk payload cap as text chunks (round-7 M5).
        if (bytes.size > Protocol.MSG_CHUNK_PLAINTEXT - PhotoChunkHeader.SIZE) {
            throw MsgCodecException("photo chunk payload too large: ${bytes.size}")
        }
        return DecodedPhotoChunk(photoId, index, total, bytes)
    }

    // ----------------------------------------------------------------- model

    data class DecodedAttachmentMeta(
        val msgId: UUID,
        val senderSeq: Long,
        val timestamp: Long,
        val fileName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val sha256: ByteArray,
        val totalChunks: Int,
    ) {
        override fun equals(other: Any?): Boolean =
            other is DecodedAttachmentMeta && msgId == other.msgId &&
                senderSeq == other.senderSeq && timestamp == other.timestamp &&
                fileName == other.fileName && mimeType == other.mimeType &&
                sizeBytes == other.sizeBytes && sha256.contentEquals(other.sha256) &&
                totalChunks == other.totalChunks

        override fun hashCode(): Int = 31 * msgId.hashCode() + sha256.contentHashCode()
    }

    data class DecodedAttachmentChunk(
        val msgId: UUID,
        val index: Int,
        val total: Int,
        val bytes: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean =
            other is DecodedAttachmentChunk && msgId == other.msgId &&
                index == other.index && total == other.total && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = 31 * (31 * msgId.hashCode() + index) + bytes.contentHashCode()
    }

    data class DecodedText(
        val msgId: UUID,
        val senderSeq: Long,
        val timestamp: Long,
        val text: String,
    )

    data class DecodedChunk(
        val msgId: UUID,
        val senderSeq: Long,
        val timestamp: Long,
        val index: Int,
        val total: Int,
        val bytes: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is DecodedChunk) return false
            return msgId == other.msgId && senderSeq == other.senderSeq &&
                timestamp == other.timestamp && index == other.index &&
                total == other.total && bytes.contentEquals(other.bytes)
        }

        override fun hashCode(): Int {
            var r = msgId.hashCode()
            r = 31 * r + senderSeq.hashCode()
            r = 31 * r + timestamp.hashCode()
            r = 31 * r + index
            r = 31 * r + total
            r = 31 * r + bytes.contentHashCode()
            return r
        }
    }

    data class DecodedProfile(
        val name: String,
        /** SHA-256 of the advertised photo; all zeros when no photo is set. */
        val photoHash: ByteArray,
    ) {
        /** True when the peer advertises a photo. */
        val hasPhoto: Boolean get() = photoHash.any { it != 0.toByte() }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is DecodedProfile) return false
            return name == other.name && photoHash.contentEquals(other.photoHash)
        }

        override fun hashCode(): Int = 31 * name.hashCode() + photoHash.contentHashCode()
    }

    data class DecodedPhotoChunk(
        val photoId: UUID,
        val index: Int,
        val total: Int,
        val bytes: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is DecodedPhotoChunk) return false
            return photoId == other.photoId && index == other.index &&
                total == other.total && bytes.contentEquals(other.bytes)
        }

        override fun hashCode(): Int {
            var r = photoId.hashCode()
            r = 31 * r + index
            r = 31 * r + total
            r = 31 * r + bytes.contentHashCode()
            return r
        }
    }

    private object PhotoChunkHeader {
        // Must stay in sync with chunkPhoto(): photoId(16) + index(4) + total(4).
        const val SIZE = 24
    }

    private object Header {
        const val SIZE = 32 // msgId(16) + senderSeq(8) + timestamp(8)
        fun write(buf: ByteBuffer, msgId: UUID, senderSeq: Long, timestamp: Long) {
            buf.putLong(msgId.mostSignificantBits)
            buf.putLong(msgId.leastSignificantBits)
            buf.putLong(senderSeq)
            buf.putLong(timestamp)
        }

        fun read(payload: ByteArray, minSize: Int): HeaderValues {
            if (payload.size < minSize) throw MsgCodecException("payload too short: ${payload.size}")
            val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
            val msgId = UUID(buf.long, buf.long)
            val senderSeq = buf.long
            // A seq below 1 is never legitimate: per-peer seq spaces
            // start at 1 (the sender allocates maxOwnSeq + 1). Accepting
            // an arbitrary peer-supplied value (e.g. Long.MAX_VALUE)
            // would poison the peer's own thread — the seq joins our
            // received-set and feeds the HELLO watermark — so reject at
            // decode like any other framing violation (round-7 L9). The
            // timestamp stays unvalidated: it is display-only; message
            // ordering uses the local createdAt.
            if (senderSeq < 1L) throw MsgCodecException("invalid senderSeq: $senderSeq")
            return HeaderValues(msgId, senderSeq, buf.long)
        }
    }

    private object ChunkHeader {
        // Must stay equal to Protocol.MSG_CHUNK_HEADER_BYTES; the message
        // size cap is derived from it.
        const val SIZE = Header.SIZE + 8 // + index(4) + total(4)
    }

    private data class HeaderValues(val msgId: UUID, val senderSeq: Long, val timestamp: Long)
}

class MsgCodecException(message: String) : Exception(message)
