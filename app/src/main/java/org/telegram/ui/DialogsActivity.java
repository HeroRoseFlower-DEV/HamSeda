/*
 * HamSeda DialogsActivity: native, Telegram-derived conversation-list page.
 *
 * This is a UI-only host adapted to Telegram Android's DialogsActivity visual
 * and interaction model. It intentionally does not copy Telegram's complete
 * DialogsActivity runtime: the upstream class is coupled to account state,
 * TL models, MessagesController, image receivers and Telegram storage.
 * Conversation data and actions come exclusively from TelegramUiDataSource,
 * which is backed by HamSeda's offline MessagingEngine.
 *
 * Upstream design/source reference: Telegram for Android
 * Revision: 4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7
 * Copyright Nikolai Kudashov, 2013-2018. GNU GPL v2 or later.
 * HamSeda changes: local-only data bridge and restricted native View host.
 */
package org.telegram.ui;

import android.content.Context;
import android.text.Editable;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.TextView;

import com.hamseda.walkie.R;
import com.hamseda.walkie.telegrambridge.TelegramUiDataSource;
import com.hamseda.walkie.telegrambridge.TelegramUiConversation;
import com.hamseda.walkie.telegrambridge.TelegramUiPeerProfile;
import com.hamseda.walkie.telegrambridge.TelegramUiPeerProfileState;
import com.hamseda.walkie.ui.telegram.TelegramActionBarIconDrawable;
import com.hamseda.walkie.ui.telegram.TelegramConversationCell;
import com.hamseda.walkie.telegrambridge.TelegramUiAndroidUtilities;

import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.MenuDrawable;
import org.telegram.ui.ActionBar.Theme;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

public final class DialogsActivity extends BaseFragment {
    public interface Callbacks {
        void onOpenChat(String peerId);
        void onOpenDiscovery();
        void onOpenSettings();
    }

    private static final int ID_SEARCH = 1001;
    private static final int ID_DISCOVERY = 1002;
    private static final int ID_SETTINGS = 1003;

    private final TelegramUiDataSource dataSource;
    private Callbacks callbacks;
    private boolean dark;
    private ActionBar actionBar;
    private ActionBarMenu menu;
    private ActionBarMenuItem searchItem;
    private MenuDrawable menuDrawable;
    private LinearLayout root;
    private ListView conversationList;
    private DialogsListAdapter listAdapter;
    private LinearLayout emptyView;
    private TextView emptyTitle;
    private TextView emptyBody;
    private Button findPeerButton;
    private TextView offlineBanner;
    private final ArrayList<TelegramUiConversation> filteredConversations = new ArrayList<>();
    private boolean showLivePeerRow;
    private String livePeerId = "";
    private String livePeerName = "";
    private TelegramUiPeerProfile livePeerProfile;
    private final ArrayList<TelegramUiConversation> conversations = new ArrayList<>();
    private final HashMap<String, TelegramUiPeerProfile> profiles = new HashMap<>();
    private final Set<String> profileSubscriptionsInFlight = new HashSet<>();
    private final HashMap<String, TelegramUiDataSource.Subscription> profileSubscriptions = new HashMap<>();
    private final ArrayList<TelegramUiDataSource.Subscription> subscriptions = new ArrayList<>();
    private boolean online;
    private int unreadTotal;
    private String searchQuery = "";

    public DialogsActivity(TelegramUiDataSource dataSource, Callbacks callbacks) {
        if (dataSource == null) throw new IllegalArgumentException("dataSource == null");
        this.dataSource = dataSource;
        this.callbacks = callbacks;
    }

    public void updateCallbacks(Callbacks value) {
        callbacks = value;
    }

    public void setDarkTheme(boolean value) {
        if (dark == value) return;
        dark = value;
        updateTheme();
    }

    @Override
    public View createView(Context context) {
        TelegramUiAndroidUtilities.initialize(context);
        root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_LOCALE);
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));

        actionBar = new ActionBar(context);
        actionBar.setOccupyStatusBar(false);
        actionBar.setTitle(context.getString(R.string.tab_messages));
        actionBar.setSubtitle(context.getString(R.string.msg_offline));
        actionBar.setTitleStartInset(72);
        actionBar.setBackButtonImage(0);
        menuDrawable = new MenuDrawable();
        menuDrawable.setRoundCap();
        menuDrawable.setIconColor(Theme.getColor(Theme.key_actionBarDefaultIcon));
        menuDrawable.setBackColor(Theme.getColor(Theme.key_actionBarDefault));
        actionBar.getBackButton().setVisibility(View.VISIBLE);
        actionBar.setBackButtonDrawable(menuDrawable);
        actionBar.getBackButton().setContentDescription(context.getString(R.string.msg_more_options));
        actionBar.setBackButtonOnClickListener(this::showOverflowMenu);

        menu = actionBar.createMenu();
        searchItem = menu.addItemWithWidth(
            ID_SEARCH,
            new TelegramActionBarIconDrawable(TelegramActionBarIconDrawable.SEARCH),
            dp(context, 48),
            context.getString(R.string.msg_search_conversations)
        );
        searchItem.setContentDescription(context.getString(R.string.msg_search_conversations));
        searchItem.setIsSearchField(true);
        searchItem.setSearchFieldHint(context.getString(R.string.msg_search_conversations));
        searchItem.setSearchTextColor(Theme.getColor(Theme.key_actionBarDefaultTitle), false);
        searchItem.setSearchTextColor(Theme.getColor(Theme.key_actionBarDefaultSubtitle), true);
        searchItem.setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
            @Override public void onSearchExpand() {
                searchQuery = "";
                renderRows();
            }

            @Override public void onSearchCollapse() {
                searchQuery = "";
                renderRows();
            }

            @Override public void onTextChanged(android.widget.EditText editText) {
                Editable editable = editText.getText();
                searchQuery = editable == null ? "" : editable.toString();
                renderRows();
            }
        });
        actionBar.setOnSearchFieldVisibilityListener(visible -> {
            if (!visible) searchQuery = "";
        });
        root.addView(actionBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 56)));

        offlineBanner = new TextView(context);
        offlineBanner.setText(context.getString(R.string.msg_offline_banner));
        offlineBanner.setTextSize(13);
        offlineBanner.setGravity(Gravity.CENTER_VERTICAL);
        offlineBanner.setPadding(dp(context, 16), dp(context, 9), dp(context, 16), dp(context, 9));
        offlineBanner.setOnClickListener(v -> {
            if (callbacks != null) callbacks.onOpenDiscovery();
        });
        root.addView(offlineBanner, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout listHost = new FrameLayout(context);
        conversationList = new ListView(context);
        conversationList.setDivider(null);
        conversationList.setDividerHeight(0);
        conversationList.setCacheColorHint(android.graphics.Color.TRANSPARENT);
        conversationList.setVerticalScrollBarEnabled(false);
        conversationList.setItemsCanFocus(false);
        conversationList.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        listAdapter = new DialogsListAdapter();
        conversationList.setAdapter(listAdapter);
        listHost.addView(conversationList, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        emptyView = new LinearLayout(context);
        emptyView.setOrientation(LinearLayout.VERTICAL);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setPadding(dp(context, 28), dp(context, 52), dp(context, 28), dp(context, 52));
        emptyTitle = new TextView(context);
        emptyTitle.setTextSize(17);
        emptyTitle.setGravity(Gravity.CENTER);
        emptyTitle.setTextColor(Theme.getColor(Theme.key_actionBarDefaultTitle));
        emptyView.addView(emptyTitle, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        emptyBody = new TextView(context);
        emptyBody.setText(context.getString(R.string.msg_empty_body));
        emptyBody.setTextSize(14);
        emptyBody.setGravity(Gravity.CENTER);
        emptyBody.setTextColor(Theme.getColor(Theme.key_actionBarDefaultSubtitle));
        emptyView.addView(emptyBody, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        findPeerButton = new Button(context);
        findPeerButton.setText(context.getString(R.string.btn_find_peer));
        findPeerButton.setOnClickListener(v -> {
            if (callbacks != null) callbacks.onOpenDiscovery();
        });
        LinearLayout.LayoutParams findPeerParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        findPeerParams.topMargin = dp(context, 16);
        emptyView.addView(findPeerButton, findPeerParams);
        listHost.addView(emptyView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        conversationList.setEmptyView(emptyView);
        root.addView(listHost, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        subscribe();
        updateTheme();
        renderRows();
        return root;
    }

    private void subscribe() {
        subscriptions.add(dataSource.observeConversations(value -> {
            conversations.clear();
            if (value != null) conversations.addAll(value);
            renderRows();
        }));
        subscriptions.add(dataSource.observeOnline(value -> {
            online = Boolean.TRUE.equals(value);
            updateStatus();
            renderRows();
        }));
        subscriptions.add(dataSource.observeLivePeer(value -> {
            livePeerId = value == null || value.getPeerId() == null ? "" : value.getPeerId();
            livePeerName = value == null || value.getDisplayName() == null ? "" : value.getDisplayName();
            livePeerProfile = value == null ? null : value.getProfile();
            renderRows();
        }));
        subscriptions.add(dataSource.observeUnreadTotal(value -> {
            unreadTotal = value == null ? 0 : Math.max(0, value);
            if (actionBar != null) {
                String description = getContextString(R.string.tab_messages);
                actionBar.setContentDescription(unreadTotal > 0
                    ? description + ", " + unreadTotal : description);
            }
        }));
    }

    private void renderRows() {
        if (listAdapter == null) return;
        String query = normalize(searchQuery);
        filteredConversations.clear();
        for (TelegramUiConversation item : conversations) {
            if (query.isEmpty()
                || normalize(item.getTitle()).contains(query)
                || normalize(item.getPeerId()).contains(query)
                || normalize(item.getPreview()).contains(query)) {
                filteredConversations.add(item);
            }
        }

        Set<String> active = new HashSet<>();
        for (TelegramUiConversation item : conversations) active.add(item.getPeerId());
        ArrayList<String> removed = new ArrayList<>();
        for (String id : profileSubscriptions.keySet()) {
            if (!active.contains(id)) removed.add(id);
        }
        for (String id : removed) {
            TelegramUiDataSource.Subscription subscription = profileSubscriptions.remove(id);
            if (subscription != null) subscription.cancel();
            profiles.remove(id);
        }

        boolean livePeerAlreadyListed = false;
        for (TelegramUiConversation item : conversations) {
            if (livePeerId.equals(item.getPeerId())) {
                livePeerAlreadyListed = true;
                break;
            }
        }
        boolean livePeerMatchesQuery = query.isEmpty()
            || normalize(livePeerName).contains(query)
            || normalize(livePeerId).contains(query);
        showLivePeerRow = online && !TextUtils.isEmpty(livePeerId)
            && !livePeerAlreadyListed && livePeerMatchesQuery;

        emptyTitle.setText(query.isEmpty()
            ? getContextString(R.string.msg_empty_title)
            : getContextString(R.string.msg_search_no_results));
        emptyBody.setVisibility(query.isEmpty() ? View.VISIBLE : View.GONE);
        findPeerButton.setVisibility(query.isEmpty() ? View.VISIBLE : View.GONE);
        offlineBanner.setVisibility(!online && conversations.isEmpty() ? View.VISIBLE : View.GONE);
        listAdapter.notifyDataSetChanged();
    }

    private final class DialogsListAdapter extends BaseAdapter {
        private static final int TYPE_LIVE_PEER = 0;
        private static final int TYPE_CONVERSATION = 1;

        @Override
        public int getCount() {
            return filteredConversations.size() + (showLivePeerRow ? 1 : 0);
        }

        @Override
        public Object getItem(int position) {
            if (showLivePeerRow && position == 0) return null;
            int index = position - (showLivePeerRow ? 1 : 0);
            return filteredConversations.get(index);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public int getViewTypeCount() {
            return 2;
        }

        @Override
        public int getItemViewType(int position) {
            return showLivePeerRow && position == 0 ? TYPE_LIVE_PEER : TYPE_CONVERSATION;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            TelegramConversationCell cell = convertView instanceof TelegramConversationCell
                ? (TelegramConversationCell) convertView
                : new TelegramConversationCell(parent.getContext());

            if (getItemViewType(position) == TYPE_LIVE_PEER) {
                String name = !TextUtils.isEmpty(livePeerProfile == null
                    ? null : livePeerProfile.getDisplayName())
                    ? livePeerProfile.getDisplayName()
                    : (!TextUtils.isEmpty(livePeerName) ? livePeerName : livePeerId);
                cell.bind(
                    name,
                    getContextString(R.string.msg_online),
                    "",
                    0,
                    livePeerProfile == null ? null : livePeerProfile.getPhotoPath(),
                    dark,
                    true
                );
                cell.setOnClickListener(v -> {
                    String peerId = livePeerId;
                    if (callbacks != null && !TextUtils.isEmpty(peerId)) callbacks.onOpenChat(peerId);
                });
            } else {
                int index = position - (showLivePeerRow ? 1 : 0);
                TelegramUiConversation conversation = filteredConversations.get(index);
                ensureProfileSubscription(conversation.getPeerId());
                bindCell(conversation, cell);
                String peerId = conversation.getPeerId();
                cell.setOnClickListener(v -> {
                    if (callbacks != null) callbacks.onOpenChat(peerId);
                });
            }
            return cell;
        }
    }

    private void ensureProfileSubscription(String peerId) {
        if (profileSubscriptions.containsKey(peerId)
            || !profileSubscriptionsInFlight.add(peerId)) return;
        try {
            TelegramUiDataSource.Subscription subscription = dataSource.observePeerProfile(peerId, state -> {
                TelegramUiPeerProfile profile = state == null ? null : state.getProfile();
                if (profile == null) profiles.remove(peerId);
                else profiles.put(peerId, profile);
                if (listAdapter != null) listAdapter.notifyDataSetChanged();
            });
            profileSubscriptions.put(peerId, subscription);
        } finally {
            profileSubscriptionsInFlight.remove(peerId);
        }
    }

    private void bindCell(TelegramUiConversation conversation, TelegramConversationCell cell) {
        TelegramUiPeerProfile profile = profiles.get(conversation.getPeerId());
        String preview = conversation.getPreview() == null ? "" : conversation.getPreview();
        if (conversation.getOutgoing() && !TextUtils.isEmpty(preview)) preview = "✓ " + preview;
        cell.bind(
            conversation.getTitle(),
            preview,
            formatTime(conversation.getTimestamp()),
            conversation.getUnreadCount(),
            profile == null ? null : profile.getPhotoPath(),
            dark,
            conversation.getOnline()
        );
    }

    private String formatTime(long timestamp) {
        if (timestamp <= 0L) return "";
        int flags = DateUtils.isToday(timestamp)
            ? DateUtils.FORMAT_SHOW_TIME
            : DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_ABBREV_MONTH;
        return DateUtils.formatDateTime(root.getContext(), timestamp, flags);
    }

    private void updateStatus() {
        if (actionBar != null) {
            actionBar.setSubtitle(getContextString(online ? R.string.msg_online : R.string.msg_offline));
            actionBar.updateColors();
        }
    }

    private void updateTheme() {
        if (root == null) return;
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        actionBar.updateColors();
        if (menuDrawable != null) {
            menuDrawable.setIconColor(Theme.getColor(Theme.key_actionBarDefaultIcon));
            menuDrawable.setBackColor(Theme.getColor(Theme.key_actionBarDefault));
        }
        offlineBanner.setTextColor(Theme.getColor(Theme.key_actionBarDefaultSubtitle));
        offlineBanner.setBackgroundColor(dark ? 0xff202b36 : 0xfff0f3f5);
        renderRows();
        updateStatus();
    }

    private void showOverflowMenu(View anchor) {
        PopupMenu popup = new PopupMenu(anchor.getContext(), anchor);
        popup.getMenu().add(0, ID_DISCOVERY, 0, getContextString(R.string.discovery_title));
        popup.getMenu().add(0, ID_SETTINGS, 1, getContextString(R.string.settings_title));
        menuDrawable.setRotation(1.0f, true);
        popup.setOnDismissListener(ignored -> menuDrawable.setRotation(0.0f, true));
        popup.setOnMenuItemClickListener(item -> {
            if (callbacks == null) return false;
            if (item.getItemId() == ID_DISCOVERY) {
                callbacks.onOpenDiscovery();
                return true;
            }
            if (item.getItemId() == ID_SETTINGS) {
                callbacks.onOpenSettings();
                return true;
            }
            return false;
        });
        popup.show();
    }

    private String getContextString(int resource) {
        return root == null ? "" : root.getContext().getString(resource);
    }

    private static String normalize(String value) {
        if (value == null) return "";
        return value.trim().toLowerCase(Locale.ROOT)
            .replace('\u064a', '\u06cc')
            .replace('\u0649', '\u06cc')
            .replace('\u0643', '\u06a9');
    }

    private static int dp(Context context, float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    @Override
    public ActionBar getActionBar() {
        return actionBar;
    }

    @Override
    public boolean onBackPressed() {
        if (actionBar != null && actionBar.isSearchFieldVisible()) {
            actionBar.closeSearchField(true);
            searchQuery = "";
            renderRows();
            return true;
        }
        return false;
    }

    @Override
    public void onThemeChanged() {
        updateTheme();
    }

    @Override
    public void onFragmentDestroy() {
        for (TelegramUiDataSource.Subscription subscription : subscriptions) {
            if (subscription != null) subscription.cancel();
        }
        subscriptions.clear();
        for (TelegramUiDataSource.Subscription subscription : profileSubscriptions.values()) {
            if (subscription != null) subscription.cancel();
        }
        profileSubscriptions.clear();
        profiles.clear();
        profileSubscriptionsInFlight.clear();
        livePeerProfile = null;
    }
}
