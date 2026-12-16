/*
 * HamSeda ChatActivity: native, Telegram-derived chat page hosted by
 * ActionBarLayout/BaseFragment.
 *
 * Upstream reference: Telegram for Android, revision
 * 4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7, GNU GPL v2 or later.
 * This focused adaptation preserves Telegram's ActionBar / chat page
 * interaction structure and consumes only HamSeda's local UI data contract.
 * It does not import Telegram TL objects, MessagesController, MessagesStorage,
 * MTProto, account state or Telegram media receivers.
 */
package org.telegram.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.hamseda.walkie.BuildConfig;
import com.hamseda.walkie.R;
import com.hamseda.walkie.telegrambridge.TelegramUiDataSource;
import com.hamseda.walkie.telegrambridge.TelegramUiMessage;
import com.hamseda.walkie.telegrambridge.TelegramUiPeerProfile;
import com.hamseda.walkie.telegrambridge.TelegramUiPeerProfileState;
import com.hamseda.walkie.ui.telegram.TelegramActionBarIconDrawable;

import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.BackDrawable;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.ChatMessageCell;
import org.telegram.ui.Components.ChatActivityEnterView;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public final class ChatActivity extends BaseFragment {
    public interface Callbacks {
        void onBack();
        void onPickAttachment();
    }

    private static final int ID_SEARCH = 3001;
    private static final int ID_REPLY = 3002;
    private static final int ID_COPY = 3003;
    private static final int ID_REACTION = 3004;
    private static final int ID_PIN = 3005;
    private static final int ID_STAR = 3006;
    private static final int ID_DELETE = 3007;

    private final String peerId;
    private final TelegramUiDataSource dataSource;
    private Callbacks callbacks;
    private boolean dark;
    private boolean online;
    private boolean peerTyping;
    private boolean attachmentSending;
    private String searchQuery = "";
    private String replyToMessageId;
    private TelegramUiPeerProfile peerProfile;

    private LinearLayout root;
    private ActionBar actionBar;
    private ActionBarMenu menu;
    private ActionBarMenuItem searchItem;
    private BackDrawable backDrawable;
    private TextView offlineStrip;
    private TextView emptyView;
    private TextView replyBanner;
    private TextView attachmentStatus;
    private LinearLayout composerHost;
    private ChatActivityEnterView composer;
    private ListView messageList;
    private MessageAdapter adapter;

    private final ArrayList<TelegramUiMessage> messages = new ArrayList<>();
    private final ArrayList<TelegramUiMessage> filteredMessages = new ArrayList<>();
    private final ArrayList<TelegramUiDataSource.Subscription> subscriptions = new ArrayList<>();
    private TelegramUiDataSource.Subscription profileSubscription;
    private int maxBubbleWidth;

    public ChatActivity(String peerId, TelegramUiDataSource dataSource, Callbacks callbacks) {
        if (TextUtils.isEmpty(peerId)) throw new IllegalArgumentException("peerId is empty");
        if (dataSource == null) throw new IllegalArgumentException("dataSource == null");
        this.peerId = peerId;
        this.dataSource = dataSource;
        this.callbacks = callbacks;
    }

    public void updateCallbacks(Callbacks value) {
        callbacks = value;
    }

    public void setDarkTheme(boolean value) {
        if (dark == value) return;
        dark = value;
        Theme.setDarkTheme(value);
        updateTheme();
    }

    @Override
    public View createView(Context context) {
        Theme.setDarkTheme(dark);
        int width = context.getResources().getDisplayMetrics().widthPixels;
        maxBubbleWidth = Math.round(width * 0.78f);

        root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_LOCALE);
        root.setBackgroundColor(chatBackground());

        actionBar = new ActionBar(context);
        actionBar.setOccupyStatusBar(false);
        actionBar.setTitle(shortPeerId(peerId));
        actionBar.setSubtitle(context.getString(R.string.msg_offline));
        actionBar.setTitleStartInset(72);
        backDrawable = new BackDrawable(false);
        actionBar.setBackButtonDrawable(backDrawable);
        actionBar.getBackButton().setContentDescription("Back");
        actionBar.setBackButtonOnClickListener(v -> {
            if (callbacks != null) callbacks.onBack();
        });
        root.addView(actionBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 56)));

        menu = actionBar.createMenu();
        searchItem = menu.addItemWithWidth(
            ID_SEARCH,
            new TelegramActionBarIconDrawable(TelegramActionBarIconDrawable.SEARCH),
            dp(context, 48),
            context.getString(R.string.msg_search_hint)
        );
        searchItem.setContentDescription(context.getString(R.string.msg_search_hint));
        searchItem.setIsSearchField(true);
        searchItem.setSearchFieldHint(context.getString(R.string.msg_search_hint));
        searchItem.setSearchTextColor(Theme.getColor(Theme.key_actionBarDefaultTitle), false);
        searchItem.setSearchTextColor(Theme.getColor(Theme.key_actionBarDefaultSubtitle), true);
        searchItem.setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
            @Override public void onSearchExpand() {
                searchQuery = "";
                renderMessages(false);
            }

            @Override public void onSearchCollapse() {
                searchQuery = "";
                renderMessages(true);
            }

            @Override public void onTextChanged(android.widget.EditText editText) {
                searchQuery = editText.getText() == null ? "" : editText.getText().toString();
                renderMessages(false);
            }
        });

        offlineStrip = new TextView(context);
        offlineStrip.setText(context.getString(R.string.msg_offline_banner));
        offlineStrip.setTextSize(12);
        offlineStrip.setPadding(dp(context, 14), dp(context, 6), dp(context, 14), dp(context, 6));
        offlineStrip.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(offlineStrip, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout listHost = new FrameLayout(context);
        messageList = new ListView(context);
        messageList.setDivider(null);
        messageList.setDividerHeight(0);
        messageList.setCacheColorHint(android.graphics.Color.TRANSPARENT);
        messageList.setVerticalScrollBarEnabled(false);
        messageList.setStackFromBottom(true);
        messageList.setTranscriptMode(AbsListView.TRANSCRIPT_MODE_NORMAL);
        messageList.setPadding(dp(context, 8), dp(context, 8), dp(context, 8), dp(context, 8));
        adapter = new MessageAdapter();
        messageList.setAdapter(adapter);
        messageList.setOnItemClickListener((parent, view, position, id) -> {
            TelegramUiMessage message = filteredMessages.get(position);
            if (!TextUtils.isEmpty(message.getAttachmentPath())) openAttachment(message);
        });
        messageList.setOnItemLongClickListener((parent, view, position, id) -> {
            showMessageMenu(view, filteredMessages.get(position));
            return true;
        });

        emptyView = new TextView(context);
        emptyView.setText(context.getString(R.string.msg_chat_empty));
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setTextSize(14);
        emptyView.setPadding(dp(context, 28), dp(context, 24), dp(context, 28), dp(context, 24));
        listHost.addView(messageList, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        listHost.addView(emptyView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        messageList.setEmptyView(emptyView);
        root.addView(listHost, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        replyBanner = new TextView(context);
        replyBanner.setTextSize(12);
        replyBanner.setPadding(dp(context, 14), dp(context, 6), dp(context, 14), dp(context, 6));
        replyBanner.setOnClickListener(v -> clearReply());
        replyBanner.setVisibility(View.GONE);
        root.addView(replyBanner, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        attachmentStatus = new TextView(context);
        attachmentStatus.setTextSize(11);
        attachmentStatus.setPadding(dp(context, 14), dp(context, 4), dp(context, 14), dp(context, 4));
        attachmentStatus.setVisibility(View.GONE);
        root.addView(attachmentStatus, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        composerHost = new LinearLayout(context);
        composerHost.setOrientation(LinearLayout.VERTICAL);
        composer = new ChatActivityEnterView(context, new ChatActivityEnterView.Listener() {
            @Override public void onSend(String text) {
                sendText(text);
            }

            @Override public void onAttach() {
                if (callbacks != null) callbacks.onPickAttachment();
            }

            @Override public void onTyping(boolean typing) {
                dataSource.setTyping(typing);
            }
        }, dark);
        composerHost.addView(composer, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(composerHost, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // This screen owns one bottom inset: the larger of IME and system
        // navigation. The outer Compose host deliberately applies no bottom
        // padding while this native page is visible.
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            int nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom;
            int ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom;
            composerHost.setPadding(0, 0, 0, Math.max(nav, ime));
            return insets;
        });
        ViewCompat.requestApplyInsets(root);

        subscribe();
        dataSource.setActivePeer(peerId);
        dataSource.markReadVisible(peerId, ignoredActionCallback());
        updateTheme();
        renderMessages(true);
        return root;
    }

    private void subscribe() {
        subscriptions.add(dataSource.observeMessages(peerId, value -> {
            boolean wasAtBottom = messageList == null || adapter == null
                || messageList.getLastVisiblePosition() >= adapter.getCount() - 2;
            messages.clear();
            if (value != null) messages.addAll(value);
            renderMessages(wasAtBottom);
            dataSource.markReadVisible(peerId, ignoredActionCallback());
        }));
        subscriptions.add(dataSource.observeOnline(value -> {
            online = Boolean.TRUE.equals(value);
            updateStatus();
        }));
        subscriptions.add(dataSource.observePeerTyping(value -> {
            peerTyping = Boolean.TRUE.equals(value);
            updateStatus();
        }));
        profileSubscription = dataSource.observePeerProfile(peerId, state -> {
            peerProfile = state == null ? null : state.getProfile();
            if (actionBar != null) {
                actionBar.setTitle(resolvePeerName());
                updateStatus();
            }
        });
    }

    private void renderMessages(boolean scrollToBottom) {
        if (adapter == null) return;
        String query = normalize(searchQuery);
        filteredMessages.clear();
        for (TelegramUiMessage item : messages) {
            if (query.isEmpty()
                || normalize(item.getText()).contains(query)
                || normalize(item.getAttachmentName()).contains(query)
                || normalize(item.getId()).contains(query)) {
                filteredMessages.add(item);
            }
        }
        adapter.notifyDataSetChanged();
        if (scrollToBottom && !filteredMessages.isEmpty()) {
            messageList.post(() -> messageList.setSelection(adapter.getCount() - 1));
        }
        updateEmptyText();
    }

    private void updateEmptyText() {
        if (emptyView == null) return;
        emptyView.setText(!normalize(searchQuery).isEmpty()
            ? getContextString(R.string.msg_search_no_results)
            : getContextString(R.string.msg_chat_empty));
    }

    private final class MessageAdapter extends BaseAdapter {
        @Override public int getCount() {
            return filteredMessages.size();
        }

        @Override public Object getItem(int position) {
            return filteredMessages.get(position);
        }

        @Override public long getItemId(int position) {
            return position;
        }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            ChatMessageCell cell = convertView instanceof ChatMessageCell
                ? (ChatMessageCell) convertView
                : new ChatMessageCell(parent.getContext());
            TelegramUiMessage item = filteredMessages.get(position);
            boolean first = position == 0
                || filteredMessages.get(position - 1).getOutgoing() != item.getOutgoing();
            boolean last = position == filteredMessages.size() - 1
                || filteredMessages.get(position + 1).getOutgoing() != item.getOutgoing();
            cell.bind(item, dark, first, last, maxBubbleWidth, replyPreviewFor(item));
            cell.setLayoutParams(new AbsListView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return cell;
        }
    }

    private String replyPreviewFor(TelegramUiMessage message) {
        String replyId = message.getReplyToMessageId();
        if (TextUtils.isEmpty(replyId)) return null;
        for (TelegramUiMessage item : messages) {
            if (replyId.equals(item.getId())) {
                if (!TextUtils.isEmpty(item.getAttachmentName())) return item.getAttachmentName();
                return item.getText();
            }
        }
        return null;
    }

    private void sendText(String text) {
        if (composer == null || TextUtils.isEmpty(text.trim())) return;
        composer.setSending(true);
        dataSource.sendText(peerId, text, replyToMessageId, new TelegramUiDataSource.SendCallback() {
            @Override public void onSent(String localMessageId) {
                composer.setSending(false);
                composer.clearDraft();
                clearReply();
                attachmentStatus.setVisibility(View.GONE);
                messageList.post(() -> {
                    if (adapter.getCount() > 0) messageList.setSelection(adapter.getCount() - 1);
                });
            }

            @Override public void onError(Throwable error) {
                composer.setSending(false);
                Toast.makeText(root.getContext(), R.string.msg_send_failed, Toast.LENGTH_LONG).show();
            }
        });
    }

    public void sendAttachment(Uri uri) {
        if (uri == null || attachmentSending) return;
        attachmentSending = true;
        attachmentStatus.setText(R.string.msg_attachment_sending);
        attachmentStatus.setTextColor(dark ? 0xffb4c6d8 : 0xff687982);
        attachmentStatus.setVisibility(View.VISIBLE);
        dataSource.sendAttachment(peerId, uri, new TelegramUiDataSource.SendCallback() {
            @Override public void onSent(String localMessageId) {
                attachmentSending = false;
                attachmentStatus.setVisibility(View.GONE);
                messageList.post(() -> {
                    if (adapter.getCount() > 0) messageList.setSelection(adapter.getCount() - 1);
                });
            }

            @Override public void onError(Throwable error) {
                attachmentSending = false;
                attachmentStatus.setText(R.string.msg_attachment_send_failed);
                attachmentStatus.setTextColor(0xffd75a5a);
                attachmentStatus.setVisibility(View.VISIBLE);
            }
        });
    }

    private void showMessageMenu(View anchor, TelegramUiMessage message) {
        PopupMenu popup = new PopupMenu(anchor.getContext(), anchor);
        popup.getMenu().add(0, ID_REPLY, 0, getContextString(R.string.msg_action_reply));
        popup.getMenu().add(0, ID_COPY, 1, getContextString(R.string.msg_action_copy));
        popup.getMenu().add(0, ID_REACTION, 2, "👍  ❤️  😂  🔥");
        popup.getMenu().add(0, ID_PIN, 3, getContextString(
            message.getPinned() ? R.string.msg_action_unpin : R.string.msg_action_pin));
        popup.getMenu().add(0, ID_STAR, 4, getContextString(
            message.getStarred() ? R.string.msg_action_unstar : R.string.msg_action_star));
        popup.getMenu().add(0, ID_DELETE, 5, getContextString(R.string.msg_action_delete_local));
        popup.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case ID_REPLY:
                    replyTo(message);
                    return true;
                case ID_COPY:
                    copyMessage(message);
                    return true;
                case ID_REACTION:
                    cycleReaction(message);
                    return true;
                case ID_PIN:
                    runMessageAction(callback -> dataSource.setPinned(
                        peerId, message.getId(), !message.getPinned(), callback));
                    return true;
                case ID_STAR:
                    runMessageAction(callback -> dataSource.setStarred(
                        peerId, message.getId(), !message.getStarred(), callback));
                    return true;
                case ID_DELETE:
                    runMessageAction(callback -> dataSource.deleteMessageLocally(
                        peerId, message.getId(), callback));
                    if (message.getId().equals(replyToMessageId)) clearReply();
                    return true;
                default:
                    return false;
            }
        });
        popup.show();
    }

    private interface MessageAction {
        void run(TelegramUiDataSource.ActionCallback callback);
    }

    private void runMessageAction(MessageAction action) {
        action.run(new TelegramUiDataSource.ActionCallback() {
            @Override public void onComplete() {}

            @Override public void onError(Throwable error) {
                Toast.makeText(root.getContext(), R.string.msg_send_failed, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void replyTo(TelegramUiMessage message) {
        replyToMessageId = message.getId();
        String preview = !TextUtils.isEmpty(message.getAttachmentName())
            ? message.getAttachmentName() : message.getText();
        replyBanner.setText(getContextString(R.string.msg_replying_to) + "  ·  "
            + (preview == null ? "" : preview));
        replyBanner.setTextColor(dark ? 0xffc7d7e6 : 0xff456b7a);
        replyBanner.setBackgroundColor(dark ? 0xff263746 : 0xffe8f0f2);
        replyBanner.setVisibility(View.VISIBLE);
        composer.getMessageField().requestFocus();
    }

    private void clearReply() {
        replyToMessageId = null;
        if (replyBanner != null) replyBanner.setVisibility(View.GONE);
    }

    private void copyMessage(TelegramUiMessage message) {
        String value = !TextUtils.isEmpty(message.getAttachmentName())
            ? message.getAttachmentName() : message.getText();
        ClipboardManager clipboard = (ClipboardManager) root.getContext()
            .getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) clipboard.setPrimaryClip(ClipData.newPlainText("message", value));
    }

    private void cycleReaction(TelegramUiMessage message) {
        String current = null;
        if (message.getReactions() != null) {
            for (com.hamseda.walkie.telegrambridge.TelegramUiReaction reaction : message.getReactions()) {
                if (reaction.getFromLocalUser()) {
                    current = reaction.getEmoji();
                    break;
                }
            }
        }
        String next;
        if ("👍".equals(current)) next = "❤️";
        else if ("❤️".equals(current)) next = "😂";
        else if ("😂".equals(current)) next = "🔥";
        else if ("🔥".equals(current)) next = null;
        else next = "👍";
        final String emoji = next;
        runMessageAction(callback -> dataSource.setReaction(peerId, message.getId(), emoji, callback));
    }

    private void openAttachment(TelegramUiMessage message) {
        String path = message.getAttachmentPath();
        if (TextUtils.isEmpty(path)) return;
        try {
            Context context = root.getContext();
            File allowedRoot = new File(context.getFilesDir(), "attachments").getCanonicalFile();
            File file = new File(path).getCanonicalFile();
            if (!file.isFile() || !file.getPath().startsWith(allowedRoot.getPath() + File.separator)) {
                throw new SecurityException("attachment path is outside private attachment storage");
            }
            Uri uri = FileProvider.getUriForFile(
                context, BuildConfig.APPLICATION_ID + ".files", file);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri,
                message.getAttachmentMimeType() == null ? "*/*" : message.getAttachmentMimeType());
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            context.startActivity(Intent.createChooser(intent,
                message.getAttachmentName() == null
                    ? context.getString(R.string.msg_open_attachment)
                    : message.getAttachmentName()));
        } catch (Exception error) {
            Toast.makeText(root.getContext(), R.string.msg_open_attachment, Toast.LENGTH_SHORT).show();
        }
    }

    private void updateStatus() {
        if (actionBar == null) return;
        String value;
        if (peerTyping) value = getContextString(R.string.msg_typing_full);
        else if (online) value = getContextString(R.string.msg_online);
        else if (peerProfile != null && peerProfile.getLastSeen() > 0L) {
            long lastSeen = peerProfile.getLastSeen();
            int flags = DateUtils.isToday(lastSeen)
                ? DateUtils.FORMAT_SHOW_TIME
                : DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_ABBREV_MONTH;
            String date = DateUtils.formatDateTime(root.getContext(), lastSeen, flags);
            value = root.getContext().getString(R.string.profile_last_seen, date);
        } else value = getContextString(R.string.msg_offline);
        actionBar.setSubtitle(value);
        actionBar.setSubtitleColor(peerTyping || online
            ? Theme.getColor(Theme.key_actionBarAccent)
            : Theme.getColor(Theme.key_actionBarDefaultSubtitle));
        offlineStrip.setVisibility(online ? View.GONE : View.VISIBLE);
        actionBar.updateColors();
    }

    private void updateTheme() {
        if (root == null) return;
        int background = chatBackground();
        root.setBackgroundColor(background);
        offlineStrip.setTextColor(dark ? 0xffaebdcc : 0xff6d7f89);
        offlineStrip.setBackgroundColor(dark ? 0xff182533 : 0xffe8edf0);
        replyBanner.setBackgroundColor(dark ? 0xff263746 : 0xffe8f0f2);
        replyBanner.setTextColor(dark ? 0xffc7d7e6 : 0xff456b7a);
        attachmentStatus.setTextColor(dark ? 0xffb4c6d8 : 0xff687982);
        composer.setDarkTheme(dark);
        actionBar.setBackgroundColor(Theme.getColor(Theme.key_actionBarDefault));
        actionBar.setTitleColor(Theme.getColor(Theme.key_actionBarDefaultTitle));
        actionBar.setSubtitleColor(Theme.getColor(Theme.key_actionBarDefaultSubtitle));
        actionBar.setItemsColor(Theme.getColor(Theme.key_actionBarDefaultIcon), false);
        actionBar.updateColors();
        if (adapter != null) adapter.notifyDataSetChanged();
        updateStatus();
    }

    private int chatBackground() {
        return dark ? 0xff0e1621 : 0xfff1f4f6;
    }

    private String resolvePeerName() {
        if (peerProfile != null && !TextUtils.isEmpty(peerProfile.getDisplayName())) {
            return peerProfile.getDisplayName();
        }
        return shortPeerId(peerId);
    }

    private static String shortPeerId(String value) {
        if (value == null || value.length() <= 16) return value == null ? "" : value;
        return value.substring(0, 8) + "…" + value.substring(value.length() - 5);
    }

    private static String normalize(String value) {
        if (value == null) return "";
        return value.trim().toLowerCase(Locale.ROOT)
            .replace('\u064a', '\u06cc')
            .replace('\u0649', '\u06cc')
            .replace('\u0643', '\u06a9');
    }

    private String getContextString(int resource) {
        return root == null ? "" : root.getContext().getString(resource);
    }

    private static int dp(Context context, float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    private static TelegramUiDataSource.ActionCallback ignoredActionCallback() {
        return new TelegramUiDataSource.ActionCallback() {
            @Override public void onComplete() {}
            @Override public void onError(Throwable error) {}
        };
    }

    @Override
    public boolean onBackPressed() {
        if (actionBar != null && actionBar.isSearchFieldVisible()) {
            actionBar.closeSearchField(true);
            searchQuery = "";
            renderMessages(true);
            return true;
        }
        return false;
    }

    @Override
    public ActionBar getActionBar() {
        return actionBar;
    }

    @Override
    public void onResume() {
        dataSource.setActivePeer(peerId);
        dataSource.markReadVisible(peerId, ignoredActionCallback());
    }

    @Override
    public void onFragmentDestroy() {
        dataSource.setTyping(false);
        dataSource.setActivePeer(null);
        for (TelegramUiDataSource.Subscription subscription : subscriptions) {
            if (subscription != null) subscription.cancel();
        }
        subscriptions.clear();
        if (profileSubscription != null) {
            profileSubscription.cancel();
            profileSubscription = null;
        }
        messages.clear();
        filteredMessages.clear();
    }
}
