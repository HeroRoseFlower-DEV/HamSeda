package com.hamseda.walkie.ui.vm

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.hamseda.walkie.data.ProfilePhotoStore
import com.hamseda.walkie.messaging.MessagingEngine
import com.hamseda.walkie.ui.nextMessageWindow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** UI-facing result for one text-composer submission. */
data class ChatSendUiState(
    val requestId: Long = 0L,
    val isSending: Boolean = false,
    val succeeded: Boolean = false,
    val failed: Boolean = false,
)

/** One failed manual retry; [tick] lets the screen toast each failure once. */
data class ChatRetryFailure(
    val messageId: String,
    val tick: Long,
)

/** Conversations list: recency-ordered threads with unread badges. */
class MessagesViewModel(deps: VmDeps) : ViewModel() {
    private val engine: MessagingEngine = deps.messaging
    val conversations: StateFlow<List<MessagingEngine.ConversationView>> = engine.conversations
    val unreadTotal: StateFlow<Int> = engine.unreadTotal
    val online: StateFlow<Boolean> = engine.online
    val livePeerId: StateFlow<String> = engine.livePeerId
    val livePeerName: StateFlow<String> = engine.livePeerName
}

/**
 * One chat thread. Marks messages read while visible (drives read receipts)
 * and routes typing state to the engine. Setting the active peer in init /
 * clearing in onCleared keeps typing indicators and read routing correct.
 */
class ChatViewModel(
    private val deps: VmDeps,
    val peerId: String,
) : ViewModel() {
    private val engine: MessagingEngine = deps.messaging

    /**
     * How many of the newest messages are loaded. Starts at the engine's
     * default window; [loadOlderMessages] raises it a page at a time so
     * arbitrarily long histories stay reachable without paying the full
     * query/mapping cost up front.
     */
    private val _messageWindow = MutableStateFlow(MessagingEngine.DEFAULT_MESSAGE_WINDOW)
    val messageWindow: StateFlow<Int> = _messageWindow.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val messages: StateFlow<List<MessagingEngine.MessageView>> =
        _messageWindow
            .flatMapLatest { limit -> engine.observeMessages(peerId, limit) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * True while older history may exist beyond the loaded window: the
     * window came back full. A short window means everything is loaded.
     * Also false while a page is in flight (loaded count still belongs
     * to the previous, smaller window), which keeps the screen's scroll
     * trigger and load-older button from double-paging.
     */
    val canLoadOlderMessages: StateFlow<Boolean> =
        combine(messages, _messageWindow) { loaded, window -> loaded.size >= window }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /**
     * Pages one more chunk of older history in. No-op when the whole
     * history is already loaded or a page is still in flight (see
     * [nextMessageWindow]). Existing items keep their indices in the
     * reversed list — older messages append past the oldest end — so
     * the scroll position is preserved.
     */
    fun loadOlderMessages() {
        _messageWindow.value = nextMessageWindow(
            currentWindow = _messageWindow.value,
            loadedCount = messages.value.size,
            pageSize = OLDER_MESSAGES_PAGE,
        ) ?: return
    }
    val peerTyping: StateFlow<Boolean> = engine.peerTyping
    val online: StateFlow<Boolean> = engine.online

    private val _attachmentSending = MutableStateFlow(false)
    val attachmentSending: StateFlow<Boolean> = _attachmentSending.asStateFlow()
    private val _attachmentSendFailed = MutableStateFlow(false)
    val attachmentSendFailed: StateFlow<Boolean> = _attachmentSendFailed.asStateFlow()

    /** Peer display name from the latest conversation snapshot. */
    val peerName: StateFlow<String> =
        engine.conversations
            .map { list ->
                list.firstOrNull { it.peerId == peerId }?.peerName
                    ?: MessagingEngine.shortId(peerId)
            }
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5_000),
                MessagingEngine.shortId(peerId),
            )

    /** Stored peer profile (name + photo + online state), if ever received. */
    val peerProfile: StateFlow<MessagingEngine.PeerProfile?> =
        engine.observePeerProfile(peerId)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    init {
        engine.setActivePeer(peerId)
        launchMessageAction("mark read") { engine.markReadVisible(peerId) }
    }

    private fun launchMessageAction(
        operation: String,
        action: suspend () -> Unit,
    ) {
        viewModelScope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("ChatViewModel", "$operation failed", error)
            }
        }
    }

    private var nextSendRequestId = 0L
    private val _sendUiState = MutableStateFlow(ChatSendUiState())
    val sendUiState: StateFlow<ChatSendUiState> = _sendUiState.asStateFlow()

    /**
     * Starts one send and returns its request id. The ViewModel owns the
     * in-flight state, so rotation cannot re-enable the composer while the
     * same database transaction is still running.
     */
    fun send(text: String, replyToMessageId: String? = null): Long {
        // A second tap can arrive before Compose has recomposed the disabled
        // button. Return the active request id so the composer still receives
        // its eventual completion and clears (or preserves) the draft once.
        if (_sendUiState.value.isSending) return _sendUiState.value.requestId
        val requestId = ++nextSendRequestId
        _sendUiState.value = ChatSendUiState(requestId = requestId, isSending = true)
        viewModelScope.launch {
            try {
                engine.sendText(peerId, text, replyToMessageId)
                _sendUiState.value = ChatSendUiState(
                    requestId = requestId,
                    succeeded = true,
                )
            } catch (cancelled: CancellationException) {
                _sendUiState.value = ChatSendUiState(
                    requestId = requestId,
                    failed = true,
                )
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("ChatViewModel", "send failed", error)
                _sendUiState.value = ChatSendUiState(
                    requestId = requestId,
                    failed = true,
                )
            }
        }
        return requestId
    }

    fun sendAttachment(uri: Uri) {
        if (_attachmentSending.value) return
        // Claim synchronously: setting the flag inside the launched
        // coroutine left a window where a second call (double-tap /
        // picker result racing recomposition) also passed the check
        // and sent the attachment twice.
        _attachmentSending.value = true
        _attachmentSendFailed.value = false
        viewModelScope.launch {
            try {
                engine.sendAttachment(peerId, uri)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("ChatViewModel", "attachment send failed", error)
                _attachmentSendFailed.value = true
            } finally {
                _attachmentSending.value = false
            }
        }
    }

    private val _retryingMessageIds = MutableStateFlow<Set<String>>(emptySet())
    /** Failed messages whose manual retry is currently being re-queued. */
    val retryingMessageIds: StateFlow<Set<String>> = _retryingMessageIds.asStateFlow()
    private val _retryFailure = MutableStateFlow<ChatRetryFailure?>(null)
    val retryFailure: StateFlow<ChatRetryFailure?> = _retryFailure.asStateFlow()
    private var nextRetryFailureTick = 0L

    /**
     * Manual retry for a FAILED message. The engine resets it to QUEUED
     * with a fresh attempt budget (the label then flips to "Queued" via
     * the message flow) or returns false when it can never succeed —
     * e.g. the attachment file is gone — which the screen surfaces
     * instead of leaving a dead "Not delivered" label. Double-taps are
     * ignored while a retry for the same message is in flight.
     */
    fun retryFailed(messageId: String) {
        if (messageId in _retryingMessageIds.value) return
        _retryingMessageIds.value = _retryingMessageIds.value + messageId
        viewModelScope.launch {
            try {
                if (!engine.retryFailedMessage(peerId, messageId)) {
                    _retryFailure.value = ChatRetryFailure(messageId, ++nextRetryFailureTick)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("ChatViewModel", "retry failed", error)
                _retryFailure.value = ChatRetryFailure(messageId, ++nextRetryFailureTick)
            } finally {
                _retryingMessageIds.value = _retryingMessageIds.value - messageId
            }
        }
    }

    fun clearAttachmentSendFailed() {
        _attachmentSendFailed.value = false
    }

    fun setPinned(messageId: String, pinned: Boolean) =
        launchMessageAction("pin update") { engine.setPinned(peerId, messageId, pinned) }

    fun setStarred(messageId: String, starred: Boolean) =
        launchMessageAction("star update") { engine.setStarred(peerId, messageId, starred) }

    fun deleteMessageLocally(messageId: String) =
        launchMessageAction("local message delete") { engine.deleteMessageLocally(peerId, messageId) }

    fun setReaction(messageId: String, emoji: String?) =
        launchMessageAction("reaction update") { engine.setReaction(peerId, messageId, emoji) }

    fun onTyping(typing: Boolean) = engine.setTyping(typing)

    /**
     * Marks this chat as the visible one. Called from the screen's
     * DisposableEffect on entering composition — init runs only on first VM
     * creation, but the effect re-runs every time a cached VM is re-shown.
     */
    fun activate() = engine.setActivePeer(peerId)

    /**
     * Clears the visible-chat marker. Called from the screen's
     * DisposableEffect on leaving composition; onCleared stays as backstop.
     */
    fun clearActivePeer() = engine.setActivePeer(null)

    /** Re-marks read when new messages arrive while the thread is open. */
    fun onMessagesVisible() {
        launchMessageAction("mark read") { engine.markReadVisible(peerId) }
    }

    override fun onCleared() {
        engine.setActivePeer(null)
        super.onCleared()
    }

    private companion object {
        /** Older-history page size; matches the engine's default window. */
        const val OLDER_MESSAGES_PAGE = 1_000
    }
}

/** Factory for the chat thread ViewModel, which needs a peerId. */
class ChatVmFactory(
    private val deps: VmDeps,
    private val peerId: String,
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T =
        if (modelClass.isAssignableFrom(ChatViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            ChatViewModel(deps, peerId) as T
        } else {
            throw IllegalArgumentException("unknown VM ${modelClass.name}")
        }
}

/** User profile: display name (DataStore) + photo (app-private files). */
class ProfileViewModel(private val deps: VmDeps) : ViewModel() {
    private val photoStore = ProfilePhotoStore(deps.appContext)

    val profileName: StateFlow<String> = deps.settings.profileNameFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    private val _photoTick = MutableStateFlow(0L)
    val photoRevision: StateFlow<Long> = _photoTick.asStateFlow()
    val photoPath: StateFlow<String?> =
        _photoTick.map { photoStore.ownPhotoFile()?.absolutePath }
            .flowOn(Dispatchers.IO) // disk stat off the main thread
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _savingName = MutableStateFlow(false)
    val savingName: StateFlow<Boolean> = _savingName.asStateFlow()
    private val _nameSaveFailed = MutableStateFlow(false)
    val nameSaveFailed: StateFlow<Boolean> = _nameSaveFailed.asStateFlow()
    private val _nameSavedTick = MutableStateFlow(0L)
    val nameSavedTick: StateFlow<Long> = _nameSavedTick.asStateFlow()

    fun clearNameSaveError() {
        _nameSaveFailed.value = false
    }

    private val _photoBusy = MutableStateFlow(false)
    val photoBusy: StateFlow<Boolean> = _photoBusy.asStateFlow()
    private val _photoActionFailed = MutableStateFlow(false)
    val photoActionFailed: StateFlow<Boolean> = _photoActionFailed.asStateFlow()

    fun setName(name: String) {
        if (_savingName.value) return
        // Claim synchronously (see ChatViewModel.sendAttachment): a flag
        // set inside the coroutine does not stop a same-frame second call.
        _savingName.value = true
        _nameSaveFailed.value = false
        viewModelScope.launch {
            try {
                deps.settings.setProfileName(name)
                _nameSavedTick.value += 1L
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("ProfileViewModel", "profile name save failed", error)
                _nameSaveFailed.value = true
            } finally {
                _savingName.value = false
            }
        }
    }

    fun setPhoto(uri: Uri) {
        if (_photoBusy.value) return
        _photoBusy.value = true
        _photoActionFailed.value = false
        viewModelScope.launch {
            try {
                val file = photoStore.importOwnPhoto(uri)
                if (file != null) {
                    _photoTick.value += 1L // increment: same-ms wall-clock values conflate in StateFlow
                } else {
                    _photoActionFailed.value = true
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("ProfileViewModel", "profile photo import failed", error)
                _photoActionFailed.value = true
            } finally {
                _photoBusy.value = false
            }
        }
    }

    fun removePhoto() {
        if (_photoBusy.value) return
        _photoBusy.value = true
        _photoActionFailed.value = false
        viewModelScope.launch {
            try {
                if (photoStore.removeOwnPhoto()) {
                    _photoTick.value += 1L // increment: same-ms wall-clock values conflate in StateFlow
                } else {
                    _photoActionFailed.value = true
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("ProfileViewModel", "profile photo removal failed", error)
                _photoActionFailed.value = true
            } finally {
                _photoBusy.value = false
            }
        }
    }
}
