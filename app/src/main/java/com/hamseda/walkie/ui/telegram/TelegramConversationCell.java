/*
 * Native conversation-list cell following Telegram Android's dialog-cell
 * hierarchy and measurements, populated exclusively from HamSeda's local
 * Room-backed MessagingEngine model.
 */
package com.hamseda.walkie.ui.telegram;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class TelegramConversationCell extends LinearLayout {
    private final FrameLayout avatarFrame;
    private final TextView avatarInitial;
    private final ImageView avatarImage;
    private final TextView nameView;
    private final TextView timeView;
    private final TextView previewView;
    private final TextView unreadView;
    private final View divider;
    private final LinearLayout row;

    public TelegramConversationCell(Context context) {
        super(context);
        setOrientation(VERTICAL);
        setLayoutDirection(View.LAYOUT_DIRECTION_LOCALE);
        setMinimumHeight(dp(72));
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            setForeground(context.getDrawable(android.R.drawable.list_selector_background));
        }

        row = new LinearLayout(context);
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(7), dp(16), dp(7));
        row.setMinimumHeight(dp(72));
        addView(row, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        avatarFrame = new FrameLayout(context);
        avatarInitial = new TextView(context);
        avatarInitial.setGravity(Gravity.CENTER);
        avatarInitial.setTextSize(19f);
        avatarInitial.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        avatarImage = new ImageView(context);
        avatarImage.setScaleType(ImageView.ScaleType.CENTER_CROP);
        avatarImage.setClipToOutline(true);
        FrameLayout.LayoutParams avatarLp = new FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER);
        avatarFrame.addView(avatarInitial, avatarLp);
        avatarFrame.addView(avatarImage, new FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER));
        row.addView(avatarFrame, new LayoutParams(dp(56), dp(56)));

        LinearLayout content = new LinearLayout(context);
        content.setOrientation(VERTICAL);
        content.setGravity(Gravity.CENTER_VERTICAL);
        LayoutParams contentLp = new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        contentLp.leftMargin = dp(12);
        contentLp.rightMargin = dp(1);
        row.addView(content, contentLp);

        LinearLayout titleRow = new LinearLayout(context);
        titleRow.setOrientation(HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        content.addView(titleRow, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        nameView = new TextView(context);
        nameView.setSingleLine(true);
        nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        nameView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        nameView.setIncludeFontPadding(false);
        titleRow.addView(nameView, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));

        timeView = new TextView(context);
        timeView.setSingleLine(true);
        timeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        timeView.setIncludeFontPadding(false);
        LayoutParams timeLp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        timeLp.leftMargin = dp(8);
        titleRow.addView(timeView, timeLp);

        LinearLayout previewRow = new LinearLayout(context);
        previewRow.setOrientation(HORIZONTAL);
        previewRow.setGravity(Gravity.CENTER_VERTICAL);
        LayoutParams previewRowLp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        previewRowLp.topMargin = dp(5);
        content.addView(previewRow, previewRowLp);

        previewView = new TextView(context);
        previewView.setSingleLine(true);
        previewView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        previewView.setIncludeFontPadding(false);
        previewRow.addView(previewView, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));

        unreadView = new TextView(context);
        unreadView.setGravity(Gravity.CENTER);
        unreadView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        unreadView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        unreadView.setTextColor(0xffffffff);
        unreadView.setMinWidth(dp(21));
        unreadView.setPadding(dp(6), 0, dp(6), 0);
        unreadView.setBackground(rounded(0xff3390ec, dp(14)));
        LayoutParams unreadLp = new LayoutParams(LayoutParams.WRAP_CONTENT, dp(21));
        unreadLp.leftMargin = dp(8);
        previewRow.addView(unreadView, unreadLp);

        divider = new View(context);
        divider.setBackgroundColor(0xffe6e8eb);
        LayoutParams dividerLp = new LayoutParams(LayoutParams.MATCH_PARENT, dp(1));
        dividerLp.leftMargin = dp(72);
        addView(divider, dividerLp);
    }

    public void bind(String name, String preview, String time, int unread, String photoPath, boolean dark) {
        bind(name, preview, time, unread, photoPath, dark, false);
    }

    public void bind(String name, String preview, String time, int unread,
                     String photoPath, boolean dark, boolean online) {
        String safeName = name == null || name.trim().isEmpty() ? " " : name.trim();
        nameView.setText(safeName);
        previewView.setText(preview == null ? "" : preview);
        timeView.setText(online ? getContext().getString(com.hamseda.walkie.R.string.msg_online)
            : (time == null ? "" : time));
        unreadView.setText(String.valueOf(Math.min(99, Math.max(0, unread))));
        unreadView.setVisibility(unread > 0 ? View.VISIBLE : View.GONE);

        int title = dark ? 0xfff5f5f5 : 0xff212121;
        int secondary = dark ? 0xff9ba7b2 : 0xff707579;
        int dividerColor = dark ? 0xff293847 : 0xffe6e8eb;
        nameView.setTextColor(title);
        previewView.setTextColor(secondary);
        timeView.setTextColor(unread > 0 || online ? 0xff3390ec : secondary);
        divider.setBackgroundColor(dividerColor);
        setBackgroundColor(dark ? 0xff17212b : 0xffffffff);

        int avatarColor = avatarColor(safeName);
        avatarInitial.setText(safeName.substring(0, 1).toUpperCase());
        avatarInitial.setTextColor(title);
        avatarInitial.setBackground(rounded(avatarColor, dp(28)));
        avatarImage.setBackground(rounded(avatarColor, dp(28)));
        TelegramAvatarLoader.bind(avatarImage, avatarInitial, photoPath, avatarColor);
        setContentDescription(safeName + ", " + (preview == null ? "" : preview));
    }

    private GradientDrawable rounded(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.OVAL);
        drawable.setColor(color);
        return drawable;
    }

    private int avatarColor(String value) {
        int[] colors = {0xffd5e8f7, 0xffdcedd8, 0xffffe0c2, 0xffe6def7, 0xfff7dce5, 0xffd5ece9};
        return colors[Math.abs(value.hashCode()) % colors.length];
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
