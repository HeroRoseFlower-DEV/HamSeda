package com.hamseda.walkie.ui.screens

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.core.content.FileProvider
import com.hamseda.walkie.BuildConfig
import com.hamseda.walkie.R
import com.hamseda.walkie.data.msg.MessageState
import com.hamseda.walkie.messaging.MessagingEngine
import com.hamseda.walkie.ui.components.ChatWallpaper
import com.hamseda.walkie.ui.components.ContentKeyHealthGate
import com.hamseda.walkie.ui.components.PeerAvatar
import com.hamseda.walkie.ui.SingleFlightGate
import com.hamseda.walkie.ui.shouldLoadOlderMessages
import com.hamseda.walkie.ui.components.TelegramBubble
import com.hamseda.walkie.ui.theme.TelegramColors
import com.hamseda.walkie.ui.vm.ChatViewModel
import com.hamseda.walkie.ui.vm.ChatVmFactory
import com.hamseda.walkie.ui.vm.VmDeps
import com.hamseda.walkie.util.toLocalizedDigits
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * One chat thread, faithful to Telegram's Android UI (reverse-engineered
 * geometry from the official source): 17dp bubble corners with 6dp grouped
 * near-corners, curved tails only on the last message of a run, inline
 * in-bubble time + vector ticks, 14sp date pills, exact color tokens.
 * Fully RTL, dark-mode aware.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatScreen(
    deps: VmDeps,
    peerId: String,
    dark: Boolean,
    onBack: () -> Unit,
    // Keyed by peer: without key=, the ViewModelStore (activity-scoped,
    // class-keyed) would return chat A's VM when opening chat B — rendering
    // A's messages and sending to A. Each conversation gets its own VM.
    vm: ChatViewModel = viewModel(key = "chat/$peerId", factory = ChatVmFactory(deps, peerId)),
) {
    // The VM is activity-scoped, so onCleared never fires on back-navigation.
    // Manage the engine's active peer with the composition lifecycle instead:
    // set on enter (covers VM reuse — init ran only once), clear on leave so
    // typing indicators and read receipts stop when the chat is not visible.
    DisposableEffect(peerId) {
        vm.activate()
        onDispose {
            // Leaving with a non-empty draft must not leave the peer's
            // "typing…" indicator lit until its TTL expires (round-7
            // L11): send the stop frame BEFORE clearing the active peer,
            // while setTyping's peer check still passes for this chat.
            // Harmless when nothing was typed.
            vm.onTyping(false)
            vm.clearActivePeer()
        }
    }

    val messages by vm.messages.collectAsStateWithLifecycle()
    val canLoadOlderMessages by vm.canLoadOlderMessages.collectAsStateWithLifecycle()
    val peerTyping by vm.peerTyping.collectAsStateWithLifecycle()
    val online by vm.online.collectAsStateWithLifecycle()
    val attachmentSending by vm.attachmentSending.collectAsStateWithLifecycle()
    val attachmentSendFailed by vm.attachmentSendFailed.collectAsStateWithLifecycle()
    val retryingMessageIds by vm.retryingMessageIds.collectAsStateWithLifecycle()
    val retryFailure by vm.retryFailure.collectAsStateWithLifecycle()
    val sendUiState by vm.sendUiState.collectAsStateWithLifecycle()
    val peerProfile by vm.peerProfile.collectAsStateWithLifecycle()
    val peerName by vm.peerName.collectAsStateWithLifecycle()
    // `dark` is the RESOLVED theme (user's ThemeMode override applied by
    // MainActivity), passed in — never isSystemInDarkTheme(): an explicit
    // Dark choice on a light-system phone (or vice versa) must theme this
    // screen like every other.
    val listState = rememberLazyListState()
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    // One picker at a time: a double-tap on Attach before the system
    // picker appears used to launch it twice (two stacked pickers, and
    // the first result could send while the second was still open).
    val attachmentPickerGate = remember { SingleFlightGate() }
    val attachmentPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
        onResult = { uri ->
            attachmentPickerGate.release()
            if (uri != null) vm.sendAttachment(uri)
        },
    )
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var replyToId by rememberSaveable { mutableStateOf<String?>(null) }
    // Popup visibility is transient; do not restore an open menu after recreation.
    var menuMessageId by remember { mutableStateOf<String?>(null) }
    var pendingDeleteMessageId by rememberSaveable { mutableStateOf<String?>(null) }

    // A retry that can never succeed (e.g. attachment file gone) must say
    // so; the FAILED label alone would look like the tap did nothing.
    // The handled tick survives recreation so re-entering the chat does
    // not re-toast an old failure (the VM is activity-scoped/cached).
    val retryFailedMessage = stringResource(R.string.msg_retry_failed)
    var handledRetryFailureTick by rememberSaveable {
        mutableStateOf(retryFailure?.tick ?: 0L)
    }
    LaunchedEffect(retryFailure) {
        val failure = retryFailure ?: return@LaunchedEffect
        if (failure.tick > handledRetryFailureTick) {
            handledRetryFailureTick = failure.tick
            android.widget.Toast.makeText(
                context,
                retryFailedMessage,
                android.widget.Toast.LENGTH_LONG,
            ).show()
        }
    }

    // Message-action labels, hoisted for the TalkBack custom actions on
    // each bubble (the long-press menu is unreachable without touch).
    val actionReplyLabel = stringResource(R.string.msg_action_reply)
    val actionCopyLabel = stringResource(R.string.msg_action_copy)
    val actionReactLabel = stringResource(R.string.msg_action_react)
    val actionPinLabel = stringResource(R.string.msg_action_pin)
    val actionUnpinLabel = stringResource(R.string.msg_action_unpin)
    val actionStarLabel = stringResource(R.string.msg_action_star)
    val actionUnstarLabel = stringResource(R.string.msg_action_unstar)
    val actionDeleteLabel = stringResource(R.string.msg_action_delete_local)
    val actionRetryLabel = stringResource(R.string.msg_action_retry)
    val actionOpenAttachmentLabel = stringResource(R.string.msg_open_attachment)
    val stateQueuedLabel = stringResource(R.string.msg_state_queued)
    val stateFailedLabel = stringResource(R.string.msg_state_failed)
    val corruptLabel = stringResource(R.string.msg_corrupt_label)

    fun cycleReaction(msg: MessagingEngine.MessageView) {
        val current = msg.reactions.firstOrNull { it.fromMe }?.emoji
        val next = when (current) {
            "👍" -> "❤️"
            "❤️" -> "😂"
            "😂" -> "🔥"
            "🔥" -> null
            else -> "👍"
        }
        vm.setReaction(msg.id, next)
    }

    // Only index messages that are actually referenced by a reply, plus the
    // currently selected composer target. Visible reply rows used to scan the
    // entire conversation separately (O(history size) per visible row).
    val replyMessagesById = remember(messages, replyToId) {
        val referencedIds = HashSet<String>()
        messages.forEach { message ->
            message.replyToMessageId?.let(referencedIds::add)
        }
        replyToId?.let(referencedIds::add)

        if (referencedIds.isEmpty()) {
            emptyMap<String, MessagingEngine.MessageView>()
        } else {
            val indexed = HashMap<String, MessagingEngine.MessageView>(referencedIds.size)
            messages.forEach { message ->
                if (message.id in referencedIds) indexed[message.id] = message
            }
            indexed
        }
    }
    val replyMessage = replyToId?.let(replyMessagesById::get)
    val visibleMessages = remember(messages, searchQuery) {
        if (searchQuery.isBlank()) messages
        else messages.filter {
            it.body.contains(searchQuery, ignoreCase = true) ||
                it.attachmentName.orEmpty().contains(searchQuery, ignoreCase = true)
        }
    }
    // A changed query should show its newest matching message first, not keep
    // the previous search's scroll offset (which could leave a short result
    // set looking blank near its end).
    LaunchedEffect(searchQuery) {
        // Guard the empty list (no matches / empty chat): scrollToItem(0)
        // with zero items is not a defined no-op on every Compose version.
        if (listState.layoutInfo.totalItemsCount > 0) {
            listState.scrollToItem(0)
        }
    }

    val displayName = peerProfile?.displayName?.takeIf { it.isNotEmpty() } ?: peerName

    // New arrivals while open count as read (drives read receipts).
    // Auto-scroll only when already at the newest messages (index 0 in the
    // reversed list) — never yank the scroll away from history being read.
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            vm.onMessagesVisible()
            if (listState.firstVisibleItemIndex == 0) {
                listState.animateScrollToItem(0)
            }
        }
    }

    // Page older history in when the user scrolls to the top of the
    // loaded window (the last index of the reversed list). Older
    // messages append past the oldest end, so existing indices — and
    // the scroll position — do not move. The load-older button at the
    // top of the list is the explicit fallback. Never auto-page while
    // searching: a short filtered list always shows its last item.
    val canLoadOlderState = rememberUpdatedState(canLoadOlderMessages)
    val searchingState = rememberUpdatedState(searchQuery.isNotBlank())
    LaunchedEffect(listState) {
        snapshotFlow {
            val layout = listState.layoutInfo
            layout.visibleItemsInfo.lastOrNull()?.index to layout.totalItemsCount
        }.collect { (lastVisibleIndex, totalItems) ->
            if (shouldLoadOlderMessages(
                    lastVisibleIndex = lastVisibleIndex,
                    totalItems = totalItems,
                    canLoadOlder = canLoadOlderState.value,
                    searching = searchingState.value,
                )
            ) {
                vm.loadOlderMessages()
            }
        }
    }

    val chatBg = if (dark) TelegramColors.ChatBackgroundDark else TelegramColors.ChatBackgroundLight
    val headerBg = if (dark) TelegramColors.InputBarDark else Color.White

    Scaffold(
        topBar = {
            TelegramChatHeader(
                name = displayName,
                photoPath = peerProfile?.photoPath,
                photoRevision = peerProfile?.lastSeen ?: 0L,
                status = when {
                    peerTyping -> stringResource(R.string.msg_typing_full)
                    online -> stringResource(R.string.msg_online)
                    else -> lastSeenText(peerProfile?.lastSeen ?: 0L)
                },
                statusAccent = peerTyping || online,
                onBack = onBack,
                dark = dark,
                backgroundColor = headerBg,
                onSearch = {
                    searchOpen = !searchOpen
                    if (!searchOpen) searchQuery = ""
                },
            )
        },
        containerColor = chatBg,
    ) { padding ->
        // Bottom inset applied exactly once: navigation-bar height with the
        // keyboard closed, keyboard height with it open (ime already spans
        // from the screen bottom). Top/sides still come from the inner
        // Scaffold, but its own bottom inset (the nav bar) is NOT taken here,
        // and the root layout skips its bottom padding on the chat screen
        // too (see HamSedaRoot) — otherwise the two stack a second copy
        // (nested-Scaffold double inset, ~1 nav-bar of dead space above
        // the input, as seen in the user's screenshot).
        // The bottom inset itself is a layout-phase Spacer at the end of
        // the Column (below), NOT a value read here: reading WindowInsets
        // during composition recomposed the whole screen (and redrew the
        // wallpaper) on every IME animation frame.
        val layoutDir = LocalLayoutDirection.current
        Column(
            modifier = Modifier
                .fillMaxSize()
                // absolutePadding with the absolute values is identical to
                // padding(padding) for top/sides; the bottom comes from the
                // layout-phase inset Spacer at the end of the Column.
                .absolutePadding(
                    left = padding.calculateLeftPadding(layoutDir),
                    top = padding.calculateTopPadding(),
                    right = padding.calculateRightPadding(layoutDir),
                    bottom = 0.dp,
                ),
        ) {
            if (!online) {
                TelegramOfflineStrip(dark = dark)
            }
            if (searchOpen) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = { Text(stringResource(R.string.msg_search_hint)) },
                        shape = RoundedCornerShape(22.dp),
                    )
                    IconButton(onClick = { searchQuery = "" }) {
                        Icon(Icons.Default.Close, contentDescription = stringResource(R.string.msg_action_clear_search))
                    }
                }
                if (searchQuery.isNotBlank()) {
                    Text(
                        text = stringResource(R.string.msg_search_results, visibleMessages.size),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            val locale = androidx.compose.ui.text.intl.Locale.current.platformLocale
            val todayLabel = stringResource(R.string.msg_today)
            val yesterdayLabel = stringResource(R.string.msg_yesterday)
            val chatItems = remember(visibleMessages, todayLabel, yesterdayLabel, locale) {
                withDateDividers(visibleMessages, todayLabel, yesterdayLabel, locale)
            }
            // Wallpaper behind the message list, like Telegram's patterned chat
            // background (original doodles drawn in ChatWallpaper — no
            // Telegram assets). The list itself stays transparent on top.
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                ChatWallpaper(dark = dark, modifier = Modifier.matchParentSize())
                if (searchQuery.isNotBlank() && visibleMessages.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxSize().padding(24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.msg_search_no_results),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                } else if (messages.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxSize().padding(24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.msg_chat_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        reverseLayout = true,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    ) {
                        items(
                            chatItems,
                        key = { it.key },
                        contentType = { item ->
                            if (item is ChatItem.Divider) "date-divider" else "message"
                        },
                    ) { item ->
                    when (item) {
                        is ChatItem.Divider -> {
                            DateDivider(label = item.label, dark = dark)
                            Spacer(Modifier.size(6.dp))
                        }
                        is ChatItem.Msg -> {
                            val msg = item.msg
                            val time = remember(msg.timestamp, locale) {
                                SimpleDateFormat("HH:mm", locale)
                                    .format(Date(msg.timestamp)).toLocalizedDigits(locale)
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                // Telegram never flips message sides with layout direction:
                                // outgoing is always on the right, incoming always on the
                                // left. Direction-aware Start/End put outgoing on the left
                                // in Persian RTL (the PR #43 regression) — use absolute sides.
                                horizontalArrangement = if (msg.isFromMe) Arrangement.Absolute.Right
                                else Arrangement.Absolute.Left,
                            ) {
                                // Children align to the PHYSICAL right in both
                                // locales: the QUEUED/FAILED label belongs over
                                // the outgoing bubble's right edge. A default
                                // (Start) alignment + a fillMaxWidth label used
                                // to stretch this Column full-width and park the
                                // bubble at Start — physical LEFT in LTR.
                                Column(horizontalAlignment = AbsoluteRightAlignment) {
                                    if (msg.isFromMe &&
                                        (msg.state == MessageState.QUEUED || msg.state == MessageState.FAILED)
                                    ) {
                                        val retrying = msg.id in retryingMessageIds
                                        if (msg.state == MessageState.FAILED && !retrying) {
                                            // FAILED is actionable, not a dead
                                            // label: tap re-queues the message
                                            // (also in the long-press menu and
                                            // TalkBack custom actions).
                                            val retryLabel = stringResource(R.string.msg_action_retry)
                                            Text(
                                                text = stringResource(R.string.msg_state_failed) +
                                                    " · " + retryLabel,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = MaterialTheme.colorScheme.error,
                                                textAlign = TextAlign.Right,
                                                modifier = Modifier
                                                    .absolutePadding(right = 4.dp, bottom = 2.dp)
                                                    .clip(RoundedCornerShape(8.dp))
                                                    .semantics(mergeDescendants = true) {
                                                        contentDescription = retryLabel
                                                    }
                                                    .clickable(role = Role.Button) {
                                                        vm.retryFailed(msg.id)
                                                    }
                                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                            )
                                        } else {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                modifier = Modifier
                                                    .absolutePadding(right = 12.dp, bottom = 2.dp),
                                            ) {
                                                if (retrying) {
                                                    CircularProgressIndicator(
                                                        modifier = Modifier.size(11.dp),
                                                        strokeWidth = 1.5.dp,
                                                    )
                                                    Spacer(Modifier.width(5.dp))
                                                }
                                                Text(
                                                    text = stringResource(R.string.msg_state_queued),
                                                    fontSize = 11.sp,
                                                    color = if (dark) TelegramColors.InTimeTextDark
                                                    else TelegramColors.InTimeTextLight,
                                                    textAlign = TextAlign.Right,
                                                )
                                            }
                                        }
                                    }
                                    if (msg.isPinned || msg.isStarred) {
                                        Text(
                                            text = listOfNotNull(
                                                if (msg.isPinned) stringResource(R.string.msg_pinned) else null,
                                                if (msg.isStarred) stringResource(R.string.msg_starred) else null,
                                            ).joinToString(" · "),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp),
                                        )
                                    }
                                    if (msg.isCorrupt) {
                                        // Stored content that cannot be
                                        // decrypted: warn distinctly instead
                                        // of passing the placeholder off as
                                        // a real message. The message stays
                                        // deletable via the usual menu.
                                        Text(
                                            text = "⚠️ " + stringResource(R.string.msg_corrupt_label),
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp),
                                        )
                                    }
                                    msg.replyToMessageId?.let { replyId ->
                                        val quoted = replyMessagesById[replyId]
                                        Surface(
                                            color = if (dark) TelegramColors.DatePillBgDark else Color(0xFFEAF1F2),
                                            shape = RoundedCornerShape(10.dp),
                                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                                        ) {
                                            Text(
                                                // Attachment-only messages have an
                                                // empty body; quote the file name
                                                // instead of a blank pill.
                                                text = quoted?.let {
                                                    if (it.body == MessagingEngine.CORRUPT_PLACEHOLDER) {
                                                        stringResource(R.string.msg_corrupt_label)
                                                    } else {
                                                        it.body.ifBlank { it.attachmentName.orEmpty() }
                                                    }
                                                }?.take(100)
                                                    ?: stringResource(R.string.msg_reply_unavailable),
                                                style = MaterialTheme.typography.labelSmall,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                            )
                                        }
                                    }
                                    val bubbleText = when {
                                        msg.attachmentName != null -> stringResource(
                                            R.string.msg_attachment_label,
                                            msg.attachmentName,
                                            formatAttachmentSize(msg.attachmentSizeBytes ?: 0L),
                                        )
                                        // Undecryptable body: localized
                                        // explanation instead of the engine's
                                        // bilingual placeholder. Also covers
                                        // an attachment whose name is corrupt
                                        // (blank body, no readable name) —
                                        // never render an empty bubble.
                                        msg.body == MessagingEngine.CORRUPT_PLACEHOLDER ||
                                            (msg.body.isBlank() && msg.attachmentPath != null) ->
                                            stringResource(R.string.msg_corrupt_body)
                                        else -> msg.body
                                    }
                                    // One TalkBack node per message: merged
                                    // content with a spoken summary, and the
                                    // long-press menu mirrored as custom
                                    // actions (long-press is not discoverable
                                    // or operable via TalkBack alone).
                                    val messageActions = buildList {
                                        if (msg.isFromMe && msg.state == MessageState.FAILED) {
                                            add(CustomAccessibilityAction(actionRetryLabel) {
                                                vm.retryFailed(msg.id)
                                                true
                                            })
                                        }
                                        if (msg.attachmentPath != null) {
                                            add(CustomAccessibilityAction(actionOpenAttachmentLabel) {
                                                openChatAttachment(context, msg)
                                                true
                                            })
                                        }
                                        add(CustomAccessibilityAction(actionReplyLabel) {
                                            replyToId = msg.id
                                            true
                                        })
                                        add(CustomAccessibilityAction(actionCopyLabel) {
                                            clipboard.setText(
                                                AnnotatedString(
                                                    if (msg.isCorrupt) bubbleText
                                                    else msg.attachmentName ?: msg.body,
                                                ),
                                            )
                                            true
                                        })
                                        add(CustomAccessibilityAction(actionReactLabel) {
                                            cycleReaction(msg)
                                            true
                                        })
                                        add(
                                            CustomAccessibilityAction(
                                                if (msg.isPinned) actionUnpinLabel else actionPinLabel,
                                            ) {
                                                vm.setPinned(msg.id, !msg.isPinned)
                                                true
                                            },
                                        )
                                        add(
                                            CustomAccessibilityAction(
                                                if (msg.isStarred) actionUnstarLabel else actionStarLabel,
                                            ) {
                                                vm.setStarred(msg.id, !msg.isStarred)
                                                true
                                            },
                                        )
                                        add(CustomAccessibilityAction(actionDeleteLabel) {
                                            pendingDeleteMessageId = msg.id
                                            true
                                        })
                                    }
                                    val messageDescription = buildString {
                                        if (msg.isCorrupt) {
                                            append(corruptLabel)
                                            append(", ")
                                        }
                                        append(bubbleText)
                                        append(", ")
                                        append(time)
                                        when {
                                            msg.isFromMe && msg.state == MessageState.QUEUED ->
                                                append(", ").append(stateQueuedLabel)
                                            msg.isFromMe && msg.state == MessageState.FAILED ->
                                                append(", ").append(stateFailedLabel)
                                        }
                                    }
                                    Box {
                                        Column(
                                            modifier = Modifier
                                                .semantics(mergeDescendants = true) {
                                                    contentDescription = messageDescription
                                                    customActions = messageActions
                                                }
                                                .combinedClickable(
                                                    onClick = {
                                                        if (msg.attachmentPath != null) {
                                                            openChatAttachment(context, msg)
                                                        }
                                                        if (menuMessageId != null) menuMessageId = null
                                                    },
                                                    onLongClick = { menuMessageId = msg.id },
                                                ),
                                        ) {
                                            if (msg.attachmentMimeType?.startsWith("image/") == true) {
                                                AttachmentImagePreview(
                                                    path = msg.attachmentPath,
                                                    modifier = Modifier.padding(bottom = 4.dp),
                                                )
                                            }
                                            TelegramBubble(
                                                body = bubbleText,
                                                isFromMe = msg.isFromMe,
                                                time = time,
                                                state = msg.state,
                                                isFirstInGroup = item.isFirstInGroup,
                                                isLastInGroup = item.isLastInGroup,
                                                dark = dark,
                                            )
                                            if (msg.reactions.isNotEmpty()) {
                                                Row(
                                                    modifier = Modifier.padding(start = 4.dp, top = 3.dp),
                                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                                ) {
                                                    msg.reactions.forEach { reaction ->
                                                        Surface(
                                                            color = if (reaction.fromMe) MaterialTheme.colorScheme.primaryContainer
                                                            else MaterialTheme.colorScheme.surfaceVariant,
                                                            shape = RoundedCornerShape(14.dp),
                                                        ) {
                                                            Text(
                                                                text = reaction.emoji,
                                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                                                fontSize = 14.sp,
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        DropdownMenu(
                                            expanded = menuMessageId == msg.id,
                                            onDismissRequest = { menuMessageId = null },
                                        ) {
                                            if (msg.isFromMe && msg.state == MessageState.FAILED) {
                                                DropdownMenuItem(
                                                    text = { Text(stringResource(R.string.msg_action_retry)) },
                                                    onClick = {
                                                        vm.retryFailed(msg.id)
                                                        menuMessageId = null
                                                    },
                                                )
                                            }
                                            if (msg.attachmentPath != null) {
                                                DropdownMenuItem(
                                                    text = { Text(stringResource(R.string.msg_open_attachment)) },
                                                    onClick = {
                                                        openChatAttachment(context, msg)
                                                        menuMessageId = null
                                                    },
                                                )
                                            }
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.msg_action_reply)) },
                                                onClick = { replyToId = msg.id; menuMessageId = null },
                                            )
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.msg_action_copy)) },
                                                onClick = {
                                                    clipboard.setText(
                                                        AnnotatedString(
                                                            if (msg.isCorrupt) bubbleText
                                                            else msg.attachmentName ?: msg.body,
                                                        ),
                                                    )
                                                    menuMessageId = null
                                                },
                                            )
                                            DropdownMenuItem(
                                                text = { Text("👍  ❤️  😂  🔥") },
                                                onClick = {
                                                    cycleReaction(msg)
                                                    menuMessageId = null
                                                },
                                            )
                                            DropdownMenuItem(
                                                text = { Text(if (msg.isPinned) stringResource(R.string.msg_action_unpin) else stringResource(R.string.msg_action_pin)) },
                                                onClick = { vm.setPinned(msg.id, !msg.isPinned); menuMessageId = null },
                                            )
                                            DropdownMenuItem(
                                                text = { Text(if (msg.isStarred) stringResource(R.string.msg_action_unstar) else stringResource(R.string.msg_action_star)) },
                                                onClick = { vm.setStarred(msg.id, !msg.isStarred); menuMessageId = null },
                                            )
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.msg_action_delete_local), color = MaterialTheme.colorScheme.error) },
                                                onClick = {
                                                    pendingDeleteMessageId = msg.id
                                                    menuMessageId = null
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                            // Telegram-like grouping gaps: tight inside a run.
                            Spacer(Modifier.size(if (item.isLastInGroup) 8.dp else 2.dp))
                        }
                        }
                    }
                    // Last item of the reversed list = visual top: the
                    // explicit way to page older history in (scrolling
                    // to the top does it automatically too). Hidden
                    // while searching, where the list is filtered.
                    if (canLoadOlderMessages && searchQuery.isBlank()) {
                        item(key = "load-older", contentType = "load-older") {
                            Box(
                                modifier = Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.Center,
                            ) {
                                TextButton(onClick = { vm.loadOlderMessages() }) {
                                    Text(stringResource(R.string.msg_load_older))
                                }
                            }
                        }
                    }
                }
                }
            }
            if (replyMessage != null) {
                Row(
                    modifier = Modifier.fillMaxWidth().background(if (dark) TelegramColors.InputBarDark else Color.White)
                        .padding(horizontal = 14.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.msg_replying_to), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        Text(
                        if (replyMessage.body == MessagingEngine.CORRUPT_PLACEHOLDER) {
                            stringResource(R.string.msg_corrupt_label)
                        } else {
                            replyMessage.body.ifBlank { replyMessage.attachmentName.orEmpty() }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    }
                    IconButton(onClick = { replyToId = null }) {
                        Icon(Icons.Default.Close, contentDescription = stringResource(R.string.msg_action_cancel))
                    }
                }
            }
            if (attachmentSending || attachmentSendFailed) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(if (dark) TelegramColors.InputBarDark else Color.White)
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (attachmentSending) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.msg_attachment_sending),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.msg_attachment_send_failed),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f),
                        )
                        // Dismissible: the failure used to stick above the
                        // composer until the next attachment attempt.
                        IconButton(
                            onClick = { vm.clearAttachmentSendFailed() },
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = stringResource(R.string.msg_action_cancel),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
            TelegramInput(
                peerId = peerId,
                sendState = sendUiState,
                onSend = { text -> vm.send(text, replyToId) },
                onSendSucceeded = {
                    replyToId = null
                    vm.onTyping(false)
                },
                onTyping = { vm.onTyping(it) },
                onAttach = {
                    if (attachmentPickerGate.tryAcquire()) {
                        runCatching { attachmentPicker.launch(arrayOf("*/*")) }
                            .onFailure { attachmentPickerGate.release() }
                    }
                },
                attachmentBusy = attachmentSending,
                dark = dark,
            )
            // The screen's single bottom inset, resolved in the LAYOUT
            // phase: max(ime, navigationBars) via the insets union — the
            // input rides above the keyboard when open and above the
            // system nav when closed, without recomposing per IME frame.
            Spacer(
                Modifier.windowInsetsBottomHeight(
                    WindowInsets.ime.union(WindowInsets.navigationBars),
                ),
            )
        }
    }
    pendingDeleteMessageId?.let { messageId ->
        AlertDialog(
            onDismissRequest = { pendingDeleteMessageId = null },
            title = { Text(stringResource(R.string.msg_delete_local_title)) },
            text = { Text(stringResource(R.string.msg_delete_local_message)) },
            confirmButton = {
                TextButton(onClick = {
                    vm.deleteMessageLocally(messageId)
                    if (replyToId == messageId) replyToId = null
                    pendingDeleteMessageId = null
                }) {
                    Text(stringResource(R.string.msg_delete_local_confirm), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteMessageId = null }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }
    // Lost/wrong content key: offer the quarantine recovery here too —
    // this is where the unreadable placeholders are staring at the user.
    ContentKeyHealthGate()

}


@Composable
private fun AttachmentImagePreview(path: String?, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(
        initialValue = null,
        key1 = path,
    ) {
        value = withContext(Dispatchers.IO) {
            try {
                val rawPath = path ?: return@withContext null
                val attachmentsRoot = File(context.filesDir, "attachments").canonicalFile
                val file = File(rawPath).canonicalFile
                // Only render completed attachments from the app-private store.
                // This mirrors openChatAttachment's path boundary check.
                if (!file.isFile ||
                    !file.path.startsWith(attachmentsRoot.path + File.separator) ||
                    file.length() <= 0L
                ) {
                    return@withContext null
                }

                val fileLength = file.length()
                val modifiedAt = file.lastModified()
                val cacheKey = buildString {
                    append(file.path)
                    append('#')
                    append(fileLength)
                    append('#')
                    append(modifiedAt)
                    append('#')
                    append(ATTACHMENT_PREVIEW_MAX_EDGE_PX)
                }
                ChatAttachmentPreviewCache.get(cacheKey)?.let {
                    return@withContext it
                }

                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                    return@withContext null
                }

                val sample = attachmentPreviewSampleSize(
                    width = bounds.outWidth,
                    height = bounds.outHeight,
                )
                val decoded = BitmapFactory.decodeFile(
                    file.absolutePath,
                    BitmapFactory.Options().apply { inSampleSize = sample },
                ) ?: return@withContext null

                // Attachments are published atomically and then immutable. The
                // metadata check also avoids caching a file replaced mid-decode.
                if (!file.isFile ||
                    file.length() != fileLength ||
                    file.lastModified() != modifiedAt
                ) {
                    decoded.recycle()
                    return@withContext null
                }

                ChatAttachmentPreviewCache.put(cacheKey, decoded)
                decoded
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
    }
    // asImageBitmap() is a lightweight wrapper, but memoize it so scrolling
    // and unrelated chat-state updates do not repeatedly create wrappers.
    val imageBitmap = remember(bitmap) { bitmap?.asImageBitmap() }
    if (imageBitmap != null) {
        Image(
            bitmap = imageBitmap,
            contentDescription = stringResource(R.string.msg_image_attachment),
            contentScale = ContentScale.Crop,
            modifier = modifier.sizeIn(maxWidth = 210.dp, maxHeight = 180.dp),
        )
    }
}

private const val ATTACHMENT_PREVIEW_MAX_EDGE_PX = 512

/**
 * Decoded attachment previews are reused as lazy-list rows leave and re-enter
 * the viewport. The cache stays small (1/64 of the app heap, clamped to
 * 1–4 MiB) so thumbnails do not compete aggressively with audio/chat memory.
 */
private object ChatAttachmentPreviewCache {
    private val maxSizeKb = (Runtime.getRuntime().maxMemory() / 1024L / 64L)
        .coerceIn(1024L, 4L * 1024L)
        .toInt()

    private val cache = object : LruCache<String, Bitmap>(maxSizeKb) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.allocationByteCount / 1024).coerceAtLeast(1)
    }

    fun get(key: String): Bitmap? = cache.get(key)

    fun put(key: String, bitmap: Bitmap) {
        cache.put(key, bitmap)
    }
}

/** Selects a power-of-two decode sample without exceeding the preview edge. */
internal fun attachmentPreviewSampleSize(
    width: Int,
    height: Int,
    maxDimension: Int = ATTACHMENT_PREVIEW_MAX_EDGE_PX,
): Int {
    if (width <= 0 || height <= 0 || maxDimension <= 0) return 1

    val longestEdge = maxOf(width, height)
    var sample = 1
    while (longestEdge / sample > maxDimension && sample <= Int.MAX_VALUE / 2) {
        sample *= 2
    }
    return sample
}

private fun formatAttachmentSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> String.format(Locale.ROOT, "%.0f KB", bytes / 1024.0)
    else -> "$bytes B"
}

private fun openChatAttachment(context: Context, message: MessagingEngine.MessageView) {
    val path = message.attachmentPath ?: return
    runCatching {
        val root = File(context.filesDir, "attachments").canonicalFile
        val file = File(path).canonicalFile
        require(file.isFile && file.path.startsWith(root.path + File.separator))
        val uri = FileProvider.getUriForFile(
            context,
            "${BuildConfig.APPLICATION_ID}.files",
            file,
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, message.attachmentMimeType ?: "*/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(
            Intent.createChooser(intent, message.attachmentName ?: context.getString(R.string.msg_open_attachment)),
        )
    }.onFailure {
        android.util.Log.w("ChatScreen", "could not open attachment", it)
    }
}

@Composable
private fun lastSeenText(lastSeen: Long): String {
    if (lastSeen <= 0L) return stringResource(R.string.msg_offline)
    val locale = androidx.compose.ui.text.intl.Locale.current.platformLocale
    val now = Calendar.getInstance()
    val then = Calendar.getInstance().apply { timeInMillis = lastSeen }
    val sameDay = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
        now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
    val label = if (sameDay) {
        SimpleDateFormat("HH:mm", locale).format(Date(lastSeen)).toLocalizedDigits(locale)
    } else {
        SimpleDateFormat("d MMM", locale).format(Date(lastSeen)).toLocalizedDigits(locale)
    }
    return stringResource(R.string.profile_last_seen, label)
}

@Composable
private fun TelegramChatHeader(
    name: String,
    photoPath: String?,
    photoRevision: Long,
    status: String,
    statusAccent: Boolean,
    onBack: () -> Unit,
    dark: Boolean,
    backgroundColor: Color,
    onSearch: () -> Unit,
) {
    Surface(
        color = backgroundColor,
        shadowElevation = 2.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.back),
                    tint = if (dark) TelegramColors.HeaderTitleDark else Color(0xFF222222),
                )
            }
            PeerAvatar(
                name = name,
                photoPath = photoPath,
                photoRevision = photoRevision,
                size = 42.dp,
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = name,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (dark) TelegramColors.HeaderTitleDark else TelegramColors.HeaderTitleLight,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = status,
                    fontSize = 14.sp,
                    color = when {
                        statusAccent && dark -> TelegramColors.OnlineBlueDark
                        statusAccent -> TelegramColors.OnlineBlueLight
                        dark -> TelegramColors.HeaderSubtitleDark
                        else -> TelegramColors.HeaderSubtitleLight
                    },
                    maxLines = 1,
                )
            }
            IconButton(onClick = onSearch) {
                Icon(Icons.Default.Search, contentDescription = stringResource(R.string.msg_search))
            }
        }
    }
}

@Composable
private fun TelegramOfflineStrip(dark: Boolean) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                if (dark) TelegramColors.DatePillBgDark
                else TelegramColors.DatePillBgLight,
            )
            .padding(vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = stringResource(R.string.msg_offline_banner),
            style = MaterialTheme.typography.labelMedium,
            color = if (dark) TelegramColors.DatePillTextDark
            else TelegramColors.DatePillTextLight,
        )
    }
}

// ------------------------------------------------------------ date dividers

/**
 * Physical-right horizontal alignment, direction-independent: returns
 * `space - size` regardless of layout direction. Used for the outgoing
 * message column so the bubble + its QUEUED/FAILED label hug the right
 * edge in BOTH locales (Telegram never mirrors message sides).
 */
private object AbsoluteRightAlignment : Alignment.Horizontal {
    override fun align(size: Int, space: Int, layoutDirection: LayoutDirection): Int =
        space - size
}

internal sealed interface ChatItem {
    val key: String
    // Keyed by day key, not the display label: dayLabel drops the year for
    // old dates ("d MMMM"), so same-day-different-year dividers would collide
    // and crash the lazy list on duplicate keys.
    data class Divider(val day: String, val label: String) : ChatItem {
        override val key: String = "div-$day"
    }
    data class Msg(
        val msg: MessagingEngine.MessageView,
        val isFirstInGroup: Boolean,
        val isLastInGroup: Boolean,
    ) : ChatItem {
        override val key: String = "msg-${msg.id}"
    }
}

/**
 * Newest-first message list with day divider items inserted and same-sender
 * run grouping computed (drives the 6dp near-corners and tail placement).
 * Internal for the divider-ordering regression test.
 */
internal fun withDateDividers(
    messages: List<MessagingEngine.MessageView>,
    todayLabel: String,
    yesterdayLabel: String,
    locale: Locale,
): List<ChatItem> {
    // messages arrive oldest-first; reverse for the reversed LazyColumn.
    val reversed = messages.asReversed()
    val out = ArrayList<ChatItem>(reversed.size + 4)
    val chrono = messages

    // Resolve each calendar day once. The previous implementation called
    // Calendar.getInstance() repeatedly for the same adjacent timestamps
    // while determining both grouping and divider placement.
    val dayCalendar = Calendar.getInstance()
    val dayKeys = IntArray(chrono.size) { index ->
        dayCalendar.timeInMillis = chrono[index].timestamp
        dayCalendar.get(Calendar.YEAR) * 1_000 + dayCalendar.get(Calendar.DAY_OF_YEAR)
    }
    val todayCalendar = Calendar.getInstance()
    val todayKey = todayCalendar.get(Calendar.YEAR) * 1_000 +
        todayCalendar.get(Calendar.DAY_OF_YEAR)
    val yesterdayCalendar = (todayCalendar.clone() as Calendar).apply {
        add(Calendar.DAY_OF_YEAR, -1)
    }
    val yesterdayKey = yesterdayCalendar.get(Calendar.YEAR) * 1_000 +
        yesterdayCalendar.get(Calendar.DAY_OF_YEAR)

    // Grouping is computed in chronological order (oldest-first) using the
    // precomputed day keys, so each adjacent comparison is allocation-free.
    val firstInRun = BooleanArray(chrono.size)
    val lastInRun = BooleanArray(chrono.size)
    for (i in chrono.indices) {
        val message = chrono[i]
        val previous = i > 0
        val next = i < chrono.lastIndex
        val sameDayAsPrevious = previous && dayKeys[i - 1] == dayKeys[i]
        val sameDayAsNext = next && dayKeys[i + 1] == dayKeys[i]
        firstInRun[i] = !previous ||
            chrono[i - 1].isFromMe != message.isFromMe || !sameDayAsPrevious
        lastInRun[i] = !next ||
            chrono[i + 1].isFromMe != message.isFromMe || !sameDayAsNext
    }

    // Map chronological index -> reversed position.
    // The list is newest-first for the reversed LazyColumn (index 0 renders
    // at the bottom). A day's divider is appended AFTER its messages in
    // this order, so visually it renders ABOVE (before) them.
    for ((revIdx, message) in reversed.withIndex()) {
        val chronoIdx = chrono.size - 1 - revIdx
        val day = dayKeys[chronoIdx]
        out.add(ChatItem.Msg(message, firstInRun[chronoIdx], lastInRun[chronoIdx]))

        // The next item in reversed order is the preceding chronological day.
        val nextDay = if (chronoIdx > 0) dayKeys[chronoIdx - 1] else null
        if (nextDay == null || nextDay != day) {
            out.add(
                ChatItem.Divider(
                    day.toString(),
                    dayLabel(
                        timestamp = message.timestamp,
                        dayKey = day,
                        todayKey = todayKey,
                        yesterdayKey = yesterdayKey,
                        todayLabel = todayLabel,
                        yesterdayLabel = yesterdayLabel,
                        locale = locale,
                    ),
                ),
            )
        }
    }
    return out
}

private fun dayLabel(
    timestamp: Long,
    dayKey: Int,
    todayKey: Int,
    yesterdayKey: Int,
    todayLabel: String,
    yesterdayLabel: String,
    locale: Locale,
): String {
    if (dayKey == todayKey) return todayLabel
    if (dayKey == yesterdayKey) return yesterdayLabel
    return SimpleDateFormat("d MMMM", locale)
        .format(Date(timestamp))
        .toLocalizedDigits(locale)
}

/** Date pill: 14sp white text on a dark translucent pill (Telegram service). */
@Composable
private fun DateDivider(label: String, dark: Boolean) {
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            modifier = Modifier
                .clip(RoundedCornerShape(14.dp))
                .background(
                    if (dark) TelegramColors.DatePillBgDark
                    else TelegramColors.DatePillBgLight,
                )
                .padding(horizontal = 12.dp, vertical = 5.dp),
            fontSize = 14.sp,
            color = if (dark) TelegramColors.DatePillTextDark
            else TelegramColors.DatePillTextLight,
        )
    }
}

// -------------------------------------------------------------------- input

@Composable
private fun TelegramInput(
    peerId: String,
    sendState: com.hamseda.walkie.ui.vm.ChatSendUiState,
    onSend: (String) -> Long?,
    onSendSucceeded: () -> Unit,
    onTyping: (Boolean) -> Unit,
    onAttach: () -> Unit,
    attachmentBusy: Boolean,
    dark: Boolean,
) {
    // rememberSaveable: rotating the phone must not discard the typed draft.
    // Keyed by peer: an unkeyed draft survives navigation (same composition
    // slot in MainActivity), so text typed for A reappeared in B's input —
    // and one Send tap away from going to the wrong person. (MainActivity
    // also keys the whole ChatScreen by peer; this is the second lock.)
    var text by rememberSaveable(key = "chatDraft/$peerId") { mutableStateOf("") }
    var pendingSendId by rememberSaveable(key = "chatPendingSend/$peerId") {
        mutableStateOf<Long?>(null)
    }
    var sendFailed by rememberSaveable(key = "chatSendFailed/$peerId") { mutableStateOf(false) }

    // The pending id is saveable while ChatViewModel keeps the operation
    // alive across configuration changes. If Android recreates the process,
    // a fresh ViewModel has requestId=0; clear only the stale pending marker
    // and leave the user's draft intact for an explicit retry.
    LaunchedEffect(sendState) {
        val pending = pendingSendId ?: return@LaunchedEffect
        when {
            sendState.requestId == 0L -> pendingSendId = null
            sendState.requestId == pending && !sendState.isSending && sendState.succeeded -> {
                text = ""
                pendingSendId = null
                sendFailed = false
                onSendSucceeded()
            }
            sendState.requestId == pending && !sendState.isSending && sendState.failed -> {
                pendingSendId = null
                sendFailed = true
            }
        }
    }

    fun submit() {
        val t = text.trim()
        if (t.isEmpty() || sendState.isSending || pendingSendId != null) return
        sendFailed = false
        pendingSendId = onSend(t)
    }

    val isSending = sendState.isSending || pendingSendId != null

    val barBg = if (dark) TelegramColors.InputBarDark else TelegramColors.InputBarLight

    Surface(color = barBg, shadowElevation = 4.dp) {
        Row(
            // No imePadding() here: the screen-level bottom inset
            // (max of ime / navigation bars) already rides the bar above the
            // keyboard when open and above the system nav when closed.
            // Adding imePadding() as well would double the keyboard inset.
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            IconButton(
                onClick = onAttach,
                enabled = !attachmentBusy && !isSending,
                modifier = Modifier.size(44.dp),
            ) {
                Icon(
                    Icons.Default.AttachFile,
                    contentDescription = stringResource(R.string.msg_attach),
                    tint = if (dark) TelegramColors.InputTextDark else TelegramColors.InputTextLight,
                )
            }
            TextField(
                value = text,
                onValueChange = {
                    text = it
                    sendFailed = false
                    onTyping(it.isNotBlank())
                },
                placeholder = {
                    Text(
                        stringResource(R.string.msg_input_hint),
                        color = if (dark) TelegramColors.InputHintDark
                        else TelegramColors.InputHintLight,
                        fontSize = 18.sp,
                    )
                },
                modifier = Modifier.weight(1f),
                enabled = !isSending,
                isError = sendFailed,
                supportingText = {
                    if (sendFailed) {
                        Text(
                            text = stringResource(R.string.msg_send_failed),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                },
                shape = RoundedCornerShape(24.dp),
                colors = TextFieldDefaults.colors(
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    focusedContainerColor = if (dark) TelegramColors.ChatBackgroundDark
                    else TelegramColors.ChatBackgroundLight,
                    unfocusedContainerColor = if (dark) TelegramColors.ChatBackgroundDark
                    else TelegramColors.ChatBackgroundLight,
                    focusedTextColor = if (dark) TelegramColors.InputTextDark
                    else TelegramColors.InputTextLight,
                    unfocusedTextColor = if (dark) TelegramColors.InputTextDark
                    else TelegramColors.InputTextLight,
                ),
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 18.sp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { submit() }),
                maxLines = 5,
            )
            Spacer(Modifier.width(8.dp))
            IconButton(
                onClick = { submit() },
                enabled = text.isNotBlank() && !isSending,
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(
                        if (text.isNotBlank()) TelegramColors.SendButton
                        else (if (dark) TelegramColors.DatePillBgDark
                        else TelegramColors.DatePillBgLight).copy(alpha = 0.5f),
                    ),
            ) {
                if (isSending) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = Color.White,
                    )
                } else {
                    Icon(
                        Icons.AutoMirrored.Filled.Send,
                        contentDescription = stringResource(R.string.msg_send),
                        tint = Color.White,
                    )
                }
            }
        }
    }
}
