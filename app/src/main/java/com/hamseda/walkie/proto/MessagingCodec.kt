package com.hamseda.walkie.proto

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.util.UUID

/**
 * Binary codec for the offline-messaging control frames. Every payload here
 * travels *inside* the session's sealed control channel (AES-256-GCM with
 * the 29-byte frame header as AAD), so this layer adds no crypto of its own —
 * only compact, bounds-checked framing.
 *
 * Wire layouts (all integers big-endian; v7):
 * ```
 * MSG:       msgId(16) | senderSeq(8) | timestamp(8) | replyToId(16) | textUtf8
 * CHUNK:     msgId(16) | senderSeq(8) | timestamp(8) | replyToId(16) | index(4) | total(4) | bytes
 * MSG_ACK:   msgId(16)
 * MSG_READ:  msgId(16)
 * TYPING:    state(1)            // 0 = stopped, 1 = typing
 * MSG_HELLO: lastSeenSeq(8)
 * PROFILE:   nameLen(1) | nameUtf8(0..64) | photoSha256(32; zeros if no photo)
 * PROFILE_PHOTO: photoId(16) | index(4) | total(4) | jpegBytes  // <= 12 chunks
 * REACTION: msgId(16) | updatedAt(8) | emojiLength(1) | emojiUtf8(0..32)
 * ATTACHMENT_START: fileId(16) | senderSeq(8) | timestamp(8) | size(8) |
 *                   totalChunks(4) | nameLen(2) | mimeLen(2) | sha256(32) |
 *                   displayNameUtf8 | mimeTypeAscii
 * ATTACHMENT_CHUNK: fileId(16) | index(4) | bytes(1..3980)
 * ATTACHMENT_END: fileId(16) | totalChunks(4) | size(8)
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
    fun encodeText(msgId: UUID, senderSeq: Long, timestamp: Long, text: String, replyToId: UUID? = null): ByteArray {
        val textBytes = text.toByteArray(Charsets.UTF_8)
        // decodeText() requires at least one text byte; refuse to emit a
        // payload our own decoder (and every peer) would reject.
        require(textBytes.isNotEmpty()) { "cannot encode empty text" }
        require(textBytes.size <= Protocol.MSG_CHUNK_PLAINTEXT - Header.SIZE) {
            "single-frame text too large: ${textBytes.size}"
        }
        val buf = ByteBuffer.allocate(Header.SIZE + textBytes.size).order(ByteOrder.BIG_ENDIAN)
        Header.write(buf, msgId, senderSeq, timestamp, replyToId)
        buf.put(textBytes)
        return buf.array()
    }

    /** Splits a long text into CHUNK payloads. @throws IllegalArgumentException if over [Protocol.MSG_MAX_BYTES]. */
    fun chunk(msgId: UUID, senderSeq: Long, timestamp: Long, text: String, replyToId: UUID? = null): List<ByteArray> {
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
            Header.write(buf, msgId, senderSeq, timestamp, replyToId)
            buf.putInt(index)
            buf.putInt(total)
            buf.put(textBytes, from, to - from)
            buf.array()
        }
    }

    /** Decodes strict UTF-8 message bytes, including text reassembled from CHUNK frames. */
    fun decodeMessageText(bytes: ByteArray): String {
        // Cap here, not only in callers: reassembled text is bounded by
        // MSG_MAX_BYTES by construction, so anything larger is malformed
        // and must not be handed to the UTF-8 decoder / UI layer.
        if (bytes.size > Protocol.MSG_MAX_BYTES) {
            throw MsgCodecException("message text too large: ${bytes.size}")
        }
        return decodeUtf8Strict(bytes, "message text")
    }

    /** Decodes an MSG payload. */
    fun decodeText(payload: ByteArray): DecodedText {
        // Mirror decodeChunk/decodePhotoChunk: enforce the single-frame
        // plaintext cap in the codec itself instead of relying solely on
        // the session layer's payload-shape validation upstream.
        if (payload.size > Protocol.MSG_CHUNK_PLAINTEXT) {
            throw MsgCodecException("MSG payload too large: ${payload.size}")
        }
        val h = Header.read(payload, minSize = Header.SIZE + 1)
        val text = decodeMessageText(payload.copyOfRange(Header.SIZE, payload.size))
        return DecodedText(h.msgId, h.senderSeq, h.timestamp, text, h.replyToId)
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
        return DecodedChunk(h.msgId, h.senderSeq, h.timestamp, index, total, bytes, h.replyToId)
    }

    // ------------------------------------------------------------- REACTIONS

    /** Empty emoji is a durable clear; updatedAt gives last-write-wins replay semantics. */
    fun encodeReaction(msgId: UUID, updatedAt: Long, emoji: String): ByteArray {
        val bytes = emoji.toByteArray(Charsets.UTF_8)
        require(bytes.size <= Protocol.REACTION_MAX_EMOJI_BYTES) { "reaction is too large" }
        require(emoji.codePointCount(0, emoji.length) <= 8 && emoji.none { Character.isISOControl(it) }) {
            "reaction contains unsupported characters"
        }
        val buf = ByteBuffer.allocate(Protocol.REACTION_MIN_PAYLOAD_BYTES + bytes.size)
            .order(ByteOrder.BIG_ENDIAN)
        buf.putLong(msgId.mostSignificantBits)
        buf.putLong(msgId.leastSignificantBits)
        buf.putLong(updatedAt)
        buf.put(bytes.size.toByte())
        buf.put(bytes)
        return buf.array()
    }

    fun decodeReaction(payload: ByteArray): DecodedReaction {
        if (payload.size < Protocol.REACTION_MIN_PAYLOAD_BYTES ||
            payload.size > Protocol.REACTION_MAX_PAYLOAD_BYTES
        ) throw MsgCodecException("bad reaction payload size: ${payload.size}")
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val id = UUID(buf.long, buf.long)
        val updatedAt = buf.long
        val length = buf.get().toInt() and 0xFF
        if (length > Protocol.REACTION_MAX_EMOJI_BYTES ||
            Protocol.REACTION_MIN_PAYLOAD_BYTES + length != payload.size
        ) throw MsgCodecException("reaction length mismatch")
        val bytes = ByteArray(length).also { buf.get(it) }
        val emoji = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: Exception) {
            throw MsgCodecException("reaction is not valid UTF-8")
        }
        if (emoji.codePointCount(0, emoji.length) > 8 || emoji.any { Character.isISOControl(it) }) {
            throw MsgCodecException("reaction contains unsupported characters")
        }
        return DecodedReaction(id, updatedAt, emoji)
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

    fun encodeHello(lastSeenSeq: Long): ByteArray {
        require(lastSeenSeq >= 0L) { "HELLO watermark cannot be negative" }
        return ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(lastSeenSeq).array()
    }

    fun decodeHello(payload: ByteArray): Long {
        if (payload.size != 8) throw MsgCodecException("hello payload must be 8 bytes")
        val lastSeenSeq = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN).long
        if (lastSeenSeq < 0L) throw MsgCodecException("HELLO watermark cannot be negative")
        return lastSeenSeq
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
        val name = decodeUtf8Strict(payload.copyOfRange(1, 1 + nameLen), "profile name")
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


    // ------------------------------------------------------- ATTACHMENTS

    /**
     * Metadata announcing a bounded file transfer. The filename is display
     * metadata only; it is sanitized again by the receiver before persistence.
     */
    fun encodeAttachmentStart(
        fileId: UUID,
        senderSeq: Long,
        timestamp: Long,
        fileSize: Long,
        displayName: String,
        mimeType: String,
        sha256: ByteArray,
    ): ByteArray {
        require(senderSeq > 0L) { "sender sequence must be positive" }
        require(fileSize in 1L..Protocol.ATTACHMENT_MAX_BYTES) { "attachment size is outside the limit" }
        require(sha256.size == 32) { "attachment SHA-256 must be 32 bytes" }
        val name = displayName.toByteArray(Charsets.UTF_8)
        val mime = mimeType.toByteArray(Charsets.US_ASCII)
        require(displayName.isNotBlank() && name.isNotEmpty() &&
            name.size <= Protocol.ATTACHMENT_MAX_NAME_BYTES
        ) {
            "attachment filename is outside the limit"
        }
        require(displayName.none { Character.isISOControl(it) || it == '/' || it == '\\' }) {
            "attachment filename contains a path or control character"
        }
        require(mime.size in 3..Protocol.ATTACHMENT_MAX_MIME_BYTES &&
            isValidAttachmentMime(mimeType) &&
            mime.all { it.toInt() in 0x20..0x7E }
        ) { "invalid attachment MIME type" }
        val total = ((fileSize + Protocol.ATTACHMENT_CHUNK_DATA_BYTES - 1) /
            Protocol.ATTACHMENT_CHUNK_DATA_BYTES).toInt()
        require(total in 1..Protocol.ATTACHMENT_MAX_CHUNKS) { "attachment chunk count is outside the limit" }
        val buffer = ByteBuffer.allocate(
            Protocol.ATTACHMENT_START_FIXED_BYTES + name.size + mime.size,
        ).order(ByteOrder.BIG_ENDIAN)
        buffer.putLong(fileId.mostSignificantBits)
        buffer.putLong(fileId.leastSignificantBits)
        buffer.putLong(senderSeq)
        buffer.putLong(timestamp)
        buffer.putLong(fileSize)
        buffer.putInt(total)
        buffer.putShort(name.size.toShort())
        buffer.putShort(mime.size.toShort())
        buffer.put(sha256)
        buffer.put(name)
        buffer.put(mime)
        return buffer.array()
    }

    fun decodeAttachmentStart(payload: ByteArray): DecodedAttachmentStart {
        if (payload.size < Protocol.ATTACHMENT_START_FIXED_BYTES ||
            payload.size > Protocol.ATTACHMENT_START_FIXED_BYTES +
                Protocol.ATTACHMENT_MAX_NAME_BYTES + Protocol.ATTACHMENT_MAX_MIME_BYTES
        ) throw MsgCodecException("bad attachment start payload size")
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val id = UUID(buffer.long, buffer.long)
        val sequence = buffer.long
        val timestamp = buffer.long
        val size = buffer.long
        val total = buffer.int
        val nameLength = buffer.short.toInt() and 0xFFFF
        val mimeLength = buffer.short.toInt() and 0xFFFF
        if (sequence <= 0L || size !in 1L..Protocol.ATTACHMENT_MAX_BYTES ||
            nameLength !in 1..Protocol.ATTACHMENT_MAX_NAME_BYTES ||
            mimeLength !in 3..Protocol.ATTACHMENT_MAX_MIME_BYTES ||
            Protocol.ATTACHMENT_START_FIXED_BYTES + nameLength + mimeLength != payload.size
        ) throw MsgCodecException("invalid attachment start metadata")
        val expectedTotal = ((size + Protocol.ATTACHMENT_CHUNK_DATA_BYTES - 1) /
            Protocol.ATTACHMENT_CHUNK_DATA_BYTES).toInt()
        if (total != expectedTotal || total !in 1..Protocol.ATTACHMENT_MAX_CHUNKS) {
            throw MsgCodecException("attachment chunk count does not match file size")
        }
        val hash = ByteArray(32).also { buffer.get(it) }
        val nameBytes = ByteArray(nameLength).also { buffer.get(it) }
        val mimeBytes = ByteArray(mimeLength).also { buffer.get(it) }
        try {
            val name = decodeUtf8Strict(nameBytes, "attachment filename")
            val mime = decodeAsciiStrict(mimeBytes, "attachment MIME type")
            if (name.isBlank() || name.any { Character.isISOControl(it) || it == '/' || it == '\\' } ||
                !isValidAttachmentMime(mime)
            ) throw MsgCodecException("invalid attachment filename or MIME type")
            return DecodedAttachmentStart(id, sequence, timestamp, size, total, name, mime, hash)
        } catch (error: Exception) {
            hash.fill(0)
            throw error
        } finally {
            nameBytes.fill(0)
            mimeBytes.fill(0)
        }
    }

    fun encodeAttachmentChunk(fileId: UUID, index: Int, bytes: ByteArray): ByteArray {
        require(index in 0 until Protocol.ATTACHMENT_MAX_CHUNKS) { "invalid attachment chunk index" }
        require(bytes.isNotEmpty() && bytes.size <= Protocol.ATTACHMENT_CHUNK_DATA_BYTES) {
            "attachment chunk size is outside the limit"
        }
        val buffer = ByteBuffer.allocate(Protocol.ATTACHMENT_CHUNK_HEADER_BYTES + bytes.size)
            .order(ByteOrder.BIG_ENDIAN)
        buffer.putLong(fileId.mostSignificantBits)
        buffer.putLong(fileId.leastSignificantBits)
        buffer.putInt(index)
        buffer.put(bytes)
        return buffer.array()
    }

    fun decodeAttachmentChunk(payload: ByteArray): DecodedAttachmentChunk {
        if (payload.size <= Protocol.ATTACHMENT_CHUNK_HEADER_BYTES ||
            payload.size > Protocol.MSG_CHUNK_PLAINTEXT
        ) throw MsgCodecException("bad attachment chunk payload size")
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val id = UUID(buffer.long, buffer.long)
        val index = buffer.int
        if (index !in 0 until Protocol.ATTACHMENT_MAX_CHUNKS) {
            throw MsgCodecException("invalid attachment chunk index")
        }
        return DecodedAttachmentChunk(
            id,
            index,
            payload.copyOfRange(Protocol.ATTACHMENT_CHUNK_HEADER_BYTES, payload.size),
        )
    }

    fun encodeAttachmentEnd(fileId: UUID, totalChunks: Int, fileSize: Long): ByteArray {
        require(fileSize in 1L..Protocol.ATTACHMENT_MAX_BYTES) { "attachment size is outside the limit" }
        val expected = ((fileSize + Protocol.ATTACHMENT_CHUNK_DATA_BYTES - 1) /
            Protocol.ATTACHMENT_CHUNK_DATA_BYTES).toInt()
        require(totalChunks == expected && totalChunks in 1..Protocol.ATTACHMENT_MAX_CHUNKS) {
            "attachment chunk count does not match file size"
        }
        return ByteBuffer.allocate(Protocol.ATTACHMENT_END_BYTES).order(ByteOrder.BIG_ENDIAN)
            .putLong(fileId.mostSignificantBits)
            .putLong(fileId.leastSignificantBits)
            .putInt(totalChunks)
            .putLong(fileSize)
            .array()
    }

    fun decodeAttachmentEnd(payload: ByteArray): DecodedAttachmentEnd {
        if (payload.size != Protocol.ATTACHMENT_END_BYTES) {
            throw MsgCodecException("bad attachment end payload size")
        }
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val id = UUID(buffer.long, buffer.long)
        val total = buffer.int
        val size = buffer.long
        if (size !in 1L..Protocol.ATTACHMENT_MAX_BYTES) {
            throw MsgCodecException("attachment end size is outside the limit")
        }
        val expected = ((size + Protocol.ATTACHMENT_CHUNK_DATA_BYTES - 1) /
            Protocol.ATTACHMENT_CHUNK_DATA_BYTES).toInt()
        if (total != expected || total !in 1..Protocol.ATTACHMENT_MAX_CHUNKS) {
            throw MsgCodecException("attachment end chunk count mismatch")
        }
        return DecodedAttachmentEnd(id, total, size)
    }

    private fun isValidAttachmentMime(value: String): Boolean {
        val parts = value.split('/')
        if (parts.size != 2) return false
        return parts.all { part ->
            part.isNotEmpty() && part.all { ch ->
                ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' ||
                    ch in "!#$&^_.+-"
            }
        }
    }

    private fun decodeUtf8Strict(bytes: ByteArray, label: String): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (e: Exception) {
        throw MsgCodecException("$label is not valid UTF-8")
    }

    private fun decodeAsciiStrict(bytes: ByteArray, label: String): String {
        if (bytes.any { (it.toInt() and 0xFF) > 0x7F }) {
            throw MsgCodecException("$label is not ASCII")
        }
        return bytes.toString(Charsets.US_ASCII)
    }

    // ----------------------------------------------------------------- model

    data class DecodedAttachmentStart(
        val msgId: UUID,
        val senderSeq: Long,
        val timestamp: Long,
        val fileSize: Long,
        val totalChunks: Int,
        val displayName: String,
        val mimeType: String,
        val sha256: ByteArray,
    )

    data class DecodedAttachmentChunk(
        val fileId: UUID,
        val index: Int,
        val bytes: ByteArray,
    )

    data class DecodedAttachmentEnd(
        val fileId: UUID,
        val totalChunks: Int,
        val fileSize: Long,
    )

    data class DecodedText(
        val msgId: UUID,
        val senderSeq: Long,
        val timestamp: Long,
        val text: String,
        val replyToId: UUID? = null,
    )

    data class DecodedReaction(
        val msgId: UUID,
        val updatedAt: Long,
        val emoji: String,
    )

    data class DecodedChunk(
        val msgId: UUID,
        val senderSeq: Long,
        val timestamp: Long,
        val index: Int,
        val total: Int,
        val bytes: ByteArray,
        val replyToId: UUID? = null,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is DecodedChunk) return false
            return msgId == other.msgId && senderSeq == other.senderSeq &&
                timestamp == other.timestamp && index == other.index &&
                total == other.total && bytes.contentEquals(other.bytes) && replyToId == other.replyToId
        }

        override fun hashCode(): Int {
            var r = msgId.hashCode()
            r = 31 * r + senderSeq.hashCode()
            r = 31 * r + timestamp.hashCode()
            r = 31 * r + index
            r = 31 * r + total
            r = 31 * r + bytes.contentHashCode()
            r = 31 * r + (replyToId?.hashCode() ?: 0)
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
        const val SIZE = 48 // msgId(16) + senderSeq(8) + timestamp(8) + replyToId(16)
        fun write(buf: ByteBuffer, msgId: UUID, senderSeq: Long, timestamp: Long, replyToId: UUID?) {
            require(senderSeq > 0L) { "sender sequence must be positive" }
            buf.putLong(msgId.mostSignificantBits)
            buf.putLong(msgId.leastSignificantBits)
            buf.putLong(senderSeq)
            buf.putLong(timestamp)
            buf.putLong(replyToId?.mostSignificantBits ?: 0L)
            buf.putLong(replyToId?.leastSignificantBits ?: 0L)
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
            val timestamp = buf.long
            val replyMost = buf.long
            val replyLeast = buf.long
            val replyToId = if (replyMost == 0L && replyLeast == 0L) null else UUID(replyMost, replyLeast)
            return HeaderValues(msgId, senderSeq, timestamp, replyToId)
        }
    }

    private object ChunkHeader {
        // Must stay equal to Protocol.MSG_CHUNK_HEADER_BYTES; the message
        // size cap is derived from it.
        const val SIZE = Header.SIZE + 8 // + index(4) + total(4)
    }

    private data class HeaderValues(val msgId: UUID, val senderSeq: Long, val timestamp: Long, val replyToId: UUID?)
}

class MsgCodecException(message: String) : Exception(message)
