package com.hamseda.walkie.telegrambridge

import android.net.Uri
import com.hamseda.walkie.messaging.MessagingEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Adapter that exposes the existing offline HamSeda messaging engine through
 * a small Java API suitable for Telegram's Android View/Fragment code.
 *
 * All observers are delivered on the supplied UI dispatcher. Each observer
 * owns a cancellable subscription so Fragments can detach cleanly.
 */
class HamSedaTelegramUiDataSource @JvmOverloads constructor(
    private val engine: MessagingEngine,
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : TelegramUiDataSource {

    private val rootJob = SupervisorJob()
    private val scope = CoroutineScope(rootJob + dispatcher)

    override fun observeConversations(
        observer: TelegramUiDataSource.Observer<MutableList<TelegramUiConversation>>,
    ): TelegramUiDataSource.Subscription {
        val projection = combine(
            engine.conversations,
            engine.livePeerId,
            engine.online,
        ) { conversations, livePeerId, isOnline ->
            conversations.map { item ->
                TelegramUiConversation(
                    peerId = item.peerId,
                    title = item.peerName,
                    preview = item.lastBody,
                    timestamp = item.lastTimestamp,
                    outgoing = item.lastIsFromMe,
                    unreadCount = item.unread,
                    online = isOnline && livePeerId == item.peerId,
                )
            }.toMutableList()
        }
        return observe(projection, observer)
    }

    override fun observeMessages(
        peerId: String,
        observer: TelegramUiDataSource.Observer<MutableList<TelegramUiMessage>>,
    ): TelegramUiDataSource.Subscription {
        require(peerId.isNotBlank()) { "peer id is empty" }
        val projection = engine.observeMessages(peerId).let { flow ->
            flowToUiMessages(flow)
        }
        return observe(projection, observer)
    }

    override fun observePeerProfile(
        peerId: String,
        observer: TelegramUiDataSource.Observer<TelegramUiPeerProfile>,
    ): TelegramUiDataSource.Subscription {
        require(peerId.isNotBlank()) { "peer id is empty" }
        val projection = engine.observePeerProfile(peerId).let { flow ->
            kotlinx.coroutines.flow.map(flow) { profile ->
                profile?.let {
                    TelegramUiPeerProfile(
                        fingerprint = it.fingerprint,
                        displayName = it.displayName,
                        photoPath = it.photoPath,
                        online = it.online,
                        lastSeen = it.lastSeen,
                    )
                }
            }
        }
        return observe(projection, observer)
    }

    override fun observeUnreadTotal(
        observer: TelegramUiDataSource.Observer<Int>,
    ): TelegramUiDataSource.Subscription = observe(engine.unreadTotal, observer)

    override fun observeOnline(
        observer: TelegramUiDataSource.Observer<Boolean>,
    ): TelegramUiDataSource.Subscription = observe(engine.online, observer)

    override fun setActivePeer(peerId: String?) {
        engine.setActivePeer(peerId)
    }

    override fun setTyping(typing: Boolean) {
        engine.setTyping(typing)
    }

    override fun markReadVisible(
        peerId: String,
        callback: TelegramUiDataSource.ActionCallback,
    ) {
        scope.launch {
            runAction(callback) { engine.markReadVisible(peerId) }
        }
    }

    override fun sendText(
        peerId: String,
        text: String,
        replyToMessageId: String?,
        callback: TelegramUiDataSource.SendCallback,
    ) {
        scope.launch {
            try {
                val id = engine.sendText(peerId, text, replyToMessageId)
                callback.onSent(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                callback.onError(error)
            }
        }
    }

    override fun sendAttachment(
        peerId: String,
        uri: Uri,
        callback: TelegramUiDataSource.SendCallback,
    ) {
        scope.launch {
            try {
                val id = engine.sendAttachment(peerId, uri)
                callback.onSent(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                callback.onError(error)
            }
        }
    }

    override fun close() {
        rootJob.cancel()
    }

    private fun <T> observe(
        flow: Flow<T>,
        observer: TelegramUiDataSource.Observer<in T>,
    ): TelegramUiDataSource.Subscription {
        val job = scope.launch {
            flow.collect { observer.onChanged(it) }
        }
        return JobSubscription(job)
    }

    private suspend fun runAction(
        callback: TelegramUiDataSource.ActionCallback,
        action: suspend () -> Unit,
    ) {
        try {
            action()
            callback.onComplete()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            callback.onError(error)
        }
    }

    private class JobSubscription(
        private val job: Job,
    ) : TelegramUiDataSource.Subscription {
        override fun cancel() {
            job.cancel()
        }
    }

    private fun flowToUiMessages(
        source: Flow<List<MessagingEngine.MessageView>>,
    ): Flow<MutableList<TelegramUiMessage>> =
        kotlinx.coroutines.flow.map(source) { messages ->
            messages.map { message ->
                TelegramUiMessage(
                    id = message.id,
                    outgoing = message.isFromMe,
                    text = message.body,
                    timestamp = message.timestamp,
                    deliveryState = message.state,
                    replyToMessageId = message.replyToMessageId,
                    pinned = message.isPinned,
                    starred = message.isStarred,
                    reactions = message.reactions.map {
                        TelegramUiReaction(
                            emoji = it.emoji,
                            fromLocalUser = it.fromMe,
                        )
                    },
                    attachmentPath = message.attachmentPath,
                    attachmentName = message.attachmentName,
                    attachmentMimeType = message.attachmentMimeType,
                    attachmentSizeBytes = message.attachmentSizeBytes,
                )
            }.toMutableList()
        }
}
