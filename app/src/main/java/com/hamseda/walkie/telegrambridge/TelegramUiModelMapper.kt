package com.hamseda.walkie.telegrambridge

import com.hamseda.walkie.messaging.MessagingEngine

/**
 * Converts HamSeda's stable local message models into the small view models
 * expected by the transplanted Telegram Android presentation layer.
 *
 * Keep this mapper free of Telegram's TL types and UI classes: it is the seam
 * that lets Telegram renderers be reused without importing Telegram's backend.
 */
internal object TelegramUiModelMapper {

    fun conversation(
        item: MessagingEngine.ConversationView,
        livePeerId: String,
        online: Boolean,
    ) = TelegramUiConversation(
        peerId = item.peerId,
        title = item.peerName,
        preview = item.lastBody,
        timestamp = item.lastTimestamp,
        outgoing = item.lastIsFromMe,
        unreadCount = item.unread,
        online = online && livePeerId == item.peerId,
    )

    fun message(item: MessagingEngine.MessageView) = TelegramUiMessage(
        id = item.id,
        outgoing = item.isFromMe,
        text = item.body,
        timestamp = item.timestamp,
        deliveryState = item.state,
        replyToMessageId = item.replyToMessageId,
        pinned = item.isPinned,
        starred = item.isStarred,
        reactions = item.reactions.map {
            TelegramUiReaction(
                emoji = it.emoji,
                fromLocalUser = it.fromMe,
            )
        },
        attachmentPath = item.attachmentPath,
        attachmentName = item.attachmentName,
        attachmentMimeType = item.attachmentMimeType,
        attachmentSizeBytes = item.attachmentSizeBytes,
    )

    fun peerProfile(item: MessagingEngine.PeerProfile?) = item?.let {
        TelegramUiPeerProfile(
            fingerprint = it.fingerprint,
            displayName = it.displayName,
            photoPath = it.photoPath,
            online = it.online,
            lastSeen = it.lastSeen,
        )
    }
}
