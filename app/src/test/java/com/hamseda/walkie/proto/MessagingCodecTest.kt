package com.hamseda.walkie.proto

import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessagingCodecTest {

    private val id = UUID.fromString("123e4567-e89b-12d3-a456-426614174000")

    @Test
    fun `text roundtrip preserves all fields`() {
        val replyTo = UUID.fromString("223e4567-e89b-12d3-a456-426614174000")
        val payload = MessagingCodec.encodeText(id, 42L, 1_700_000_000_000L, "سلام دنیا", replyTo)
        val decoded = MessagingCodec.decodeText(payload)
        assertEquals(id, decoded.msgId)
        assertEquals(42L, decoded.senderSeq)
        assertEquals(1_700_000_000_000L, decoded.timestamp)
        assertEquals("سلام دنیا", decoded.text)
        assertEquals(replyTo, decoded.replyToId)
    }

    @Test
    fun `text rejects oversize single frame`() {
        val big = "x".repeat(Protocol.MSG_CHUNK_PLAINTEXT)
        try {
            MessagingCodec.encodeText(id, 1L, 0L, big)
            throw AssertionError("expected rejection")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun `chunk splits and reassembles losslessly`() {
        val text = "ab".repeat(3000) // 6000 bytes -> 2 chunks
        val replyTo = UUID.fromString("223e4567-e89b-12d3-a456-426614174000")
        val chunks = MessagingCodec.chunk(id, 7L, 99L, text, replyTo)
        assertEquals(2, chunks.size)
        val decoded = chunks.map { MessagingCodec.decodeChunk(it) }
        assertEquals(0, decoded[0].index)
        assertEquals(1, decoded[1].index)
        assertEquals(2, decoded[0].total)
        val reassembled = decoded.sortedBy { it.index }
            .fold(ByteArray(0)) { acc, c -> acc + c.bytes }
            .toString(Charsets.UTF_8)
        assertEquals(text, reassembled)
        // header fields survive chunking
        assertEquals(id, decoded[0].msgId)
        assertEquals(7L, decoded[0].senderSeq)
        assertEquals(replyTo, decoded[0].replyToId)
    }

    @Test
    fun `chunk rejects empty and over-cap text`() {
        try {
            MessagingCodec.chunk(id, 1L, 0L, "")
            throw AssertionError("expected rejection of empty")
        } catch (e: IllegalArgumentException) {
        }
        try {
            MessagingCodec.chunk(id, 1L, 0L, "x".repeat(Protocol.MSG_MAX_BYTES + 1))
            throw AssertionError("expected rejection of over-cap")
        } catch (e: IllegalArgumentException) {
        }
    }

    @Test
    fun `chunked frame fits the sealed payload budget`() {
        val text = "y".repeat(Protocol.MSG_MAX_BYTES)
        val chunks = MessagingCodec.chunk(id, 1L, 0L, text)
        assertTrue(chunks.size <= Protocol.MSG_MAX_CHUNKS)
        for (c in chunks) {
            assertTrue(
                "chunk ${c.size} exceeds plaintext budget",
                c.size <= Protocol.MSG_CHUNK_PLAINTEXT,
            )
        }
    }

    @Test
    fun `chunk rejects corrupt index total`() {
        val chunks = MessagingCodec.chunk(id, 1L, 0L, "hello world, this is long enough to chunk ".repeat(200))
        val bad = chunks[0].copyOf()
        // corrupt total to 0
        bad[52] = 0; bad[53] = 0; bad[54] = 0; bad[55] = 0
        try {
            MessagingCodec.decodeChunk(bad)
            throw AssertionError("expected MsgCodecException")
        } catch (e: MsgCodecException) {
        }
    }

    @Test
    fun reactionRoundtripAndClearTombstone() {
        val timestamp = 1_700_000_000_123L
        val decoded = MessagingCodec.decodeReaction(MessagingCodec.encodeReaction(id, timestamp, "👍"))
        assertEquals(id, decoded.msgId)
        assertEquals(timestamp, decoded.updatedAt)
        assertEquals("👍", decoded.emoji)

        val cleared = MessagingCodec.decodeReaction(MessagingCodec.encodeReaction(id, timestamp + 1, ""))
        assertEquals("", cleared.emoji)
    }

    @Test
    fun reactionRejectsOversizeAndMalformedPayload() {
        try {
            MessagingCodec.encodeReaction(id, 1L, "😀".repeat(20))
            throw AssertionError("expected oversized reaction rejection")
        } catch (e: IllegalArgumentException) {
        }
        try {
            MessagingCodec.decodeReaction(ByteArray(Protocol.REACTION_MIN_PAYLOAD_BYTES - 1))
            throw AssertionError("expected malformed reaction rejection")
        } catch (e: MsgCodecException) {
        }
    }


    @Test
    fun attachmentStartRoundtripPreservesMetadata() {
        val hash = ByteArray(32) { it.toByte() }
        val payload = MessagingCodec.encodeAttachmentStart(
            id, 11L, 1_700_000_000_123L, 9_000L,
            "گزارش.pdf", "application/pdf", hash,
        )
        assertTrue(payload.size <= Protocol.MSG_CHUNK_PLAINTEXT)
        val decoded = MessagingCodec.decodeAttachmentStart(payload)
        assertEquals(id, decoded.msgId)
        assertEquals(11L, decoded.senderSeq)
        assertEquals(1_700_000_000_123L, decoded.timestamp)
        assertEquals(9_000L, decoded.fileSize)
        assertEquals(3, decoded.totalChunks)
        assertEquals("گزارش.pdf", decoded.displayName)
        assertEquals("application/pdf", decoded.mimeType)
        assertArrayEquals(hash, decoded.sha256)
    }

    @Test
    fun attachmentChunksAndEndRoundtrip() {
        val bytes = ByteArray(Protocol.ATTACHMENT_CHUNK_DATA_BYTES) { (it % 251).toByte() }
        val chunk = MessagingCodec.decodeAttachmentChunk(
            MessagingCodec.encodeAttachmentChunk(id, 4, bytes),
        )
        assertEquals(id, chunk.fileId)
        assertEquals(4, chunk.index)
        assertArrayEquals(bytes, chunk.bytes)

        val size = Protocol.ATTACHMENT_CHUNK_DATA_BYTES.toLong() + 7L
        val total = 2
        val end = MessagingCodec.decodeAttachmentEnd(
            MessagingCodec.encodeAttachmentEnd(id, total, size),
        )
        assertEquals(id, end.fileId)
        assertEquals(total, end.totalChunks)
        assertEquals(size, end.fileSize)
    }

    @Test
    fun attachmentCodecsRejectBadSizeLengthsAndIndices() {
        val hash = ByteArray(32)
        try {
            MessagingCodec.encodeAttachmentStart(
                id, 1L, 0L, Protocol.ATTACHMENT_MAX_BYTES + 1L,
                "large.bin", "application/octet-stream", hash,
            )
            throw AssertionError("expected oversized attachment rejection")
        } catch (_: IllegalArgumentException) {
        }
        try {
            MessagingCodec.encodeAttachmentStart(
                id, 1L, 0L, 100L, "bad.bin", "application/bad/type", hash,
            )
            throw AssertionError("expected invalid MIME type rejection")
        } catch (_: IllegalArgumentException) {
        }
        try {
            MessagingCodec.decodeAttachmentChunk(ByteArray(Protocol.ATTACHMENT_CHUNK_HEADER_BYTES + 1).apply {
                java.nio.ByteBuffer.wrap(this).putInt(16, Protocol.ATTACHMENT_MAX_CHUNKS)
            })
            throw AssertionError("expected invalid attachment chunk index")
        } catch (_: MsgCodecException) {
        }
        try {
            MessagingCodec.decodeAttachmentEnd(ByteArray(Protocol.ATTACHMENT_END_BYTES - 1))
            throw AssertionError("expected invalid attachment end")
        } catch (_: MsgCodecException) {
        }
    }

    @Test
    fun maximumAttachmentChunkCountFitsProtocolLimits() {
        val size = Protocol.ATTACHMENT_MAX_BYTES
        val total = (size + Protocol.ATTACHMENT_CHUNK_DATA_BYTES - 1) /
            Protocol.ATTACHMENT_CHUNK_DATA_BYTES
        assertTrue(total <= Protocol.ATTACHMENT_MAX_CHUNKS.toLong())
        val lastSize = size - (total - 1) * Protocol.ATTACHMENT_CHUNK_DATA_BYTES
        assertTrue(lastSize in 1..Protocol.ATTACHMENT_CHUNK_DATA_BYTES.toLong())
    }

    @Test
    fun `id roundtrip`() {
        assertEquals(id, MessagingCodec.decodeId(MessagingCodec.encodeId(id)))
    }

    @Test
    fun `typing roundtrip`() {
        assertTrue(MessagingCodec.decodeTyping(MessagingCodec.encodeTyping(true)))
        assertFalse(MessagingCodec.decodeTyping(MessagingCodec.encodeTyping(false)))
        try {
            MessagingCodec.decodeTyping(byteArrayOf(2))
            throw AssertionError("expected MsgCodecException")
        } catch (e: MsgCodecException) {
        }
    }

    @Test
    fun `hello roundtrip`() {
        assertEquals(123456789L, MessagingCodec.decodeHello(MessagingCodec.encodeHello(123456789L)))
    }

    @Test
    fun helloRejectsNegativeWatermarks() {
        try {
            MessagingCodec.encodeHello(-1L)
            throw AssertionError("expected negative watermark rejection")
        } catch (_: IllegalArgumentException) {
        }
        try {
            MessagingCodec.decodeHello(
                java.nio.ByteBuffer.allocate(8)
                    .order(java.nio.ByteOrder.BIG_ENDIAN)
                    .putLong(-1L)
                    .array(),
            )
            throw AssertionError("expected malformed HELLO rejection")
        } catch (_: MsgCodecException) {
        }
    }

    @Test
    fun textRejectsMalformedUtf8() {
        val payload = MessagingCodec.encodeText(id, 1L, 0L, "ok")
        payload[payload.lastIndex] = 0xFF.toByte()
        try {
            MessagingCodec.decodeText(payload)
            throw AssertionError("expected malformed UTF-8 rejection")
        } catch (_: MsgCodecException) {
        }
    }

    @Test
    fun `decode rejects non-positive senderSeq`() {
        // Round-7 L9: seq spaces start at 1; a peer-supplied 0 or
        // negative (or poison like Long.MAX_VALUE-adjacent garbage) is
        // a framing violation, never stored.
        for (badSeq in listOf(0L, -1L, Long.MIN_VALUE)) {
            val payload = MessagingCodec.encodeText(id, 1L, 0L, "hi")
            // Rewrite the senderSeq field (offset 16, 8 bytes BE).
            val buf = java.nio.ByteBuffer.wrap(payload).order(java.nio.ByteOrder.BIG_ENDIAN)
            buf.putLong(16, badSeq)
            try {
                MessagingCodec.decodeText(payload)
                throw AssertionError("expected MsgCodecException for seq=$badSeq")
            } catch (e: MsgCodecException) {
            }
        }
    }

    @Test
    fun `decode chunk rejects oversize per-chunk payload`() {
        // Round-7 M5: the per-chunk payload is capped at decode, not
        // just by the upstream frame budget.
        val header = MessagingCodec.chunk(id, 1L, 0L, "z".repeat(5000))[0]
        val oversize = header + ByteArray(Protocol.MSG_CHUNK_PLAINTEXT)
        try {
            MessagingCodec.decodeChunk(oversize)
            throw AssertionError("expected MsgCodecException")
        } catch (e: MsgCodecException) {
        }
        val photoHeader = MessagingCodec.chunkPhoto(id, ByteArray(100) { 1 })[0]
        val oversizePhoto = photoHeader + ByteArray(Protocol.MSG_CHUNK_PLAINTEXT)
        try {
            MessagingCodec.decodePhotoChunk(oversizePhoto)
            throw AssertionError("expected MsgCodecException")
        } catch (e: MsgCodecException) {
        }
    }

    @Test
    fun `decode rejects truncated payloads`() {
        try {
            MessagingCodec.decodeText(ByteArray(10))
            throw AssertionError("expected MsgCodecException")
        } catch (e: MsgCodecException) {
        }
        try {
            MessagingCodec.decodeId(ByteArray(15))
            throw AssertionError("expected MsgCodecException")
        } catch (e: MsgCodecException) {
        }
    }

    @Test
    fun `encoded chunk header is big-endian`() {
        val chunks = MessagingCodec.chunk(id, 1L, 0L, "z".repeat(5000))
        val first = chunks[0]
        // reply target occupies bytes 32..47; index at 48, total at 52
        val index = ((first[48].toInt() and 0xFF) shl 24) or
            ((first[49].toInt() and 0xFF) shl 16) or
            ((first[50].toInt() and 0xFF) shl 8) or
            (first[51].toInt() and 0xFF)
        assertEquals(0, index)
        assertArrayEquals(
            "msgId must be first 16 bytes",
            MessagingCodec.encodeId(id),
            first.copyOfRange(0, 16),
        )
    }

    @Test
    fun `encodeText rejects empty text its own decoder would refuse`() {
        try {
            MessagingCodec.encodeText(id, 1L, 0L, "")
            throw AssertionError("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
        }
    }

    @Test
    fun `decodeText rejects payload over the single-frame cap`() {
        val payload = MessagingCodec.encodeText(id, 1L, 0L, "ok") +
            ByteArray(Protocol.MSG_CHUNK_PLAINTEXT)
        try {
            MessagingCodec.decodeText(payload)
            throw AssertionError("expected MsgCodecException")
        } catch (e: MsgCodecException) {
        }
    }

    @Test
    fun `decodeMessageText rejects reassembled text over the message cap`() {
        try {
            MessagingCodec.decodeMessageText(ByteArray(Protocol.MSG_MAX_BYTES + 1) { 'a'.code.toByte() })
            throw AssertionError("expected MsgCodecException")
        } catch (e: MsgCodecException) {
        }
    }
}
