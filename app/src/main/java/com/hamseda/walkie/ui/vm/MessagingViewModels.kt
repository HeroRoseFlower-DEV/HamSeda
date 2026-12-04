package com.hamseda.walkie.ui.vm

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.hamseda.walkie.data.AttachmentStore
import com.hamseda.walkie.data.ProfilePhotoStore
import com.hamseda.walkie.messaging.MessagingEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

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

    private val recentMessages: StateFlow<List<MessagingEngine.MessageView>> =
        engine.observeMessages(peerId, PAGE_SIZE)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val olderMessages = MutableStateFlow<List<MessagingEngine.MessageView>>(emptyList())
    private val _loadingOlder = MutableStateFlow(false)
    val loadingOlder: StateFlow<Boolean> = _loadingOlder
    private val _hasMoreOlder = MutableStateFlow(true)
    val hasMoreOlder: StateFlow<Boolean> = _hasMoreOlder

    /** Chronological merged history; only the newest 50 rows stay live-observed in Room. */
    val messages: StateFlow<List<MessagingEngine.MessageView>> =
        combine(recentMessages, olderMessages) { recent, older ->
            (older + recent)
                .distinctBy { it.id }
                .sortedWith(compareBy<MessagingEngine.MessageView> { it.createdAt }.thenBy { it.id })
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val peerTyping: StateFlow<Boolean> = engine.peerTyping
    val online: StateFlow<Boolean> = engine.online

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

    enum class ActionError { ATTACHMENT_TOO_LARGE, ATTACHMENT_FAILED, RETRY_UNAVAILABLE }
    private val _actionError = MutableStateFlow<ActionError?>(null)
    val actionError: StateFlow<ActionError?> = _actionError

    init {
        engine.setActivePeer(peerId)
        viewModelScope.launch { engine.markReadVisible(peerId) }
        // Decide whether older history exists once, from the first Room page.
        viewModelScope.launch {
            recentMessages.collect { rows ->
                if (!_pagingInitialized && rows.isNotEmpty()) {
                    _pagingInitialized = true
                    _hasMoreOlder.value = rows.size == PAGE_SIZE
                } else if (!_pagingInitialized && rows.isEmpty()) {
                    _pagingInitialized = true
                    _hasMoreOlder.value = false
                }
            }
        }
    }

    private var _pagingInitialized = false

    /** Requests one older keyset page when the user reaches the top of loaded history. */
    fun loadOlderMessages() {
        if (_loadingOlder.value || !_hasMoreOlder.value) return
        val cursor = messages.value.firstOrNull() ?: return
        _loadingOlder.value = true
        viewModelScope.launch {
            try {
                val page = engine.loadOlderMessages(
                    peerId = peerId,
                    beforeCreatedAt = cursor.createdAt,
                    beforeId = cursor.id,
                    limit = PAGE_SIZE,
                )
                if (page.size < PAGE_SIZE) _hasMoreOlder.value = false
                if (page.isNotEmpty()) {
                    olderMessages.value = (page + olderMessages.value).distinctBy { it.id }
                }
            } catch (error: Exception) {
                android.util.Log.w("ChatViewModel", "older message page failed", error)
            } finally {
                _loadingOlder.value = false
            }
        }
    }

    fun send(text: String) {
        viewModelScope.launch {
            runCatching { engine.sendText(peerId, text) }
                .onFailure { android.util.Log.w("ChatViewModel", "send failed", it) }
        }
    }

    fun sendAttachment(uri: Uri) {
        viewModelScope.launch {
            try {
                engine.sendAttachment(peerId, uri)
            } catch (error: AttachmentStore.TooLargeException) {
                _actionError.value = ActionError.ATTACHMENT_TOO_LARGE
                android.util.Log.w("ChatViewModel", "attachment exceeds size limit", error)
            } catch (error: Exception) {
                _actionError.value = ActionError.ATTACHMENT_FAILED
                android.util.Log.w("ChatViewModel", "attachment send failed", error)
            }
        }
    }

    fun retry(messageId: String) {
        viewModelScope.launch {
            try {
                if (!engine.retryFailedMessage(peerId, messageId)) {
                    _actionError.value = ActionError.RETRY_UNAVAILABLE
                }
            } catch (error: Exception) {
                _actionError.value = ActionError.RETRY_UNAVAILABLE
                android.util.Log.w("ChatViewModel", "message retry failed", error)
            }
        }
    }

    fun clearActionError() {
        _actionError.value = null
    }

    fun onTyping(typing: Boolean) = engine.setTyping(typing)

    fun activate() = engine.setActivePeer(peerId)

    fun clearActivePeer() = engine.setActivePeer(null)

    fun onMessagesVisible() {
        viewModelScope.launch { engine.markReadVisible(peerId) }
    }

    override fun onCleared() {
        engine.setActivePeer(null)
        super.onCleared()
    }

    companion object {
        private const val PAGE_SIZE = 50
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
    val photoPath: StateFlow<String?> =
        _photoTick.map { photoStore.ownPhotoFile()?.absolutePath }
            .flowOn(Dispatchers.IO) // disk stat off the main thread
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun setName(name: String) {
        viewModelScope.launch {
            runCatching { deps.settings.setProfileName(name) }
        }
    }

    fun setPhoto(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            photoStore.importOwnPhoto(uri)
            _photoTick.value = System.currentTimeMillis()
        }
    }

    fun removePhoto() {
        viewModelScope.launch(Dispatchers.IO) {
            photoStore.removeOwnPhoto()
            _photoTick.value = System.currentTimeMillis()
        }
    }
}
