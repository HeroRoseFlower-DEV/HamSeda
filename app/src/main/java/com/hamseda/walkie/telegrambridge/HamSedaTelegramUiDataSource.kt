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
import kotlinx.coroutines.flow.map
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
                TelegramUiModelMapper.conversation(item, livePeerId, isOnline)
            }.toMutableList()
        }
        return observe(projection, observer)
    }

    override fun observeLivePeer(
        observer: TelegramUiDataSource.Observer<TelegramUiLivePeerState>,
    ): TelegramUiDataSource.Subscription {
        val projection = combine(
            engine.livePeerId,
            engine.livePeerName,
            engine.livePeerProfile,
        ) { peerId, displayName, profile ->
            TelegramUiLivePeerState(
                peerId = peerId,
                displayName = displayName,
                profile = TelegramUiModelMapper.peerProfile(profile),
            )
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
        observer: TelegramUiDataSource.Observer<TelegramUiPeerProfileState>,
    ): TelegramUiDataSource.Subscription {
        require(peerId.isNotBlank()) { "peer id is empty" }
        val projection = engine.observePeerProfile(peerId).map { profile ->
            TelegramUiPeerProfileState(TelegramUiModelMapper.peerProfile(profile))
        }
        return observe(projection, observer)
    }

    override fun observeUnreadTotal(
        observer: TelegramUiDataSource.Observer<Int>,
    ): TelegramUiDataSource.Subscription = observe(engine.unreadTotal, observer)

    override fun observeOnline(
        observer: TelegramUiDataSource.Observer<Boolean>,
    ): TelegramUiDataSource.Subscription = observe(engine.online, observer)

    override fun observePeerTyping(
        observer: TelegramUiDataSource.Observer<Boolean>,
    ): TelegramUiDataSource.Subscription = observe(engine.peerTyping, observer)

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

    override fun setPinned(
        peerId: String,
        messageId: String,
        pinned: Boolean,
        callback: TelegramUiDataSource.ActionCallback,
    ) {
        scope.launch { runAction(callback) { engine.setPinned(peerId, messageId, pinned) } }
    }

    override fun setStarred(
        peerId: String,
        messageId: String,
        starred: Boolean,
        callback: TelegramUiDataSource.ActionCallback,
    ) {
        scope.launch { runAction(callback) { engine.setStarred(peerId, messageId, starred) } }
    }

    override fun setReaction(
        peerId: String,
        messageId: String,
        emoji: String?,
        callback: TelegramUiDataSource.ActionCallback,
    ) {
        scope.launch { runAction(callback) { engine.setReaction(peerId, messageId, emoji) } }
    }

    override fun deleteMessageLocally(
        peerId: String,
        messageId: String,
        callback: TelegramUiDataSource.ActionCallback,
    ) {
        scope.launch { runAction(callback) { engine.deleteMessageLocally(peerId, messageId) } }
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
        source.map { messages ->
            messages.map(TelegramUiModelMapper::message).toMutableList()
        }
}
