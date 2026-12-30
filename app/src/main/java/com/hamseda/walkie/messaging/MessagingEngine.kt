package com.hamseda.walkie.messaging

import android.content.Context
import android.net.Uri
import android.util.Log
import com.hamseda.walkie.data.AttachmentStore
import com.hamseda.walkie.data.ProfilePhotoStore
import com.hamseda.walkie.data.SettingsRepository
import com.hamseda.walkie.data.security.DecryptCache
import com.hamseda.walkie.data.msg.MessageDao
import com.hamseda.walkie.data.msg.MessageDatabase
import com.hamseda.walkie.data.msg.MessageEntity
import com.hamseda.walkie.data.msg.MessageState
import com.hamseda.walkie.data.msg.MessageReactionEntity
import com.hamseda.walkie.data.msg.SecureText
import com.hamseda.walkie.data.msg.OutboxEntity
import com.hamseda.walkie.data.msg.OutboxItem
import com.hamseda.walkie.data.msg.PeerEntity
import com.hamseda.walkie.proto.MessageType
import com.hamseda.walkie.transfer.LocalSendTransferEngine
import com.hamseda.walkie.proto.MessagingCodec
import com.hamseda.walkie.proto.MsgCodecException
import com.hamseda.walkie.proto.Protocol
import com.hamseda.walkie.proto.Uuid7
import com.hamseda.walkie.session.SessionManager
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Offline text messaging over the existing E2E-encrypted session pipes
 * (Bluetooth Classic RFCOMM / Wi-Fi Direct). Briar-style architecture:
 * the encrypted session is just a pipe; reliability semantics live here.
 *
 * - **Send:** persist + outbox row in ONE Room transaction → drain when a
 *   transport is up → states QUEUED → SENT → DELIVERED (ACK) → READ.
 * - **Receive:** idempotent inbox (INSERT OR IGNORE) → persist → batched ACK.
 * - **Reconnect:** MSG_HELLO{lastSeenSeq} exchange; outbox replays seq >
 *   lastSeen. Replay protection comes from the session's per-frame sequence
 *   window — every messaging frame passes through it before reaching here.
 * - **Typing:** ephemeral, never persisted, ≤1 frame/3s, 8s TTL, only while
 *   a chat is open (which implies the app is foregrounded).
 */
class MessagingEngine(
    appContext: Context,
    private val settings: SettingsRepository,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val dao: MessageDao = MessageDatabase.get(appContext).messageDao()
    private val photoStore = ProfilePhotoStore(appContext)
    private val attachmentStore = AttachmentStore(appContext)

    /** Cached, failure-isolating decoder for raw ciphertext rows. */
    private val decryptCache = DecryptCache.shared

    init {
        // One best-effort orphan sweep per engine creation: plaintext
        // attachment/photo files whose DB reference never landed (or
        // whose unlink was lost to a crash) must not accumulate
        // forever. Each sweep runs only after its referenced-path
        // query succeeds; a failed query skips that sweep entirely.
        scope.launch(Dispatchers.IO) {
            runCatching {
                attachmentStore.collectOrphans(dao.attachmentPaths().toSet())
            }.onFailure { Log.w(TAG, "attachment orphan GC skipped", it) }
            runCatching {
                photoStore.collectOrphans(dao.peerPhotoPaths().toSet())
            }.onFailure { Log.w(TAG, "peer photo orphan GC skipped", it) }
            // One bounded received-history prune pass per engine
            // creation: advances watermark floors and deletes covered
            // tombstone/inbox rows far behind them (see
            // ReceivedHistoryPruning). Never touches the outbox or
            // anything above a peer's watermark.
            runCatching {
                val result = dao.pruneReceivedHistory()
                if (result.tombstonesDeleted > 0 || result.inboxRowsDeleted > 0) {
                    Log.i(
                        TAG,
                        "pruned received history: ${result.tombstonesDeleted} tombstones, " +
                            "${result.inboxRowsDeleted} inbox rows",
                    )
                }
            }.onFailure { Log.w(TAG, "received-history prune skipped", it) }
        }
    }

    /** Independent LocalSend v2.2 file transfer over pinned HTTPS/Wi-Fi Direct. */
    val fileTransfers = LocalSendTransferEngine(appContext, settings, scope)

    @Volatile private var manager: SessionManager? = null

    /**
     * Guards only SHORT critical sections: outgoing insert, outbox claim,
     * and post-send state update. It is never held across a network send,
     * so queueing a new text never waits behind an attachment stream.
     */
    private val sendMutex = Mutex()

    /**
     * Single-drainer gate (preserves senderSeq wire order: exactly one
     * drain pass sends at a time). Callers that find a drain already
     * running flag [drainRequested] and return immediately instead of
     * queueing behind a multi-megabyte attachment send; the running
     * drain loops once more and claims their newly queued rows.
     */
    private val drainGate = Any()
    private var drainActive = false
    private var drainRequested = false

    /** MsgIds a drain pass is currently sending (registered under [sendMutex] at claim). */
    private val inFlightSendIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * In-flight sends that must stop at the next chunk boundary: the user
     * deleted the message, or the peer ACKed it mid-send (it already has
     * a copy, so streaming the remainder is pure waste).
     */
    private val abortedSendIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Peer of the live session (identity fingerprint, else transport name). */
    private val currentPeerId = MutableStateFlow("")

    /** Public view of the live session peer; empty when offline. */
    val livePeerId: StateFlow<String> = currentPeerId.asStateFlow()

    /** Display name of the live peer, or empty when offline. */
    val livePeerName: StateFlow<String> =
        currentPeerId.map { if (it.isEmpty()) "" else peerDisplayName(it) }
            .stateIn(scope, SharingStarted.Eagerly, "")

    /** Chat currently open in the UI; null when no chat is visible. */
    private val activePeer = MutableStateFlow<String?>(null)

    /**
     * Per-peer HELLO cursors: how far THIS peer has seen of our outbox.
     * Strictly per-peer — senderSeq spaces are independent per peer, so a
     * single global cursor lets one peer's HELLO silently "deliver" (drop)
     * another peer's queued rows (round-6 C1). Skip re-sending seq <= the
     * cursor on drain.
     */
    private val helloLastSeenSeq = ConcurrentHashMap<String, Long>()

    /**
     * Reaction keys (messageId to updatedAt) already sent in the
     * CURRENT session, live or via replay: the replay dedupes against
     * this so one session never sends the same reaction twice. Cleared
     * when the session goes down — frames queued into a dead session
     * may never have reached the peer, so the next session replays
     * afresh (within the per-session bound).
     */
    private val reactionSentThisSession: MutableSet<Pair<String, Long>> =
        ConcurrentHashMap.newKeySet()

    /**
     * Per-peer rotating window offset for bounded reaction replay
     * (see ReactionReplay): successive sessions cover successive
     * slices of a large reaction history instead of resending the
     * same newest slice forever. Process-lifetime only.
     */
    private val reactionReplayOffsets = ConcurrentHashMap<String, Int>()

    // ------------------------------------------------------------ observables

    data class ConversationView(
        val peerId: String,
        val peerName: String,
        val lastBody: String,
        val lastTimestamp: Long,
        val lastIsFromMe: Boolean,
        val unread: Int,
        /** Latest row could not be decrypted; lastBody is a placeholder. */
        val isCorrupt: Boolean = false,
    )

    data class MessageView(
        val id: String,
        val isFromMe: Boolean,
        val body: String,
        val timestamp: Long,
        val state: Int,
        val replyToMessageId: String? = null,
        val isPinned: Boolean = false,
        val isStarred: Boolean = false,
        val reactions: List<ReactionView> = emptyList(),
        val attachmentPath: String? = null,
        val attachmentName: String? = null,
        val attachmentMimeType: String? = null,
        val attachmentSizeBytes: Long? = null,
        /** A secure field could not be decrypted; body/name is a placeholder. */
        val isCorrupt: Boolean = false,
    )

    data class ReactionView(
        val emoji: String,
        val fromMe: Boolean,
    )

    /** Conversations ordered by recency, with unread badges. */
    val conversations: StateFlow<List<ConversationView>> =
        combine(
            dao.observeLatestPerPeerRaw(),
            dao.observeUnread(),
        ) { latest, unreadRows ->
            val unreadByPeer = unreadRows.associate { it.peerId to it.unread }
            latest.map { last ->
                // Current profile name wins over the name denormalized
                // onto the message at insert time; either may be
                // corrupt, in which case fall through to the next.
                val profileName = last.profileNameCipher
                    ?.let { decryptCache.decryptOrNull(it) }
                    .orEmpty()
                val messageName = decryptCache.decryptOrNull(last.peerNameCipher).orEmpty()
                val attachmentName = last.attachmentNameCipher
                    ?.let { decryptCache.decryptOrNull(it) }
                val body = decryptCache.decryptOrNull(last.bodyCipher)
                ConversationView(
                    peerId = last.peerId,
                    peerName = profileName.ifEmpty { messageName }
                        .ifEmpty { shortId(last.peerId) },
                    lastBody = attachmentName?.let { "📎 $it" }
                        ?: body ?: CORRUPT_PLACEHOLDER,
                    lastTimestamp = last.timestamp,
                    lastIsFromMe = last.isFromMe,
                    unread = unreadByPeer[last.peerId] ?: 0,
                    isCorrupt = body == null ||
                        (last.attachmentNameCipher != null && attachmentName == null),
                )
            }
        }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    val unreadTotal: StateFlow<Int> =
        dao.observeUnread().map { rows -> rows.sumOf { it.unread } }
            .stateIn(scope, SharingStarted.Eagerly, 0)

    /** True while the peer's typing indicator is live (open chat only). */
    private val _peerTyping = MutableStateFlow(false)
    val peerTyping: StateFlow<Boolean> = _peerTyping.asStateFlow()
    private var typingTimeoutJob: Job? = null
    /** Jobs launched by attach(); cancelled in detach() so a stale manager is never observed. */
    private val attachJobs = mutableListOf<Job>()

    /** Whether any encrypted session is currently up. */
    private val _online = MutableStateFlow(false)
    val online: StateFlow<Boolean> = _online.asStateFlow()

    /**
     * Newest [limit] messages of the conversation, oldest first.
     * The window bounds query + mapping cost for arbitrarily long
     * histories; raise [limit] to page older history in (normal
     * histories are far below the default and see everything).
     * Corrupt rows render as placeholders instead of killing the Flow.
     */
    fun observeMessages(
        peerId: String,
        limit: Int = DEFAULT_MESSAGE_WINDOW,
    ): Flow<List<MessageView>> =
        combine(
            dao.observeConversationWindowRaw(peerId, limit),
            dao.observeReactionsWindow(peerId, limit),
        ) { list, reactionRows ->
            val reactionsByMessage = reactionRows
                .filter { it.emoji.isNotEmpty() }
                .groupBy { it.messageId }
            list.map { message ->
                val body = decryptCache.decryptOrNull(message.bodyCipher)
                val attachmentName = message.attachmentNameCipher
                    ?.let { decryptCache.decryptOrNull(it) }
                MessageView(
                    id = message.id,
                    isFromMe = message.isFromMe,
                    body = body ?: CORRUPT_PLACEHOLDER,
                    timestamp = message.timestamp,
                    state = message.state,
                    replyToMessageId = message.replyToMessageId,
                    isPinned = message.isPinned,
                    isStarred = message.isStarred,
                    attachmentPath = message.attachmentPath,
                    attachmentName = attachmentName,
                    attachmentMimeType = message.attachmentMimeType,
                    attachmentSizeBytes = message.attachmentSizeBytes,
                    isCorrupt = body == null ||
                        (message.attachmentNameCipher != null && attachmentName == null),
                    reactions = reactionsByMessage[message.id].orEmpty().map {
                        ReactionView(it.emoji, it.reactorId == MessageReactionEntity.LOCAL_REACTOR_ID)
                    },
                )
            }
        }

    // ---------------------------------------------------------------- attach

    fun attach(manager: SessionManager) {
        if (this.manager === manager) return
        detach()
        this.manager = manager
        manager.messagingListener = SessionManager.MessagingFrameListener { type, plaintext ->
            onFrame(type, plaintext)
        }
        startFrameProcessor()
        startAckBatcher()
        attachJobs += scope.launch {
            manager.phase.collect { phase ->
                val up = phase == SessionManager.Phase.IN_SESSION
                _online.value = up
                if (up) {
                    try {
                        fileTransfers.onSessionStarted(manager)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        fileTransfers.onSessionStartFailed(error)
                        Log.w(TAG, "secure LocalSend endpoint could not start", error)
                    }
                    refreshPeerId()
                    // Fresh HELLO exchange on every session: forget this
                    // peer's old cursor until its HELLO re-advertises it.
                    helloLastSeenSeq.remove(currentPeerId.value)
                    sendHello()
                    sendProfile()
                    drainOutbox()
                    sendLocalReactions(currentPeerId.value)
                } else {
                    fileTransfers.onSessionEnded()
                    currentPeerId.value = ""
                    reactionSentThisSession.clear()
                    _peerTyping.value = false
                    typingTimeoutJob?.cancel()
                    clearTextReassembly()
                    clearPhotoReassembly()
                    clearAttachmentTransfers()
                }
            }
        }
        // Periodic retry sweep for backoff entries while online.
        attachJobs += scope.launch {
            while (true) {
                delay(RETRY_SWEEP_MS)
                if (_online.value) drainOutbox()
                pruneAttachmentTransfers()
            }
        }
    }

    fun detach() {
        attachJobs.forEach { it.cancel() }
        attachJobs.clear()
        manager?.messagingListener = null
        fileTransfers.onSessionEnded()
        manager = null
        _online.value = false
        // Honor the livePeerId/livePeerName contract ("empty when offline"):
        // otherwise they keep publishing the last fingerprint/name after
        // every session end without an immediate re-attach.
        currentPeerId.value = ""
        // Typing state belongs to the dead session: the phase collector
        // that normally clears it is cancelled by detach() itself, so
        // without this the indicator could outlive the session to its TTL.
        _peerTyping.value = false
        typingTimeoutJob?.cancel()
        helloLastSeenSeq.clear()
        reactionSentThisSession.clear()
        // Drop partial chunk reassemblies: they belong to the old session's
        // key material and must never complete under a new one.
        clearTextReassembly()
        clearPhotoReassembly()
        clearAttachmentTransfers()
        // Drain both queues (round-7 I1): entries still queued here were
        // delivered by the dead session and must never be processed or
        // flushed under the next one. The consumer/batcher jobs keep
        // running (they live for the engine's lifetime and must stay
        // single — two frame processors would break wire order), but
        // anything they already dequeued is stopped by the enqueue-time
        // peer tag check, and anything enqueued from now on tags the new
        // peer. Plaintexts are wiped, as the consumer would have done.
        while (true) {
            val stale = frameChannel.tryReceive().getOrNull() ?: break
            stale.plaintext.fill(0)
        }
        while (ackChannel.tryReceive().isSuccess) {
            // ACK ids of the dead session are dropped: their senders
            // retry, and a fresh session re-ACKs on redelivery.
        }
    }

    // --------------------------------------------------------- local chat actions

    suspend fun setPinned(peerId: String, msgId: String, pinned: Boolean) {
        dao.setPinned(peerId, msgId, pinned)
    }

    suspend fun setStarred(peerId: String, msgId: String, starred: Boolean) {
        dao.setStarred(peerId, msgId, starred)
    }

    suspend fun deleteMessageLocally(peerId: String, msgId: String) {
        val message = dao.getMessageMeta(msgId) ?: return
        if (message.peerId != peerId) return
        // Serialize with the drain claim (same mutex): either the claim
        // registered this id in-flight first — then flag it aborted so
        // the stream stops at the next chunk instead of delivering a
        // message the user just deleted (unlinking the file alone does
        // not stop an already-open stream) — or the delete wins and the
        // claim query never sees the row (outbox cascades with it).
        val deleted = sendMutex.withLock {
            if (msgId in inFlightSendIds) abortedSendIds.add(msgId)
            dao.deleteMessageLocally(peerId, msgId) > 0
        }
        if (deleted) {
            attachmentStore.deleteLocalFile(message.attachmentPath)
        }
    }

    /**
     * Manual retry for a message that exhausted its automatic attempts
     * (state FAILED, outbox row gone). Resets it to QUEUED with a fresh
     * attempt budget and re-triggers the drain; the senderSeq is kept,
     * so a peer that actually received it resolves via HELLO/ACK dedup
     * instead of storing a duplicate. Returns false when the message is
     * not a failed outgoing message of [peerId], or its attachment file
     * no longer exists (retrying could never succeed).
     */
    suspend fun retryFailedMessage(peerId: String, msgId: String): Boolean {
        val requeued = sendMutex.withLock {
            val message = dao.getMessageMeta(msgId) ?: return@withLock false
            if (message.peerId != peerId || !message.isFromMe ||
                message.state != MessageState.FAILED
            ) return@withLock false
            if (message.attachmentPath != null &&
                attachmentStore.existingLocalFile(message.attachmentPath) == null
            ) return@withLock false
            dao.requeueFailed(msgId)
        }
        if (requeued) scope.launch { drainOutbox() }
        return requeued
    }

    /** Persist the newest local reaction, including empty clear tombstones. */
    suspend fun setReaction(peerId: String, msgId: String, emoji: String?) {
        val message = dao.getMessageMeta(msgId) ?: return
        if (message.peerId != peerId) return
        val normalized = emoji.orEmpty()
        val previous = dao.getReaction(msgId, MessageReactionEntity.LOCAL_REACTOR_ID)
        val updatedAt = maxOf(System.currentTimeMillis(), (previous?.updatedAt ?: 0L) + 1L)
        dao.upsertReaction(
            MessageReactionEntity(
                peerId = peerId,
                messageId = msgId,
                reactorId = MessageReactionEntity.LOCAL_REACTOR_ID,
                emoji = normalized,
                updatedAt = updatedAt,
            ),
        )
        if (currentPeerId.value == peerId && _online.value) {
            val mgr = manager ?: return
            if (!isLiveSession(mgr, peerId)) return
            runCatching {
                sendEncodedFrame(mgr, MessageType.REACTION) {
                    MessagingCodec.encodeReaction(UUID.fromString(msgId), updatedAt, normalized)
                }
            }.onSuccess { queued ->
                // Dedupe against this session's replay: a reaction
                // already sent live is not replayed again.
                if (queued) reactionSentThisSession.add(msgId to updatedAt)
            }.onFailure { Log.w(TAG, "reaction send failed", it) }
        }
    }

    /**
     * Replays local reactions so the peer converges to the newest
     * state, bounded per session (see [ReactionReplay]): at most
     * [ReactionReplay.MAX_PER_SESSION] frames, newest first, rotating
     * across sessions, never repeating a reaction already sent in this
     * session. The candidate read is bounded too — a long history must
     * not flood every reconnect or materialize unboundedly.
     */
    private suspend fun sendLocalReactions(peerId: String) {
        val mgr = manager ?: return
        if (!_online.value || currentPeerId.value != peerId) return
        val rows = dao.recentReactionsByParticipant(
            peerId,
            MessageReactionEntity.LOCAL_REACTOR_ID,
            ReactionReplay.MAX_CANDIDATES,
        )
        val plan = ReactionReplay.plan(
            candidates = rows.map {
                ReactionReplay.Candidate(it.messageId, it.updatedAt, it.emoji)
            },
            alreadySent = reactionSentThisSession,
            offset = reactionReplayOffsets[peerId] ?: 0,
        )
        var processed = 0
        try {
            for (candidate in plan.toSend) {
                if (manager !== mgr || !_online.value || currentPeerId.value != peerId) return
                val payload = try {
                    MessagingCodec.encodeReaction(
                        UUID.fromString(candidate.messageId),
                        candidate.updatedAt,
                        candidate.emoji,
                    )
                } catch (e: Exception) {
                    // Permanently unencodable (corrupt stored id): count
                    // it processed so the rotation moves past it instead
                    // of retrying it every session.
                    Log.w(TAG, "stored reaction could not be encoded", e)
                    reactionSentThisSession.add(candidate.sentKey)
                    processed++
                    continue
                }
                // Respect the same bounded outbound queue as live speech/control.
                // If it is congested, wait for the sender to drain instead of
                // silently abandoning the remainder of the reaction snapshot.
                var waits = 0
                while (mgr.outboundQueueFreeSlots() < 8 && waits < 50 &&
                    manager === mgr && _online.value && currentPeerId.value == peerId
                ) {
                    delay(100)
                    waits++
                }
                if (manager !== mgr || !_online.value || currentPeerId.value != peerId) {
                    payload.fill(0)
                    return
                }
                try {
                    if (mgr.outboundQueueFreeSlots() == 0 ||
                        !mgr.sendMessagingFrame(MessageType.REACTION, payload)
                    ) return
                } finally {
                    payload.fill(0)
                }
                reactionSentThisSession.add(candidate.sentKey)
                processed++
            }
        } finally {
            // Resume after what was actually processed; an interrupted
            // replay continues its window next session.
            if (plan.candidateCount > 0) {
                reactionReplayOffsets[peerId] = plan.nextOffset(processed)
            }
        }
    }

    private suspend fun onReactionFrame(reaction: MessagingCodec.DecodedReaction, peerId: String) {
        val messageId = reaction.msgId.toString()
        val message = dao.getMessageMeta(messageId) ?: return
        if (message.peerId != peerId) return
        // updatedAt is peer-controlled: clamp it so a far-future value
        // (e.g. Long.MAX_VALUE) cannot permanently lock out every later
        // legitimate reaction from this peer.
        val effectiveUpdatedAt = minOf(
            reaction.updatedAt,
            System.currentTimeMillis() + REACTION_CLOCK_SKEW_MS,
        )
        val previous = dao.getReaction(messageId, peerId)
        if (previous != null && previous.updatedAt >= effectiveUpdatedAt) return
        dao.upsertReaction(
            MessageReactionEntity(
                peerId = peerId,
                messageId = messageId,
                reactorId = peerId,
                emoji = reaction.emoji,
                updatedAt = effectiveUpdatedAt,
            ),
        )
    }

    // ------------------------------------------------------------------ send

    /**
     * Queues a text for [peerId]. Returns the message id. Throws
     * [IllegalArgumentException] for blank or oversize input.
     */
    suspend fun sendText(peerId: String, text: String, replyToMessageId: String? = null): String {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty()) { "empty message" }
        require(trimmed.toByteArray(Charsets.UTF_8).size <= Protocol.MSG_MAX_BYTES) {
            "message exceeds ${Protocol.MSG_MAX_BYTES} bytes"
        }
        if (replyToMessageId != null) {
            require(dao.getMessageMeta(replyToMessageId)?.peerId == peerId) {
                "reply target does not belong to this conversation"
            }
        }
        val msgId = Uuid7.generate()
        val entity = MessageEntity(
            id = msgId.toString(),
            peerId = peerId,
            peerName = SecureText(peerDisplayName(peerId)),
            isFromMe = true,
            // Replaced by the database's atomic per-peer sequence allocator.
            senderSeq = 0L,
            body = SecureText(trimmed),
            timestamp = System.currentTimeMillis(),
            replyToMessageId = replyToMessageId,
            state = MessageState.QUEUED,
        )
        sendMutex.withLock {
            dao.insertOutgoingWithNextSequence(entity, OutboxEntity(msgId = msgId.toString()))
        }
        // Delivery is async: return once queued. Awaiting the drain here
        // kept the composer disabled (VM isSending) for the whole backlog
        // ahead of this message, e.g. an 8 MiB attachment stream.
        scope.launch { drainOutbox() }
        return entity.id
    }

    /**
     * Copies a selected SAF document into app-private storage and queues it
     * as a normal durable chat item. The original picker URI is never stored.
     */
    suspend fun sendAttachment(peerId: String, uri: Uri): String {
        require(peerId.isNotBlank()) { "peer id is empty" }
        val id = Uuid7.generate()
        val stored = attachmentStore.importFromUri(uri, id)
        var queued = false
        try {
            sendMutex.withLock {
                val entity = MessageEntity(
                    id = id.toString(),
                    peerId = peerId,
                    peerName = SecureText(peerDisplayName(peerId)),
                    isFromMe = true,
                    // Replaced by the database's atomic per-peer sequence allocator.
                    senderSeq = 0L,
                    body = SecureText(""),
                    timestamp = System.currentTimeMillis(),
                    attachmentPath = stored.file.absolutePath,
                    attachmentName = SecureText(stored.displayName),
                    attachmentMimeType = stored.mimeType,
                    attachmentSizeBytes = stored.sizeBytes,
                    attachmentSha256 = stored.sha256Hex,
                    state = MessageState.QUEUED,
                )
                dao.insertOutgoingWithNextSequence(entity, OutboxEntity(msgId = id.toString()))
                queued = true
            }
            scope.launch { drainOutbox() }
            return id.toString()
        } finally {
            if (!queued) attachmentStore.deleteLocalFile(stored.file.absolutePath)
        }
    }

    /**
     * Drains due outbox entries for the CONNECTED peer only, while its
     * session is up. Strictly scoped: a row queued for peer A must never
     * be sent on peer B's session (confidentiality) nor be dropped by
     * B's HELLO cursor (silent data loss) — round-6 C1.
     *
     * One drainer at a time (senderSeq wire order), but no caller ever
     * waits behind a running drain: it flags [drainRequested] and
     * returns, and the running drain loops to claim the new rows. Within
     * a pass each item is claimed under [sendMutex], sent WITHOUT the
     * mutex, and its state updated under the mutex again — so inserting
     * a new message never blocks behind an attachment stream.
     */
    private suspend fun drainOutbox() {
        synchronized(drainGate) {
            if (drainActive) {
                drainRequested = true
                return
            }
            drainActive = true
        }
        try {
            var moreMayBeDue = true
            while (moreMayBeDue || synchronized(drainGate) { drainRequested }) {
                synchronized(drainGate) { drainRequested = false }
                moreMayBeDue = try {
                    drainPass()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // A drain failure must not kill the retry sweep or
                    // fail a send whose message is already safely queued;
                    // the sweep retries while online.
                    Log.w(TAG, "outbox drain pass failed", error)
                    false
                }
            }
        } finally {
            val relaunch = synchronized(drainGate) {
                drainActive = false
                val requested = drainRequested
                drainRequested = false
                requested
            }
            // A request that landed while this drain was finishing (or
            // being cancelled) still gets its pass.
            if (relaunch) scope.launch { drainOutbox() }
        }
    }

    /**
     * One drain pass: up to [DRAIN_BATCH] items, claimed one at a time in
     * senderSeq order. Returns true when the batch cap was hit and more
     * rows may be due, so the caller loops immediately.
     */
    private suspend fun drainPass(): Boolean {
        val mgr = manager ?: return false
        if (!_online.value) return false
        val peerId = currentPeerId.value
        if (peerId.isEmpty()) return false
        var processed = 0
        while (processed < DRAIN_BATCH) {
            // Claim under the mutex: re-validate the session snapshot,
            // take the next due row, and register it in-flight so a
            // concurrent delete/ACK can abort its send. Rows the peer's
            // HELLO already covers are ack-dropped here, never sent.
            var stopPass = false
            val item = sendMutex.withLock {
                val due = if (!isLiveSession(mgr, peerId)) null
                else dao.dueOutboxRaw(peerId, System.currentTimeMillis(), 1).firstOrNull()
                when {
                    due == null || due.peerId != peerId -> {
                        stopPass = true
                        null
                    }
                    due.senderSeq <= (helloLastSeenSeq[peerId] ?: 0L) -> {
                        dao.ackDelivered(due.msgId)
                        null
                    }
                    else -> {
                        // Decode through the cache with per-row failure
                        // isolation: one corrupt queued row is
                        // quarantined as FAILED (message row kept,
                        // user-visible, deletable) instead of throwing
                        // on every drain pass and head-of-line blocking
                        // every later seq for this peer forever.
                        val body = decryptCache.decryptOrNull(due.bodyCipher)
                        val attachmentName = due.attachmentNameCipher
                            ?.let { decryptCache.decryptOrNull(it) }
                        if (body == null ||
                            (due.attachmentNameCipher != null && attachmentName == null)
                        ) {
                            Log.w(TAG, "quarantining undecryptable outbox row ${due.msgId}")
                            dao.failOutbox(due.msgId)
                            null
                        } else {
                            inFlightSendIds.add(due.msgId)
                            OutboxItem(
                                msgId = due.msgId,
                                peerId = due.peerId,
                                senderSeq = due.senderSeq,
                                body = SecureText(body),
                                replyToMessageId = due.replyToMessageId,
                                attachmentPath = due.attachmentPath,
                                attachmentName = attachmentName?.let { SecureText(it) },
                                attachmentMimeType = due.attachmentMimeType,
                                attachmentSizeBytes = due.attachmentSizeBytes,
                                attachmentSha256 = due.attachmentSha256,
                                timestamp = due.timestamp,
                                attempts = due.attempts,
                                nextRetryAt = due.nextRetryAt,
                            )
                        }
                    }
                }
            }
            if (stopPass) return false
            processed++
            if (item == null) continue // ack-dropped via HELLO or quarantined; claim next
            try {
                // Wait briefly for the 64-slot outbound queue to drain
                // instead of treating queue saturation from a large
                // backlog as a transport failure (which would burn
                // MAX_ATTEMPTS). Bounded, and outside the mutex.
                var waited = 0
                while (mgr.outboundQueueFreeSlots() < MIN_OUTBOX_QUEUE_HEADROOM &&
                    waited < 10 &&
                    isLiveSession(mgr, peerId) &&
                    item.msgId !in abortedSendIds
                ) {
                    delay(100)
                    waited++
                }
                if (!isLiveSession(mgr, peerId)) return false
                if (item.msgId in abortedSendIds) continue
                if (mgr.outboundQueueFreeSlots() < MIN_OUTBOX_QUEUE_HEADROOM) return false
                // The network send itself: no lock held.
                val ok = sendItem(mgr, item, peerId)
                // Retry timing runs from send COMPLETION, not drain
                // start: a large attachment can stream longer than
                // RESEND_DELAY_MS, and start-based timing made it due
                // again the moment it finished — an immediate full
                // re-transfer before the peer could ACK.
                val completedAt = System.currentTimeMillis()
                val aborted = item.msgId in abortedSendIds
                if (!aborted) {
                    sendMutex.withLock {
                        if (ok) {
                            // Guarded: a resend racing the ACK/read
                            // receipt must not downgrade DELIVERED/READ.
                            dao.advanceToSent(item.msgId)
                        }
                        // Attempts counts EVERY send, including
                        // successful-but-unacked resends (round-7 L8):
                        // a peer that never ACKs must not keep this row
                        // resending forever, never reaching FAILED.
                        val attempts = item.attempts + 1
                        if (attempts > MAX_ATTEMPTS) {
                            dao.failOutbox(item.msgId)
                        } else {
                            dao.scheduleOutboxRetry(
                                item.msgId,
                                attempts,
                                OutboxBackoff.nextRetryAtMs(
                                    completedAt, attempts, ok, RESEND_DELAY_MS,
                                ),
                            )
                        }
                    }
                }
                // Transport backpressure/failure: stop this pass, retry
                // later. An aborted send (deleted/ACKed mid-flight) is
                // not a failure — move on to the next item.
                if (!ok && !aborted) return false
            } finally {
                inFlightSendIds.remove(item.msgId)
                abortedSendIds.remove(item.msgId)
            }
        }
        return true
    }

    private suspend fun sendItem(
        mgr: SessionManager,
        item: OutboxItem,
        peerId: String,
    ): Boolean {
        if (item.attachmentPath != null) {
            return sendAttachmentItem(mgr, item, peerId)
        }
        val id = try {
            UUID.fromString(item.msgId)
        } catch (e: IllegalArgumentException) {
            return false
        }
        // Single frame when it fits; chunked otherwise.
        val single = try {
            MessagingCodec.encodeText(id, item.senderSeq, item.timestamp, item.body.value, item.replyToMessageId?.let(UUID::fromString))
        } catch (e: IllegalArgumentException) {
            null
        }
        if (single != null) {
            return try {
                item.msgId !in abortedSendIds && isLiveSession(mgr, peerId) &&
                    mgr.sendMessagingFrame(MessageType.MSG, single)
            } finally {
                single.fill(0)
            }
        }
        val chunks = try {
            MessagingCodec.chunk(id, item.senderSeq, item.timestamp, item.body.value, item.replyToMessageId?.let(UUID::fromString))
        } catch (e: Exception) {
            Log.w(TAG, "chunk encode failed", e)
            return false
        }
        try {
            for (payload in chunks) {
                // A multi-chunk send spans real time: if the session dropped
                // (or was replaced by another peer's) mid-message, stop —
                // the remaining chunks must not land on the new session.
                if (!isLiveSession(mgr, peerId)) return false
                if (item.msgId in abortedSendIds) return false
                if (!mgr.sendMessagingFrame(MessageType.CHUNK, payload)) return false
            }
            return true
        } finally {
            chunks.forEach { it.fill(0) }
        }
    }

    /**
     * Streams an app-private file in bounded 3,980-byte pieces. The hash is
     * checked before announcing the transfer; the receiver independently
     * checks exact byte count and SHA-256 before inserting/ACKing it.
     * Queue headroom is maintained so a large transfer cannot monopolize
     * the bounded realtime/control outbound queue.
     */
    private suspend fun sendAttachmentItem(
        mgr: SessionManager,
        item: OutboxItem,
        peerId: String,
    ): Boolean {
        val expectedHash = item.attachmentSha256?.let(::decodeSha256Hex) ?: return false
        try {
            val file = attachmentStore.existingLocalFile(item.attachmentPath) ?: return false
            val expectedSize = item.attachmentSizeBytes ?: return false
            val displayName = item.attachmentName?.value ?: return false
            val mimeType = item.attachmentMimeType ?: "application/octet-stream"
            if (expectedSize !in 1L..Protocol.ATTACHMENT_MAX_BYTES ||
                file.length() != expectedSize || expectedHash.size != 32
            ) return false

            val actualHash = withContext(Dispatchers.IO) {
                val digest = MessageDigest.getInstance("SHA-256")
                FileInputStream(file).use { input ->
                    val buffer = ByteArray(16 * 1024)
                    try {
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count > 0) digest.update(buffer, 0, count)
                        }
                    } finally {
                        buffer.fill(0)
                    }
                }
                digest.digest()
            }
            try {
                if (!MessageDigest.isEqual(actualHash, expectedHash)) {
                    Log.w(TAG, "staged attachment changed; refusing to send")
                    return false
                }
            } finally {
                actualHash.fill(0)
            }

            val id = runCatching { UUID.fromString(item.msgId) }.getOrNull() ?: return false
            val total = ((expectedSize + Protocol.ATTACHMENT_CHUNK_DATA_BYTES - 1) /
                Protocol.ATTACHMENT_CHUNK_DATA_BYTES).toInt()
            val start = try {
                MessagingCodec.encodeAttachmentStart(
                    id, item.senderSeq, item.timestamp, expectedSize,
                    displayName, mimeType, expectedHash,
                )
            } catch (e: Exception) {
                Log.w(TAG, "attachment metadata encode failed", e)
                return false
            }
            val startAccepted = try {
                item.msgId !in abortedSendIds && isLiveSession(mgr, peerId) &&
                    mgr.sendMessagingFrame(MessageType.ATTACHMENT_START, start)
            } finally {
                start.fill(0)
            }
            if (!startAccepted) return false

            val sent = withContext(Dispatchers.IO) {
                FileInputStream(file).use { input ->
                    val buffer = ByteArray(Protocol.ATTACHMENT_CHUNK_DATA_BYTES)
                    try {
                        var index = 0
                        var remaining = expectedSize
                        while (remaining > 0L) {
                            if (!isLiveSession(mgr, peerId)) return@withContext false
                            if (item.msgId in abortedSendIds) return@withContext false
                            // Bounded stall wait: if the outbound queue
                            // never recovers headroom, abort and let
                            // backoff retry instead of hanging this
                            // drain (and, previously, every new message
                            // behind the send mutex) forever. The budget
                            // is per continuous wait, not per transfer,
                            // so a slow-but-progressing link is unaffected.
                            var stallWaitedMs = 0L
                            while (mgr.outboundQueueFreeSlots() < ATTACHMENT_QUEUE_HEADROOM &&
                                isLiveSession(mgr, peerId) &&
                                item.msgId !in abortedSendIds
                            ) {
                                if (stallWaitedMs >= ATTACHMENT_QUEUE_STALL_TIMEOUT_MS) {
                                    return@withContext false
                                }
                                delay(40)
                                stallWaitedMs += 40
                            }
                            if (!isLiveSession(mgr, peerId)) return@withContext false
                            if (item.msgId in abortedSendIds) return@withContext false
                            val wanted = minOf(buffer.size.toLong(), remaining).toInt()
                            var offset = 0
                            while (offset < wanted) {
                                val count = input.read(buffer, offset, wanted - offset)
                                if (count < 0) return@withContext false
                                if (count == 0) continue
                                offset += count
                            }
                            val chunkData = buffer.copyOf(wanted)
                            val payload = try {
                                MessagingCodec.encodeAttachmentChunk(id, index, chunkData)
                            } finally {
                                chunkData.fill(0)
                            }
                            val accepted = try {
                                mgr.sendMessagingFrame(MessageType.ATTACHMENT_CHUNK, payload)
                            } finally {
                                payload.fill(0)
                                buffer.fill(0, 0, wanted)
                            }
                            if (!accepted) return@withContext false
                            remaining -= wanted
                            index++
                        }
                        index == total && input.read() == -1
                    } finally {
                        buffer.fill(0)
                    }
                }
            }
            if (!sent || item.msgId in abortedSendIds || !isLiveSession(mgr, peerId)) return false
            val end = MessagingCodec.encodeAttachmentEnd(id, total, expectedSize)
            return try {
                isLiveSession(mgr, peerId) && mgr.sendMessagingFrame(MessageType.ATTACHMENT_END, end)
            } finally {
                end.fill(0)
            }
        } finally {
            expectedHash.fill(0)
        }
    }

    /**
     * SessionManager copies control payloads into its bounded outbound queue.
     * Clear this caller-owned plaintext copy immediately after that copy.
     */
    private fun sendEncodedFrame(
        mgr: SessionManager,
        type: Byte,
        encode: () -> ByteArray,
    ): Boolean {
        val payload = encode()
        return try {
            mgr.sendMessagingFrame(type, payload)
        } finally {
            payload.fill(0)
        }
    }

    private fun isLiveSession(mgr: SessionManager, peerId: String): Boolean =
        manager === mgr && _online.value && currentPeerId.value == peerId &&
            mgr.phase.value == SessionManager.Phase.IN_SESSION

    private fun decodeSha256Hex(value: String): ByteArray? {
        if (value.length != 64 || value.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
        return runCatching {
            ByteArray(32) { index ->
                value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull()
    }

    // --------------------------------------------------------------- receive

    /**
     * Inbound frames queue here and are processed strictly in wire order
     * by ONE consumer. Launching a coroutine per frame let the dispatcher
     * process them out of order: a PROFILE_PHOTO chunk could snapshot the
     * peer row before its PROFILE frame landed (stale expectedHash → the
     * new photo silently failed verification), chunks arriving before a
     * first-seen peer's PROFILE were dropped outright, and bursts could
     * insert out of order.
     *
     * Every entry is TAGGED with the peer whose session delivered it,
     * captured at enqueue time (round-7 I1): handlers must attribute by
     * this tag, never by the processing-time [currentPeerId]. Without
     * the tag, frames queued by session A were processed after a swap
     * under session B — A's text landed in B's chat, A's PROFILE
     * overwrote B's row, A's ACK ids were flushed to B. The consumer
     * additionally drops a frame whose tag no longer matches the live
     * peer, and detach() drains both channels, so a stale entry cannot
     * survive into the next session even if it was enqueued mid-teardown.
     *
     * Bounded (round-7 L5): an UNLIMITED queue let a fast peer grow
     * plaintext copies without limit while the DB-bound consumer fell
     * behind. The cap is a high-water safeguard, not flow control —
     * 1024 frames ≈ 2 MB worst case — and a full queue drops + logs
     * rather than ever blocking the session's reader thread.
     */
    private data class TaggedFrame(val type: Byte, val peerId: String, val plaintext: ByteArray)

    private val frameChannel = Channel<TaggedFrame>(FRAME_CHANNEL_CAPACITY)

    @Volatile
    private var frameProcessorStarted = false

    private fun startFrameProcessor() {
        if (frameProcessorStarted) return
        frameProcessorStarted = true
        scope.launch {
            for (frame in frameChannel) {
                // Session-swap guard: validate against the live SessionManager
                // so async phase-collector lag or a rapid peer swap cannot
                // drop initial frames or misattribute them to a prior peer.
                val mgr = manager
                if (mgr == null ||
                    mgr.phase.value != SessionManager.Phase.IN_SESSION ||
                    frame.peerId != resolvePeerId(mgr)
                ) {
                    frame.plaintext.fill(0)
                    continue
                }
                processFrame(frame.type, frame.peerId, frame.plaintext)
            }
        }
    }

    private fun onFrame(type: Byte, plaintext: ByteArray) {
        // Enqueue only — never blocks the session's reader thread. Resolve
        // the peer tag synchronously from the live SessionManager.
        val mgr = manager
        if (mgr == null || mgr.phase.value != SessionManager.Phase.IN_SESSION) {
            plaintext.fill(0)
            return
        }
        val peerId = resolvePeerId(mgr)
        if (currentPeerId.value != peerId) {
            currentPeerId.value = peerId
        }
        if (!frameChannel.trySend(TaggedFrame(type, peerId, plaintext)).isSuccess) {
            // Queue full (consumer hopelessly behind): drop + wipe rather
            // than block the reader thread (round-7 L5).
            Log.w(TAG, "frame queue full; dropping frame type=$type")
            plaintext.fill(0)
        }
    }

    private suspend fun processFrame(type: Byte, peerId: String, plaintext: ByteArray) {
        try {
            when (type) {
                MessageType.MSG -> onTextFrame(MessagingCodec.decodeText(plaintext), peerId)
                MessageType.CHUNK -> onChunkFrame(MessagingCodec.decodeChunk(plaintext), peerId)
                MessageType.MSG_ACK -> onAck(MessagingCodec.decodeId(plaintext), peerId)
                MessageType.MSG_READ -> onRead(MessagingCodec.decodeId(plaintext), peerId)
                MessageType.TYPING -> onTyping(MessagingCodec.decodeTyping(plaintext), peerId)
                MessageType.MSG_HELLO -> onHello(MessagingCodec.decodeHello(plaintext), peerId)
                MessageType.PROFILE -> onProfileFrame(MessagingCodec.decodeProfile(plaintext), peerId)
                MessageType.PROFILE_PHOTO -> onPhotoChunk(MessagingCodec.decodePhotoChunk(plaintext), peerId)
                MessageType.REACTION -> onReactionFrame(MessagingCodec.decodeReaction(plaintext), peerId)
                MessageType.ATTACHMENT_START -> onAttachmentStart(MessagingCodec.decodeAttachmentStart(plaintext), peerId)
                MessageType.ATTACHMENT_CHUNK -> onAttachmentChunk(MessagingCodec.decodeAttachmentChunk(plaintext), peerId)
                MessageType.ATTACHMENT_END -> onAttachmentEnd(MessagingCodec.decodeAttachmentEnd(plaintext), peerId)
                MessageType.FILE_TRANSFER_ENDPOINT ->
                    fileTransfers.onPeerEndpointFrame(plaintext, manager, peerId)
                else -> Unit
            }
        } catch (e: MsgCodecException) {
            Log.w(TAG, "dropping malformed messaging frame", e)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Never swallow cancellation: the consumer must actually stop
            // when its scope goes away.
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "messaging frame handling failed", e)
        } finally {
            plaintext.fill(0)
        }
    }

    private suspend fun onTextFrame(decoded: MessagingCodec.DecodedText, peerId: String) {
        val storedName = storedPeerName(peerId)
        val entity = MessageEntity(
            id = decoded.msgId.toString(),
            peerId = peerId,
            peerName = SecureText(storedName.ifEmpty { peerDisplayName(peerId) }),
            isFromMe = false,
            senderSeq = decoded.senderSeq,
            body = SecureText(decoded.text),
            timestamp = decoded.timestamp,
            replyToMessageId = decoded.replyToId?.toString(),
            state = MessageState.DELIVERED,
        )
        // Idempotent: duplicates are ACKed but not stored twice.
        dao.insertIncomingDedup(entity)
        if (!ackChannel.trySend(peerId to decoded.msgId.toString()).isSuccess) {
            // A lost ACK is harmless (the sender retries); never block
            // the frame consumer on a full queue (round-7 L5).
            Log.w(TAG, "ack queue full; dropping ack for ${decoded.msgId}")
        }
        if (activePeer.value == peerId) {
            maybeSendReadReceipt(decoded.msgId.toString(), peerId)
        }
    }

    // ---------------------------------------------------------- reassembly

    private data class Reassembly(
        val total: Int,
        val parts: Array<ByteArray?>,
        val senderSeq: Long,
        val timestamp: Long,
        val replyToId: UUID?,
        var deadline: Long,
    )

    private val reassembly = ConcurrentHashMap<String, Reassembly>()

    private fun wipeReassembly(state: Reassembly) {
        state.parts.forEach { it?.fill(0) }
    }

    private fun clearTextReassembly() {
        reassembly.entries.toList().forEach { (key, state) ->
            if (reassembly.remove(key, state)) wipeReassembly(state)
        }
    }

    private suspend fun onChunkFrame(chunk: MessagingCodec.DecodedChunk, peerId: String) {
        val key = chunk.msgId.toString()
        val now = System.currentTimeMillis()
        // Expired chunks contain message plaintext; remove and wipe their
        // buffers rather than merely dropping map references.
        reassembly.entries.toList().forEach { (staleKey, stale) ->
            if (stale.deadline < now && reassembly.remove(staleKey, stale)) {
                wipeReassembly(stale)
            }
        }
        // Bound the number of DISTINCT in-flight messages, not just the
        // chunks per message. Wipe the entry evicted to enforce the cap.
        if (!reassembly.containsKey(key) && reassembly.size >= MAX_REASSEMBLY_ENTRIES) {
            reassembly.entries.minByOrNull { it.value.deadline }?.let { oldest ->
                if (reassembly.remove(oldest.key, oldest.value)) wipeReassembly(oldest.value)
            }
        }
        val state = reassembly.getOrPut(key) {
            Reassembly(
                total = chunk.total,
                parts = arrayOfNulls(chunk.total),
                senderSeq = chunk.senderSeq,
                timestamp = chunk.timestamp,
                replyToId = chunk.replyToId,
                deadline = now + Protocol.MSG_REASSEMBLY_TIMEOUT_MS,
            )
        }
        // Every chunk of one message must agree with the first chunk's header.
        if (state.total != chunk.total ||
            state.senderSeq != chunk.senderSeq ||
            state.timestamp != chunk.timestamp ||
            state.replyToId != chunk.replyToId
        ) {
            if (reassembly.remove(key, state)) wipeReassembly(state)
            chunk.bytes.fill(0)
            return
        }
        // A replayed index replaces the previous copy; wipe the superseded bytes.
        state.parts[chunk.index]?.fill(0)
        state.parts[chunk.index] = chunk.bytes
        state.deadline = now + Protocol.MSG_REASSEMBLY_TIMEOUT_MS
        if (state.parts.all { it != null } && reassembly.remove(key, state)) {
            var size = 0
            for (part in state.parts) size += part!!.size
            if (size > Protocol.MSG_MAX_BYTES) {
                wipeReassembly(state)
                return
            }
            val bytes = ByteArray(size)
            var offset = 0
            for (part in state.parts) {
                part!!.copyInto(bytes, offset)
                offset += part.size
            }
            wipeReassembly(state)
            try {
                val text = MessagingCodec.decodeMessageText(bytes)
                onTextFrame(
                    MessagingCodec.DecodedText(
                        chunk.msgId, state.senderSeq, state.timestamp, text, state.replyToId,
                    ),
                    peerId,
                )
            } finally {
                bytes.fill(0)
            }
        }
    }

    // ------------------------------------------------------ acks and receipts

    /**
     * Coalesces ACK timing: collects for ~200ms then flushes, one frame
     * per id. Entries carry the peer whose session delivered the message
     * (round-7 I1): at flush time an entry is sent only if that peer is
     * STILL the connected one — otherwise the id (a UUIDv7, embedding a
     * timestamp) would leak to a different peer, who never sent the
     * message. Bounded like the frame queue (round-7 L5).
     */
    private val ackChannel = Channel<Pair<String, String>>(ACK_CHANNEL_CAPACITY)

    @Volatile
    private var ackBatcherStarted = false

    private fun startAckBatcher() {
        if (ackBatcherStarted) return
        ackBatcherStarted = true
        scope.launch {
            while (true) {
                val first = ackChannel.receive()
                val batch = mutableListOf(first)
                delay(ACK_BATCH_MS)
                while (true) {
                    batch.add(ackChannel.tryReceive().getOrNull() ?: break)
                }
                // A lost ACK is harmless: the sender retries until it gets one.
                val mgr = manager ?: continue
                for ((peerTag, id) in batch) {
                    if (peerTag != currentPeerId.value) continue
                    runCatching {
                        sendEncodedFrame(mgr, MessageType.MSG_ACK) {
                            MessagingCodec.encodeId(UUID.fromString(id))
                        }
                    }.onFailure { Log.w(TAG, "ack send failed", it) }
                }
            }
        }
    }

    private suspend fun onAck(msgId: UUID, peerId: String) {
        val id = msgId.toString()
        // Scoped to the peer whose session delivered this ACK: it may
        // only move messages that belong to that peer's conversation.
        // (The DAO already guards direction/state; this stops a peer
        // from acking ids of a conversation it is not part of.)
        val msg = dao.getMessageMeta(id) ?: return
        if (msg.peerId != peerId) return
        // The peer already has this message: if a (re)send is streaming
        // right now — e.g. it ACKed a duplicate attachment at START —
        // stop it instead of re-transferring the remainder.
        if (id in inFlightSendIds) abortedSendIds.add(id)
        // Advance forward only: never downgrade a READ back to DELIVERED.
        dao.ackDelivered(id)
    }

    private suspend fun onRead(msgId: UUID, peerId: String) {
        val id = msgId.toString()
        // Same scoping as onAck: read receipts apply only to the sender's
        // own conversation with the peer that sent the receipt.
        val msg = dao.getMessageMeta(id) ?: return
        if (msg.peerId != peerId) return
        // Guarded: a remote peer may only advance our own outgoing messages
        // forward to READ — never incoming, FAILED, or unknown ids.
        dao.markReadByPeer(id)
    }

    /**
     * Marks this peer's incoming messages read and, if the user allows read
     * receipts, tells the peer about each. Called only while the chat thread
     * is visibly open — never from the background or notifications.
     */
    suspend fun markReadVisible(peerId: String) {
        val ids = dao.unreadIncomingIds(peerId)
        if (ids.isNotEmpty()) {
            // Local read state is UNCONDITIONAL: the user has seen these
            // messages. The receipts setting governs only telling the peer —
            // conflating the two left this peer's unread badges stuck
            // forever whenever receipts were off.
            //
            // Mark exactly the snapshot (round-7 L4): a message inserted
            // between the snapshot and this call must not be marked read
            // locally when no receipt will be sent for it until the next
            // visible trigger.
            dao.markReadByIds(ids)
        }
        if (ids.isEmpty()) return
        if (!settings.readReceiptsFlow.first()) return
        // Receipts go only over the session WITH THIS PEER. Sending another
        // conversation's message ids to whoever is connected leaks them
        // (UUIDv7s embed timestamps) and the intended peer never receives
        // its receipts.
        if (currentPeerId.value != peerId) return
        val mgr = manager ?: return
        if (!isLiveSession(mgr, peerId)) return
        for (id in ids) {
            if (!isLiveSession(mgr, peerId)) return
            runCatching {
                sendEncodedFrame(mgr, MessageType.MSG_READ) {
                    MessagingCodec.encodeId(UUID.fromString(id))
                }
            }.onFailure { Log.w(TAG, "read receipt send failed", it) }
        }
    }

    private suspend fun maybeSendReadReceipt(msgId: String, peerId: String) {
        // The chat is visibly open on this message: it is read locally no
        // matter the receipts setting; only the wire receipt is gated.
        dao.setState(msgId, MessageState.READ)
        if (!settings.readReceiptsFlow.first()) return
        // Re-check the peer AFTER the DataStore suspension (round-7 M6,
        // the same guard markReadVisible has): the session may have
        // switched to another peer while suspended, and sending this
        // receipt then would leak this conversation's message id — a
        // UUIDv7 — to the wrong peer.
        if (currentPeerId.value != peerId) return
        val mgr = manager ?: return
        if (!isLiveSession(mgr, peerId)) return
        runCatching {
            sendEncodedFrame(mgr, MessageType.MSG_READ) {
                MessagingCodec.encodeId(UUID.fromString(msgId))
            }
        }.onFailure { Log.w(TAG, "read receipt send failed", it) }
    }

    // ---------------------------------------------------------------- typing

    private var lastTypingSentAt = 0L
    private val typingMutex = Mutex()

    /**
     * Called by the chat UI as the user types. Rate-limited to one frame per
     * 3 s; only sent while a chat is open (foreground) and the session is up.
     */
    fun setTyping(typing: Boolean) {
        // Capture activePeer/manager synchronously before an immediate
        // clearActivePeer() call on Main (e.g. ChatScreen onDispose) clears it.
        val active = activePeer.value
        val mgr = manager
        if (active == null || active != currentPeerId.value || !_online.value || mgr == null) {
            return
        }
        scope.launch {
            if (typing) {
                val send = typingMutex.withLock {
                    val now = System.currentTimeMillis()
                    if (now - lastTypingSentAt < TYPING_MIN_INTERVAL_MS) {
                        false
                    } else {
                        lastTypingSentAt = now
                        true
                    }
                }
                if (!send) return@launch
            }
            // This coroutine may resume after a session swap. The active
            // chat may have been disposed too; its stop frame is valid only
            // while the same peer's authenticated session is still live.
            if (!isLiveSession(mgr, active)) return@launch
            if (typing && activePeer.value != active) return@launch
            runCatching {
                sendEncodedFrame(mgr, MessageType.TYPING) {
                    MessagingCodec.encodeTyping(typing)
                }
            }.onFailure { Log.w(TAG, "typing send failed", it) }
        }
    }

    private fun onTyping(typing: Boolean, peerId: String) {
        // Only surface for the open chat, and only when it is the chat of
        // the peer whose session delivered the frame (the enqueue-time
        // tag, round-7 I1) — never leak a live peer's typing into another
        // conversation's thread. Not persisted.
        if (activePeer.value == null || activePeer.value != peerId) return
        typingTimeoutJob?.cancel()
        if (typing) {
            _peerTyping.value = true
            typingTimeoutJob = scope.launch {
                delay(TYPING_TTL_MS)
                _peerTyping.value = false
            }
        } else {
            _peerTyping.value = false
        }
    }

    /** Which chat the UI currently shows; drives typing + read routing. */
    fun setActivePeer(peerId: String?) {
        activePeer.value = peerId
        if (peerId == null) {
            _peerTyping.value = false
            typingTimeoutJob?.cancel()
        }
    }

    // ----------------------------------------------------------------- hello

    private fun sendHello() {
        scope.launch {
            val mgr = manager ?: return@launch
            val peerId = currentPeerId.value
            if (peerId.isEmpty() || !isLiveSession(mgr, peerId)) return@launch
            // Advertise a contiguous WATERMARK, not the max seq: a gap
            // below the max (a receive lost in a crash/race window) must
            // not make the sender drop a message we never actually got.
            val lastSeen = dao.receivedWatermark(peerId)
            // DAO access suspends. Never send peer A's cursor over a session
            // that has since been reused for peer B.
            if (!isLiveSession(mgr, peerId)) return@launch
            runCatching {
                sendEncodedFrame(mgr, MessageType.MSG_HELLO) {
                    MessagingCodec.encodeHello(lastSeen)
                }
            }.onFailure { Log.w(TAG, "hello send failed", it) }
        }
    }

    private suspend fun onHello(lastSeenSeq: Long, peerId: String) {
        // A peer may only acknowledge sequence numbers that this device
        // actually allocated for that peer. Accepting an arbitrary large
        // watermark would make drainOutbox() silently discard queued messages.
        val localLastSeq = dao.lastOwnSeq(peerId) ?: (dao.maxOwnSeq(peerId) ?: 0L)
        if (lastSeenSeq > localLastSeq) {
            Log.w(TAG, "ignoring HELLO watermark $lastSeenSeq above local sequence $localLastSeq")
            return
        }

        // The cursor describes the SENDING peer's view of our outbox —
        // store it under the peer whose session delivered the HELLO.
        val prev = helloLastSeenSeq[peerId] ?: 0L
        if (lastSeenSeq > prev) helloLastSeenSeq[peerId] = lastSeenSeq
        scope.launch { drainOutbox() }
    }

    // --------------------------------------------------------------- profile

    /**
     * Sends our PROFILE (name + photo hash) on session setup, then the
     * photo chunks if a photo is set (v1 rule: every session up, <= 12
     * frames — cheap on both transports). All on the sealed control
     * channel; never plaintext.
     */
    private fun sendProfile() {
        scope.launch {
            val mgr = manager ?: return@launch
            val peerId = currentPeerId.value
            if (peerId.isEmpty() || !isLiveSession(mgr, peerId)) return@launch
            val name = settings.profileNameFlow.first()
            if (!isLiveSession(mgr, peerId)) return@launch
            // Locked read (round-7 L7): a concurrent photo re-import
            // must not let us hash + send a half-written JPEG whose
            // torn bytes still verify against their own hash.
            val photoBytes = photoStore.readOwnPhotoBytes()
            try {
                if (!isLiveSession(mgr, peerId)) return@launch
                val hash = if (photoBytes != null) photoStore.sha256(photoBytes)
                else ByteArray(Protocol.PROFILE_HASH_BYTES)
                try {
                    val payload = runCatching {
                        MessagingCodec.encodeProfile(name, hash)
                    }.getOrElse {
                        Log.w(TAG, "profile encode failed", it)
                        return@launch
                    }
                    try {
                        if (!isLiveSession(mgr, peerId) ||
                            !mgr.sendMessagingFrame(MessageType.PROFILE, payload)
                        ) {
                            Log.w(TAG, "profile send failed or session changed")
                            return@launch
                        }
                    } finally {
                        payload.fill(0)
                    }
                } finally {
                    hash.fill(0)
                }
                if (photoBytes != null && isLiveSession(mgr, peerId)) {
                    sendOwnPhoto(mgr, peerId, photoBytes)
                }
            } finally {
                photoBytes?.fill(0)
            }
        }
    }

    private fun sendOwnPhoto(mgr: SessionManager, peerId: String, photoBytes: ByteArray) {
        if (photoBytes.size > Protocol.PROFILE_PHOTO_MAX_BYTES || !isLiveSession(mgr, peerId)) {
            Log.w(TAG, "own photo over cap or session changed; not sent")
            return
        }
        val chunks = runCatching {
            MessagingCodec.chunkPhoto(Uuid7.generate(), photoBytes)
        }.getOrElse {
            Log.w(TAG, "photo chunk failed", it)
            return
        }
        for (payload in chunks) {
            try {
                if (!isLiveSession(mgr, peerId) ||
                    !mgr.sendMessagingFrame(MessageType.PROFILE_PHOTO, payload)
                ) {
                    Log.w(TAG, "profile chunk send failed or session changed; stopping")
                    return
                }
            } finally {
                payload.fill(0)
            }
        }
    }

    /**
     * PROFILE receipt: TOFU — first-seen peer is saved; the latest received
     * name always wins. Photo bytes arrive separately and are only stored
     * after hash verification (see [onPhotoChunk]).
     */
    private suspend fun onProfileFrame(profile: MessagingCodec.DecodedProfile, peerId: String) {
        try {
            val now = System.currentTimeMillis()
            val existing = dao.getPeerRaw(peerId)
            val hashChanged = existing == null ||
                !existing.photoHash.contentEquals(profile.photoHash)
            val hasPhoto = profile.hasPhoto
            val photoPath = if (hashChanged) null else existing?.photoPath
            if (profile.name.isNotEmpty() || existing == null) {
                dao.upsertPeer(
                    PeerEntity(
                        fingerprint = peerId,
                        displayName = SecureText(profile.name),
                        photoHash = profile.photoHash,
                        photoPath = photoPath,
                        lastSeen = now,
                    ),
                )
            } else {
                // Empty name (e.g. peer-side decrypt failure sending "")
                // must not wipe the stored display name. Update photo
                // state only, preserving the name ciphertext verbatim —
                // this also works when the stored name is corrupt.
                dao.updatePeerPhotoState(peerId, profile.photoHash, photoPath, now)
            }
            if (hashChanged && !hasPhoto) {
                // Commit the new hash/path state before deleting the stale file.
                photoStore.removePeerPhoto(peerId)
            }
            // No updatePeerName rewrite of the peer's whole history:
            // the conversation list joins the current profile name
            // (observeLatestPerPeerRaw), and new messages capture the
            // stored name at insert time.
            refreshPeerProfile()
        } finally {
            // The profile digest is copied into SQLite by upsertPeer. Do not
            // retain the extra decoded copy from the authenticated frame.
            profile.photoHash.fill(0)
        }
    }

    private data class PhotoReassembly(
        val total: Int,
        val parts: Array<ByteArray?>,
        val expectedHash: ByteArray,
        var deadline: Long,
    )

    private val photoReassembly = ConcurrentHashMap<String, PhotoReassembly>()

    private fun wipePhotoReassembly(state: PhotoReassembly) {
        state.parts.forEach { it?.fill(0) }
        state.expectedHash.fill(0)
    }

    private fun clearPhotoReassembly() {
        photoReassembly.entries.toList().forEach { (key, state) ->
            if (photoReassembly.remove(key, state)) wipePhotoReassembly(state)
        }
    }

    /**
     * PROFILE_PHOTO chunk receipt. Reassembles with a 10-minute deadline;
     * on completion verifies SHA-256 against the hash from the peer's
     * PROFILE frame before saving to app-private storage.
     */
    private suspend fun onPhotoChunk(chunk: MessagingCodec.DecodedPhotoChunk, peerId: String) {
        val peer = dao.getPeerRaw(peerId)
        if (peer == null) {
            chunk.bytes.fill(0)
            return
        }
        val key = "${peerId}:${chunk.photoId}"
        val now = System.currentTimeMillis()
        photoReassembly.entries.toList().forEach { (staleKey, stale) ->
            if (stale.deadline < now && photoReassembly.remove(staleKey, stale)) {
                wipePhotoReassembly(stale)
            }
        }
        // Entry-count bound; evicted image bytes and hashes are wiped.
        if (!photoReassembly.containsKey(key) && photoReassembly.size >= MAX_PHOTO_REASSEMBLY_ENTRIES) {
            photoReassembly.entries.minByOrNull { it.value.deadline }?.let { oldest ->
                if (photoReassembly.remove(oldest.key, oldest.value)) wipePhotoReassembly(oldest.value)
            }
        }
        val state = photoReassembly.getOrPut(key) {
            PhotoReassembly(
                total = chunk.total,
                parts = arrayOfNulls(chunk.total),
                expectedHash = peer.photoHash.copyOf(),
                deadline = now + Protocol.MSG_REASSEMBLY_TIMEOUT_MS,
            )
        }
        if (state.total != chunk.total) {
            if (photoReassembly.remove(key, state)) wipePhotoReassembly(state)
            chunk.bytes.fill(0)
            return
        }
        state.parts[chunk.index]?.fill(0)
        state.parts[chunk.index] = chunk.bytes
        state.deadline = now + Protocol.MSG_REASSEMBLY_TIMEOUT_MS
        if (state.parts.all { it != null } && photoReassembly.remove(key, state)) {
            var size = 0
            for (part in state.parts) size += part!!.size
            if (size > Protocol.PROFILE_PHOTO_MAX_BYTES) {
                wipePhotoReassembly(state)
                return
            }
            val bytes = ByteArray(size)
            var offset = 0
            for (part in state.parts) {
                part!!.copyInto(bytes, offset)
                offset += part.size
            }
            val expectedHash = state.expectedHash.copyOf()
            wipePhotoReassembly(state)
            try {
                val file = photoStore.savePeerPhoto(peerId, bytes, expectedHash)
                if (file != null) {
                    // Conditional DB link prevents a changed PROFILE hash from
                    // attaching an obsolete transfer to the peer's profile.
                    val linked = dao.updatePeerPhoto(
                        peerId,
                        file.absolutePath,
                        now,
                        expectedHash,
                    )
                    if (linked > 0) {
                        refreshPeerProfile()
                    } else {
                        photoStore.deleteIfHashMatches(file, expectedHash)
                    }
                }
            } finally {
                bytes.fill(0)
                expectedHash.fill(0)
            }
        }
    }

    // ------------------------------------------------------ chat attachments

    private data class IncomingAttachment(
        val metadata: MessagingCodec.DecodedAttachmentStart,
        val tempFile: File,
        val output: BufferedOutputStream,
        var nextIndex: Int = 0,
        var receivedBytes: Long = 0L,
        var deadline: Long = System.currentTimeMillis() + Protocol.MSG_REASSEMBLY_TIMEOUT_MS,
    )

    private val incomingAttachments = ConcurrentHashMap<String, IncomingAttachment>()

    private fun attachmentKey(peerId: String, id: UUID) = "$peerId:$id"

    private fun stateHashHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private suspend fun onAttachmentStart(
        metadata: MessagingCodec.DecodedAttachmentStart,
        peerId: String,
    ) {
        var retainedByTransfer = false
        try {
            val id = metadata.msgId.toString()
            val existing = dao.getMessageMeta(id)
            if (existing == null && dao.inboxContains(id)) {
                // Fully received before, then deleted locally. Record
                // the tombstone (heals pre-v6 watermark gaps; a no-op
                // when already recorded) so future HELLOs cover this
                // seq, and ACK at START (the sender's drain aborts the
                // stream on ACK) instead of re-transferring the whole
                // file only for dedup to discard it at END. Chunks
                // already in flight have no transfer state here and
                // are dropped.
                dao.healReceivedTombstone(id, peerId, metadata.senderSeq)
                if (!ackChannel.trySend(peerId to id).isSuccess) {
                    Log.w(TAG, "deleted-attachment duplicate ACK queue full")
                }
                return
            }
            if (existing != null) {
                val expectedHash = stateHashHex(metadata.sha256)
                val sameAttachment = existing.peerId == peerId &&
                    existing.attachmentPath != null &&
                    existing.attachmentSizeBytes == metadata.fileSize &&
                    existing.attachmentSha256 == expectedHash &&
                    existing.attachmentNameCipher?.let { decryptCache.decryptOrNull(it) } == metadata.displayName &&
                    existing.attachmentMimeType == metadata.mimeType
                if (sameAttachment && !ackChannel.trySend(peerId to id).isSuccess) {
                    Log.w(TAG, "attachment duplicate ACK queue full")
                } else if (!sameAttachment) {
                    Log.w(TAG, "attachment UUID collision or metadata mismatch; no ACK")
                }
                return
            }

            pruneAttachmentTransfers()
            val key = attachmentKey(peerId, metadata.msgId)
            incomingAttachments.remove(key)?.let(::discardIncomingAttachment)
            if (incomingAttachments.size >= MAX_INCOMING_ATTACHMENTS) {
                Log.w(TAG, "too many concurrent incoming attachments; rejecting $id")
                return
            }
            val temp = try {
                attachmentStore.createIncomingTemp(metadata.msgId)
            } catch (e: Exception) {
                Log.w(TAG, "could not create incoming attachment file", e)
                return
            }
            val writer = try {
                withContext(Dispatchers.IO) { FileOutputStream(temp, false).buffered() }
            } catch (cancelled: CancellationException) {
                attachmentStore.discardPartial(temp)
                throw cancelled
            } catch (e: Exception) {
                attachmentStore.discardPartial(temp)
                Log.w(TAG, "could not open incoming attachment file", e)
                return
            }
            incomingAttachments[key] = IncomingAttachment(metadata, temp, writer)
            retainedByTransfer = true
        } finally {
            if (!retainedByTransfer) metadata.sha256.fill(0)
        }
    }

    private suspend fun onAttachmentChunk(
        chunk: MessagingCodec.DecodedAttachmentChunk,
        peerId: String,
    ) {
        val key = attachmentKey(peerId, chunk.fileId)
        val state = incomingAttachments[key] ?: run {
            chunk.bytes.fill(0)
            return
        }
        val remainingBefore = state.metadata.fileSize -
            state.nextIndex.toLong() * Protocol.ATTACHMENT_CHUNK_DATA_BYTES
        val expectedBytes = minOf(
            Protocol.ATTACHMENT_CHUNK_DATA_BYTES.toLong(),
            remainingBefore,
        ).toInt()
        if (chunk.index != state.nextIndex ||
            chunk.bytes.size != expectedBytes ||
            expectedBytes <= 0 ||
            state.receivedBytes + chunk.bytes.size > state.metadata.fileSize
        ) {
            incomingAttachments.remove(key)
            discardIncomingAttachment(state)
            chunk.bytes.fill(0)
            return
        }
        try {
            withContext(Dispatchers.IO) { state.output.write(chunk.bytes) }
        } catch (cancelled: CancellationException) {
            incomingAttachments.remove(key)
            discardIncomingAttachment(state)
            throw cancelled
        } catch (e: Exception) {
            incomingAttachments.remove(key)
            discardIncomingAttachment(state)
            Log.w(TAG, "incoming attachment write failed", e)
            return
        } finally {
            chunk.bytes.fill(0)
        }
        state.nextIndex++
        state.receivedBytes += chunk.bytes.size
        state.deadline = System.currentTimeMillis() + Protocol.MSG_REASSEMBLY_TIMEOUT_MS
    }

    private suspend fun onAttachmentEnd(
        end: MessagingCodec.DecodedAttachmentEnd,
        peerId: String,
    ) {
        val key = attachmentKey(peerId, end.fileId)
        val state = incomingAttachments.remove(key) ?: return
        try {
            withContext(Dispatchers.IO) { runCatching { state.output.close() } }
            if (state.nextIndex != state.metadata.totalChunks ||
                end.totalChunks != state.metadata.totalChunks ||
                end.fileSize != state.metadata.fileSize ||
                state.receivedBytes != state.metadata.fileSize
            ) {
                attachmentStore.discardPartial(state.tempFile)
                return
            }

            val file = try {
                attachmentStore.commitReceived(
                    end.fileId, state.tempFile, state.metadata.fileSize, state.metadata.sha256,
                )
            } catch (cancelled: CancellationException) {
                attachmentStore.discardPartial(state.tempFile)
                throw cancelled
            } catch (e: Exception) {
                attachmentStore.discardPartial(state.tempFile)
                Log.w(TAG, "could not verify completed attachment", e)
                return
            } ?: return
            var messageStored = false
            try {
                val storedName = storedPeerName(peerId)
                val incoming = MessageEntity(
                    id = end.fileId.toString(),
                    peerId = peerId,
                    peerName = SecureText(storedName.ifEmpty { peerDisplayName(peerId) }),
                    isFromMe = false,
                    senderSeq = state.metadata.senderSeq,
                    body = SecureText(""),
                    timestamp = state.metadata.timestamp,
                    attachmentPath = file.absolutePath,
                    attachmentName = SecureText(state.metadata.displayName),
                    attachmentMimeType = state.metadata.mimeType,
                    attachmentSizeBytes = state.metadata.fileSize,
                    attachmentSha256 = state.metadata.sha256.joinToString("") { "%02x".format(it) },
                    state = MessageState.DELIVERED,
                )
                val inserted = dao.insertIncomingDedup(incoming)
                if (inserted) {
                    messageStored = true
                } else {
                    attachmentStore.deleteLocalFile(file.absolutePath)
                }
                if (!ackChannel.trySend(peerId to end.fileId.toString()).isSuccess) {
                    Log.w(TAG, "attachment ACK queue full; sender will retry")
                }
                if (activePeer.value == peerId) {
                    maybeSendReadReceipt(end.fileId.toString(), peerId)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.w(TAG, "could not persist received attachment", e)
                return
            } finally {
                if (!messageStored) attachmentStore.deleteLocalFile(file.absolutePath)
            }
        } finally {
            state.metadata.sha256.fill(0)
        }
    }

    private fun discardIncomingAttachment(state: IncomingAttachment) {
        runCatching { state.output.close() }
        attachmentStore.discardPartial(state.tempFile)
        state.metadata.sha256.fill(0)
    }

    private fun pruneAttachmentTransfers() {
        val now = System.currentTimeMillis()
        incomingAttachments.entries
            .filter { it.value.deadline < now }
            .forEach { entry ->
                if (incomingAttachments.remove(entry.key, entry.value)) {
                    discardIncomingAttachment(entry.value)
                }
            }
    }

    private fun clearAttachmentTransfers() {
        incomingAttachments.entries.toList().forEach { (key, state) ->
            if (incomingAttachments.remove(key, state)) discardIncomingAttachment(state)
        }
    }

    // --------------------------------------------------------- peer profile

    /** UI-facing peer profile: stored name + photo + online state. */
    data class PeerProfile(
        val fingerprint: String,
        val displayName: String,
        val photoPath: String?,
        val online: Boolean,
        val lastSeen: Long,
    )

    private val peerProfileTick = MutableStateFlow(0L)

    private fun refreshPeerProfile() {
        peerProfileTick.value = System.currentTimeMillis()
    }

    /**
     * Observes the stored profile for [fingerprint], enriched with live
     * online state. Emits null when the peer was never seen.
     */
    fun observePeerProfile(fingerprint: String): Flow<PeerProfile?> =
        combine(
            dao.observePeerRaw(fingerprint),
            _online,
            currentPeerId,
            peerProfileTick,
        ) { entity, online, liveId, _ ->
            entity?.let {
                PeerProfile(
                    fingerprint = it.fingerprint,
                    // Corrupt stored name degrades to empty (UI falls
                    // back to the conversation name / short id).
                    displayName = decryptCache.decryptOrNull(it.displayNameCipher).orEmpty(),
                    photoPath = it.photoPath,
                    online = online && liveId == it.fingerprint,
                    lastSeen = it.lastSeen,
                )
            }
        }

    /** Live peer's profile (for the walkie-talkie header). */
    val livePeerProfile: Flow<PeerProfile?> =
        currentPeerId.flatMapLatest { id ->
            if (id.isEmpty()) flowOf(null)
            else observePeerProfile(id)
        }

    // ---------------------------------------------------------------- helpers

    private fun resolvePeerId(mgr: SessionManager): String =
        mgr.peerIdentityFingerprint.value?.takeIf { it.isNotEmpty() }
            ?: mgr.peerName.value.takeIf { it.isNotEmpty() }
            ?: "peer"

    private fun refreshPeerId() {
        val mgr = manager ?: return
        currentPeerId.value = resolvePeerId(mgr)
    }

    /** Stored profile name for [peerId], or "" if none/corrupt. Never throws. */
    private suspend fun storedPeerName(peerId: String): String =
        dao.getPeerRaw(peerId)
            ?.let { decryptCache.decryptOrNull(it.displayNameCipher) }
            .orEmpty()

    private fun peerDisplayName(peerId: String): String {
        val mgr = manager
        val live = mgr?.peerName?.value
        return if (mgr != null && currentPeerId.value == peerId && !live.isNullOrEmpty()) live
        else shortId(peerId)
    }

    companion object {
        private const val TAG = "MessagingEngine"

        /** Default conversation window; see observeMessages. */
        const val DEFAULT_MESSAGE_WINDOW = 1_000

        /** Shown in place of a message whose stored content cannot be decrypted. */
        const val CORRUPT_PLACEHOLDER = "⚠️ پیام قابل خواندن نیست / Message unavailable"
        private const val DRAIN_BATCH = 20
        private const val MAX_ATTEMPTS = 12
        /** Reserve headroom for up to 16 chunks plus live control/ACK frames. */
        private const val MIN_OUTBOX_QUEUE_HEADROOM = 20
        /** Pacing for re-sending an unacked message (at-least-once). */
        private const val RESEND_DELAY_MS = 15_000L
        private const val RETRY_SWEEP_MS = 30_000L
        private const val ACK_BATCH_MS = 200L
        private const val TYPING_MIN_INTERVAL_MS = 3_000L
        private const val TYPING_TTL_MS = 8_000L
        // Generous allowance for a peer clock set ahead of ours; anything
        // beyond this is treated as "now" for reaction ordering.
        private const val REACTION_CLOCK_SKEW_MS = 24L * 60 * 60 * 1000
        /** High-water caps for the inbound queues (round-7 L5). */
        private const val FRAME_CHANNEL_CAPACITY = 1024
        private const val ACK_CHANNEL_CAPACITY = 1024
        /** Max distinct in-flight reassemblies (round-7 M5). */
        private const val MAX_REASSEMBLY_ENTRIES = 64
        private const val MAX_PHOTO_REASSEMBLY_ENTRIES = 16
        private const val MAX_INCOMING_ATTACHMENTS = 2
        private const val ATTACHMENT_QUEUE_HEADROOM = 8
        /** Max continuous wait for outbound-queue headroom mid-attachment. */
        private const val ATTACHMENT_QUEUE_STALL_TIMEOUT_MS = 30_000L

        /** Short, stable display fallback for identity-based peer ids. */
        fun shortId(peerId: String): String =
            if (peerId.length <= 12) peerId else peerId.take(12) + "…"

        /**
         * Highest contiguous watermark of a peer's received seqs: the
         * largest N such that every seq from 1 up to N is present. The
         * anchor is 1, unconditionally: per-peer seq spaces always start
         * at 1 (allocation is maxOwnSeq + 1), so a history whose first
         * surviving seq is above 1 has a genuine GAP at the bottom, not
         * pruned history. It arises when later seqs overtake an earlier
         * one (a transient send failure parks seq 1 in backoff while
         * seqs 2,3 send on a later drain). Anchoring at the first
         * surviving seq — the old behavior — advertised those as
         * contiguous, and the sender then ack-dropped the still-queued
         * seq 1: silent, permanent message loss (round-7 I2). HELLO
         * advertises this watermark (never the bare max), so a gap
         * cannot make the sender skip a message never actually received.
         * Pure — unit tested.
         */
        fun contiguousWatermark(seqsAscending: List<Long>): Long {
            var expected = 1L
            var watermark = 0L
            for (seq in seqsAscending) {
                when {
                    seq == expected -> {
                        watermark = seq
                        expected++
                    }
                    seq > expected -> break
                    // seq < expected: duplicate — dedup makes this
                    // unreachable in practice; skip defensively.
                }
            }
            return watermark
        }

        /**
         * Deterministic backoff base: 1s, 2s, 4s … capped at 60s.
         * Callers add jitter. Pure — unit tested.
         */
        fun baseBackoffMs(attempts: Int): Long {
            require(attempts >= 1)
            var d = 1000L
            repeat(min(attempts - 1, 6)) { d *= 2 }
            return min(d, 60_000L)
        }
    }
}

/** Backoff policy with jitter; pure base is [MessagingEngine.baseBackoffMs]. */
object OutboxBackoff {
    fun delayMs(attempts: Int, random: Random = Random.Default): Long =
        MessagingEngine.baseBackoffMs(attempts) + random.nextLong(0, 1000)

    /**
     * When a just-finished send becomes eligible again, measured from
     * [completedAtMs] (send completion/failure), never from drain start:
     * a send that itself outlasted the delay must not be instantly due
     * for a full resend. Successful-but-unacked sends pace at
     * [resendDelayMs]; failures back off exponentially. Pure — unit tested.
     */
    fun nextRetryAtMs(
        completedAtMs: Long,
        attempts: Int,
        sent: Boolean,
        resendDelayMs: Long,
        random: Random = Random.Default,
    ): Long = completedAtMs + if (sent) resendDelayMs else delayMs(attempts, random)
}
