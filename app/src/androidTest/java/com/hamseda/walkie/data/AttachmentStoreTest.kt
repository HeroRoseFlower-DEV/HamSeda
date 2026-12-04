package com.hamseda.walkie.data

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.hamseda.walkie.proto.Protocol
import java.security.MessageDigest
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlinx.coroutines.test.runTest

@RunWith(AndroidJUnit4::class)
class AttachmentStoreTest {

    private val store: AttachmentStore by lazy {
        AttachmentStore(ApplicationProvider.getApplicationContext())
    }

    @Test
    fun incomingFileIsPromotedOnlyAfterExactSha256Verification() = runTest {
        val peerId = "test-peer-attachment-valid"
        val id = UUID.randomUUID().toString()
        val bytes = ByteArray(Protocol.ATTACHMENT_CHUNK_BYTES + 137) {
            (it % 239).toByte()
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val part = store.createIncomingPart(peerId, id, bytes.size.toLong())

        store.writeIncomingChunk(
            part,
            0,
            bytes.copyOfRange(0, Protocol.ATTACHMENT_CHUNK_BYTES),
        )
        store.writeIncomingChunk(
            part,
            1,
            bytes.copyOfRange(Protocol.ATTACHMENT_CHUNK_BYTES, bytes.size),
        )

        val complete = store.verifyAndPromote(
            part,
            peerId,
            id,
            bytes.size.toLong(),
            digest,
        )
        assertNotNull(complete)
        assertTrue(store.isPrivateChild(complete!!))
        assertTrue(complete.isFile)
        assertArrayEquals(bytes, complete.readBytes())
        complete.delete()
    }

    @Test
    fun invalidDigestDeletesPartialAndNeverPromotesFile() = runTest {
        val peerId = "test-peer-attachment-bad-hash"
        val id = UUID.randomUUID().toString()
        val bytes = "not-the-declared-content".toByteArray()
        val part = store.createIncomingPart(peerId, id, bytes.size.toLong())
        store.writeIncomingChunk(part, 0, bytes)

        val promoted = store.verifyAndPromote(
            part,
            peerId,
            id,
            bytes.size.toLong(),
            ByteArray(Protocol.PROFILE_HASH_BYTES),
        )
        assertNull(promoted)
        assertFalse(part.exists())
    }
}
