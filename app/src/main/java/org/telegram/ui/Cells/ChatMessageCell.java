/*
 * HamSeda native chat message renderer adapted to Telegram Android's
 * ChatMessageCell / MessageDrawable presentation contracts.
 *
 * Upstream reference: Telegram for Android, revision
 * 4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7, GNU GPL v2 or later.
 * This focused renderer keeps the text-message bubble, grouped-corner, tail,
 * metadata, reply and reaction presentation used by HamSeda. It deliberately
 * excludes Telegram TL MessageObject, media receiver, account and controller
 * dependencies; the immutable input is TelegramUiMessage from the local bridge.
 */
package org.telegram.ui.Cells;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.hamseda.walkie.R;
import com.hamseda.walkie.telegrambridge.TelegramUiMessage;
import com.hamseda.walkie.telegrambridge.TelegramUiReaction;
import com.hamseda.walkie.ui.telegram.TelegramMessageBubbleDrawable;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public final class ChatMessageCell extends FrameLayout {
    private final LinearLayout content;
    private final TextView replyView;
    private final TextView messageView;
    private final TextView attachmentView;
    private final TextView metadataView;
    private final TextView flagsView;
    private final TextView reactionsView;
    private final float density;

    public ChatMessageCell(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        setClipChildren(false);
        setClipToPadding(false);

        content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(11), dp(7), dp(11), dp(6));
        content.setMinimumWidth(dp(68));
        content.setBackgroundColor(Color.TRANSPARENT);

        replyView = new TextView(context);
        replyView.setTextSize(12);
        replyView.setMaxLines(2);
        replyView.setEllipsize(TextUtils.TruncateAt.END);
        replyView.setPadding(dp(7), dp(4), dp(7), dp(4));
        replyView.setVisibility(GONE);
        content.addView(replyView, new LinearLayout.LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        flagsView = new TextView(context);
        flagsView.setTextSize(10);
        flagsView.setVisibility(GONE);
        content.addView(flagsView, new LinearLayout.LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        attachmentView = new TextView(context);
        attachmentView.setTextSize(14);
        attachmentView.setMaxLines(3);
        attachmentView.setEllipsize(TextUtils.TruncateAt.END);
        attachmentView.setVisibility(GONE);
        content.addView(attachmentView, new LinearLayout.LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        messageView = new TextView(context);
        messageView.setTextSize(16);
        messageView.setIncludeFontPadding(false);
        messageView.setTextIsSelectable(false);
        content.addView(messageView, new LinearLayout.LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        metadataView = new TextView(context);
        metadataView.setTextSize(11);
        metadataView.setGravity(Gravity.RIGHT);
        metadataView.setIncludeFontPadding(false);
        LinearLayout.LayoutParams metaParams = new LinearLayout.LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        metaParams.topMargin = dp(3);
        content.addView(metadataView, metaParams);

        reactionsView = new TextView(context);
        reactionsView.setTextSize(12);
        reactionsView.setPadding(dp(4), dp(3), dp(4), 0);
        reactionsView.setVisibility(GONE);

        FrameLayout.LayoutParams contentParams = new FrameLayout.LayoutParams(
            LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.LEFT);
        addView(content, contentParams);
        FrameLayout.LayoutParams reactionsParams = new FrameLayout.LayoutParams(
            LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.LEFT | Gravity.BOTTOM);
        reactionsParams.bottomMargin = dp(1);
        addView(reactionsView, reactionsParams);
    }

    public void bind(
        TelegramUiMessage message,
        boolean dark,
        boolean firstInGroup,
        boolean lastInGroup,
        int maxBubbleWidth,
        String replyPreview
    ) {
        boolean outgoing = message.getOutgoing();
        int background = outgoing
            ? (dark ? 0xff2b5278 : 0xffe4f2e9)
            : (dark ? 0xff212d3b : 0xffffffff);
        int textColor = dark ? 0xfff5f5f5 : 0xff212121;
        int timeColor = outgoing
            ? (dark ? 0xffb4d8f4 : 0xff628c70)
            : (dark ? 0xff8493a2 : 0xff8a959e);
        int shadowColor = outgoing ? 0x320e7c7b : 0x3216233d;

        Drawable bubble = new TelegramMessageBubbleDrawable(
            outgoing,
            !firstInGroup,
            !lastInGroup,
            lastInGroup,
            background,
            shadowColor,
            density
        );
        content.setBackground(bubble);
        content.setLayoutDirection(View.LAYOUT_DIRECTION_LOCALE);
        FrameLayout.LayoutParams contentParams =
            (FrameLayout.LayoutParams) content.getLayoutParams();
        contentParams.gravity = outgoing ? (Gravity.RIGHT | Gravity.TOP) : (Gravity.LEFT | Gravity.TOP);
        content.setLayoutParams(contentParams);
        FrameLayout.LayoutParams reactionsParams =
            (FrameLayout.LayoutParams) reactionsView.getLayoutParams();
        reactionsParams.gravity = outgoing
            ? (Gravity.RIGHT | Gravity.BOTTOM)
            : (Gravity.LEFT | Gravity.BOTTOM);
        reactionsView.setLayoutParams(reactionsParams);
        reactionsView.setGravity(outgoing ? Gravity.RIGHT : Gravity.LEFT);
        content.setMinimumWidth(dp(68));
        int innerMaxWidth = Math.max(dp(98), maxBubbleWidth - dp(22));
        messageView.setMaxWidth(innerMaxWidth);
        attachmentView.setMaxWidth(innerMaxWidth);
        replyView.setMaxWidth(innerMaxWidth);
        flagsView.setMaxWidth(innerMaxWidth);
        metadataView.setMaxWidth(innerMaxWidth);
        messageView.setTextColor(textColor);
        attachmentView.setTextColor(textColor);
        replyView.setTextColor(dark ? 0xffc4d2df : 0xff406779);
        replyView.setBackgroundColor(dark ? 0x332b5278 : 0x332f8e83);
        metadataView.setTextColor(timeColor);
        flagsView.setTextColor(dark ? 0xff9fb4c8 : 0xff6d7f89);

        String body = message.getText();
        messageView.setText(body == null ? "" : body);
        messageView.setVisibility(TextUtils.isEmpty(body) ? GONE : VISIBLE);

        String attachmentName = message.getAttachmentName();
        if (!TextUtils.isEmpty(attachmentName)) {
            long bytes = message.getAttachmentSizeBytes() == null ? 0L : message.getAttachmentSizeBytes();
            attachmentView.setText("📎  " + attachmentName + "  ·  " + formatSize(bytes));
            attachmentView.setVisibility(VISIBLE);
        } else {
            attachmentView.setVisibility(GONE);
        }

        StringBuilder flags = new StringBuilder();
        if (message.getPinned()) flags.append("📌  ");
        if (message.getStarred()) flags.append("★");
        flagsView.setText(flags.toString());
        flagsView.setVisibility(flags.length() == 0 ? GONE : VISIBLE);

        StringBuilder metadata = new StringBuilder(formatTime(message.getTimestamp()));
        if (outgoing) {
            switch (message.getDeliveryState()) {
                case 0:
                    metadata.append("   ·   ").append(getContext().getString(R.string.msg_state_queued));
                    break;
                case 1:
                    metadata.append("   ✓");
                    break;
                case 2:
                    metadata.append("   ✓✓");
                    break;
                case 3:
                    metadata.append("   ✓✓");
                    metadataView.setTextColor(dark ? 0xff70b7f5 : 0xff3390ec);
                    break;
                case 4:
                    metadata.append("   ·   ").append(getContext().getString(R.string.msg_state_failed));
                    metadataView.setTextColor(0xffd75a5a);
                    break;
                default:
                    break;
            }
        }
        metadataView.setText(metadata.toString());
        if (message.getDeliveryState() != 3 && message.getDeliveryState() != 4) {
            metadataView.setTextColor(timeColor);
        }

        StringBuilder reactions = new StringBuilder();
        List<TelegramUiReaction> reactionList = message.getReactions();
        if (reactionList != null) {
            for (TelegramUiReaction reaction : reactionList) {
                if (reaction.getEmoji() != null && !reaction.getEmoji().isEmpty()) {
                    if (reactions.length() > 0) reactions.append("   ");
                    reactions.append(reaction.getEmoji());
                }
            }
        }
        reactionsView.setText(reactions.toString());
        reactionsView.setTextColor(textColor);
        reactionsView.setBackgroundColor(dark ? 0xff263746 : 0xffe5edf0);
        reactionsView.setVisibility(reactions.length() == 0 ? GONE : VISIBLE);

        String replyId = message.getReplyToMessageId();
        replyView.setVisibility(TextUtils.isEmpty(replyId) ? GONE : VISIBLE);
        if (!TextUtils.isEmpty(replyId)) {
            String preview = TextUtils.isEmpty(replyPreview)
                ? getContext().getString(R.string.msg_reply_unavailable)
                : replyPreview;
            replyView.setText("↪  " + preview);
        }

        setContentDescription((outgoing ? "Sent: " : "Received: ") + body);
        setMinimumHeight(dp(34));
        requestLayout();
    }

    private String formatTime(long timestamp) {
        if (timestamp <= 0L) return "";
        return new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(timestamp));
    }

    private static String formatSize(long bytes) {
        if (bytes >= 1024L * 1024L) return String.format(Locale.ROOT, "%.1f MB", bytes / (1024d * 1024d));
        if (bytes >= 1024L) return String.format(Locale.ROOT, "%.0f KB", bytes / 1024d);
        return bytes + " B";
    }

    private int dp(float value) {
        return Math.round(value * density);
    }
}
