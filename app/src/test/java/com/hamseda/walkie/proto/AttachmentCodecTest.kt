package com.hamseda.walkie.proto

import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachmentCodecTest {
    private val id = UUID.fromString("123e4567-e89b-12d3-a456-426614174000")

    @Test
    fun metadataRoundTrip_preservesIdentityNameMimeSizeAndDigest() {
        val hash = ByteArray(Protocol.PROFILE_HASH_BYTES) { (it * 7).toByte() }
        val payload = MessagingCodec.encodeAttachmentMeta(
            msgId = id,
            senderSeq = 17L,
            timestamp = 1_700_000_000_123L,
            fileName = "گزارش.pdf",
            mimeType = "application/pdf",
            sizeBytes = 8193L,
            sha256 = hash,
        )

        val decoded = MessagingCodec.decodeAttachmentMeta(payload)
        assertEquals(id, decoded.msgId)
        assertEquals(17L, decoded.senderSeq)
        assertEquals(1_700_000_000_123L, decoded.timestamp)
        assertEquals("گزارش.pdf", decoded.fileName)
        assertEquals("application/pdf", decoded.mimeType)
        assertEquals(8193L, decoded.sizeBytes)
        assertArrayEquals(hash, decoded.sha256)
        assertEquals(3, decoded.totalChunks)
    }

    @Test
    fun metadataRejectsUnsafeNamesInvalidHashesAndOversizeFiles() {
        val hash = ByteArray(Protocol.PROFILE_HASH_BYTES)
        assertThrows(IllegalArgumentException::class.java) {
            MessagingCodec.encodeAttachmentMeta(id, 1L, 0L, "../private.txt", "text/plain", 10L, hash)
        }
        assertThrows(IllegalArgumentException::class.java) {
            MessagingCodec.encodeAttachmentMeta(id, 1L, 0L, "ok.txt", "text/plain", 10L, ByteArray(3))
        }
        assertThrows(IllegalArgumentException::class.java) {
            MessagingCodec.encodeAttachmentMeta(
                id, 1L, 0L, "large.bin", "application/octet-stream",
                Protocol.ATTACHMENT_MAX_BYTES.toLong() + 1L, hash,
            )
        }
    }

    @Test
    fun metadataDecoderRejectsMismatchedLengthsAndMalformedUtf8() {
        val payload = MessagingCodec.encodeAttachmentMeta(
            id, 2L, 3L, "note.txt", "text/plain", 3L, ByteArray(32),
        )
        val truncated = payload.copyOf(payload.size - 1)
        assertThrows(MsgCodecException::class.java) {
            MessagingCodec.decodeAttachmentMeta(truncated)
        }

        val invalidUtf8 = payload.copyOf()
        // The filename begins after 32-byte message header, 12-byte size/lengths and 32-byte hash.
        invalidUtf8[76] = 0xC3.toByte()
        invalidUtf8[77] = 0x28
        assertThrows(MsgCodecException::class.java) {
            MessagingCodec.decodeAttachmentMeta(invalidUtf8)
        }
    }

    @Test
    fun attachmentChunkRoundTrip_preservesIndexAndPayload() {
        val bytes = ByteArray(Protocol.ATTACHMENT_CHUNK_BYTES) { (it % 251).toByte() }
        val payload = MessagingCodec.encodeAttachmentChunk(id, 2, 4, bytes)
        assertTrue(payload.size <= Protocol.MSG_CHUNK_PLAINTEXT)
        val decoded = MessagingCodec.decodeAttachmentChunk(payload)
        assertEquals(id, decoded.msgId)
        assertEquals(2, decoded.index)
        assertEquals(4, decoded.total)
        assertArrayEquals(bytes, decoded.bytes)
    }

    @Test
    fun attachmentChunkDecoderRejectsOutOfRangeIndexesAndCounts() {
        val valid = MessagingCodec.encodeAttachmentChunk(id, 0, 1, byteArrayOf(1, 2, 3))
        val badIndex = valid.copyOf().also { it[19] = 1 }
        assertThrows(MsgCodecException::class.java) {
            MessagingCodec.decodeAttachmentChunk(badIndex)
        }
        val badCount = valid.copyOf().also {
            it[20] = 0x7F
            it[21] = 0xFF.toByte()
            it[22] = 0xFF.toByte()
            it[23] = 0xFF.toByte()
        }
        assertThrows(MsgCodecException::class.java) {
            MessagingCodec.decodeAttachmentChunk(badCount)
        }
    }
}
