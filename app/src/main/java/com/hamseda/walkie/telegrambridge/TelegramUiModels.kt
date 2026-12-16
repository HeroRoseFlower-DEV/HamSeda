package com.hamseda.walkie.telegrambridge

/**
 * UI-only conversation model. It deliberately contains no Telegram TL or
 * MessagesController types; the Telegram UI consumes HamSeda's local peer data.
 */
data class TelegramUiConversation(
    val peerId: String,
    val title: String,
    val preview: String,
    val timestamp: Long,
    val outgoing: Boolean,
    val unreadCount: Int,
    val online: Boolean,
)

/** UI projection of a persisted HamSeda message. */
data class TelegramUiMessage(
    val id: String,
    val outgoing: Boolean,
    val text: String,
    val timestamp: Long,
    val deliveryState: Int,
    val replyToMessageId: String?,
    val pinned: Boolean,
    val starred: Boolean,
    val reactions: List<TelegramUiReaction>,
    val attachmentPath: String?,
    val attachmentName: String?,
    val attachmentMimeType: String?,
    val attachmentSizeBytes: Long?,
)

data class TelegramUiReaction(
    val emoji: String,
    val fromLocalUser: Boolean,
)

/** Stored peer identity/profile exposed to the UI without transport internals. */
data class TelegramUiPeerProfile(
    val fingerprint: String,
    val displayName: String,
    val photoPath: String?,
    val online: Boolean,
    val lastSeen: Long,
)

/** Non-null Java observer payload whose profile may be absent until the peer is known. */
data class TelegramUiPeerProfileState(
    val profile: TelegramUiPeerProfile?,
)


/** Live peer currently connected through HamSeda's local transport session. */
data class TelegramUiLivePeerState(
    val peerId: String,
    val displayName: String,
    val profile: TelegramUiPeerProfile?,
)
