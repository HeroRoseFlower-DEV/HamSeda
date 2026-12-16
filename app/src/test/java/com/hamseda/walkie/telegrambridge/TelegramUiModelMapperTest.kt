package com.hamseda.walkie.telegrambridge

import com.hamseda.walkie.messaging.MessagingEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramUiModelMapperTest {

    @Test
    fun conversationMapsPeerAndUnreadStateWithoutTelegramModels() {
        val source = MessagingEngine.ConversationView(
            peerId = "peer-abc",
            peerName = "Mahdiyar",
            lastBody = "سلام",
            lastTimestamp = 1_800_000_000_000L,
            lastIsFromMe = true,
            unread = 3,
        )

        val online = TelegramUiModelMapper.conversation(
            item = source,
            livePeerId = "peer-abc",
            online = true,
        )
        val offline = TelegramUiModelMapper.conversation(
            item = source,
            livePeerId = "peer-other",
            online = true,
        )

        assertEquals("peer-abc", online.peerId)
        assertEquals("Mahdiyar", online.title)
        assertEquals("سلام", online.preview)
        assertEquals(3, online.unreadCount)
        assertTrue(online.outgoing)
        assertTrue(online.online)
        assertFalse(offline.online)
    }

    @Test
    fun messageMapsReplyReactionAndAttachmentMetadata() {
        val source = MessagingEngine.MessageView(
            id = "message-1",
            isFromMe = false,
            body = "attachment",
            timestamp = 1_800_000_000_100L,
            state = 2,
            replyToMessageId = "message-parent",
            isPinned = true,
            isStarred = true,
            reactions = listOf(
                MessagingEngine.ReactionView(emoji = "👍", fromMe = true),
            ),
            attachmentPath = "/private/attachment.bin",
            attachmentName = "attachment.bin",
            attachmentMimeType = "application/octet-stream",
            attachmentSizeBytes = 512L,
        )

        val result = TelegramUiModelMapper.message(source)

        assertEquals("message-1", result.id)
        assertFalse(result.outgoing)
        assertEquals("message-parent", result.replyToMessageId)
        assertTrue(result.pinned)
        assertTrue(result.starred)
        assertEquals("👍", result.reactions.single().emoji)
        assertTrue(result.reactions.single().fromLocalUser)
        assertEquals("attachment.bin", result.attachmentName)
        assertEquals(512L, result.attachmentSizeBytes)
    }

    @Test
    fun missingPeerProfileRemainsNull() {
        assertNull(TelegramUiModelMapper.peerProfile(null))
    }
}
