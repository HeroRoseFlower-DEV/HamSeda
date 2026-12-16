/*
 * HamSeda native composer adapted from Telegram Android's
 * ChatActivityEnterView interaction model.
 *
 * Upstream reference: Telegram for Android, revision
 * 4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7, GNU GPL v2 or later.
 * The input, IME send action, typing notifications, attach action and send
 * state are implemented as a focused local host. Emoji, bot keyboard, voice
 * recording, stickers and Telegram account services are outside this scope.
 */
package org.telegram.ui.Components;

import android.content.Context;
import android.graphics.Color;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.hamseda.walkie.R;
import org.telegram.ui.ActionBar.Theme;

public final class ChatActivityEnterView extends LinearLayout {
    public interface Listener {
        void onSend(String text);
        void onAttach();
        void onTyping(boolean typing);
    }

    private final EditText messageField;
    private final ImageButton attachButton;
    private final ImageButton sendButton;
    private final TextView sendingLabel;
    private Listener listener;
    private boolean sending;
    private boolean suppressTypingCallback;
    private boolean dark;

    public ChatActivityEnterView(Context context, Listener listener, boolean dark) {
        super(context);
        this.listener = listener;
        this.dark = dark;
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setPadding(dp(6), dp(6), dp(6), dp(6));
        setBackgroundColor(dark ? 0xff212d3b : Color.WHITE);

        attachButton = new ImageButton(context);
        attachButton.setImageResource(android.R.drawable.ic_menu_add);
        attachButton.setScaleType(ImageButton.ScaleType.CENTER);
        attachButton.setContentDescription(context.getString(R.string.msg_attach));
        attachButton.setBackground(Theme.createSelectorDrawable(dark ? 0x332b5278 : 0x223390ec));
        attachButton.setColorFilter(dark ? 0xffd5e5f4 : 0xff4c6475);
        addView(attachButton, new LayoutParams(dp(44), dp(44)));
        attachButton.setOnClickListener(v -> {
            if (!sending && this.listener != null) this.listener.onAttach();
        });

        messageField = new EditText(context);
        messageField.setSingleLine(false);
        messageField.setMaxLines(5);
        messageField.setMinLines(1);
        messageField.setTextSize(16);
        messageField.setImeOptions(EditorInfo.IME_ACTION_SEND);
        messageField.setInputType(android.text.InputType.TYPE_CLASS_TEXT
            | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        messageField.setHint(context.getString(R.string.msg_input_hint));
        messageField.setTextColor(dark ? 0xfff5f5f5 : 0xff212121);
        messageField.setHintTextColor(dark ? 0xff8493a2 : 0xff8a959e);
        messageField.setPadding(dp(12), dp(8), dp(12), dp(8));
        messageField.setBackground(Theme.createSelectorDrawable(dark ? 0x332b5278 : 0x1a3390ec,
            Theme.RIPPLE_MASK_ROUNDRECT_6DP));
        LayoutParams fieldParams = new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        fieldParams.leftMargin = dp(4);
        fieldParams.rightMargin = dp(4);
        addView(messageField, fieldParams);

        sendButton = new ImageButton(context);
        sendButton.setImageResource(android.R.drawable.ic_menu_send);
        sendButton.setScaleType(ImageButton.ScaleType.CENTER);
        sendButton.setContentDescription(context.getString(R.string.msg_send));
        sendButton.setBackground(Theme.createSelectorDrawable(0x223390ec));
        sendButton.setColorFilter(0xff3390ec);
        addView(sendButton, new LayoutParams(dp(44), dp(44)));
        sendButton.setOnClickListener(v -> submit());

        sendingLabel = new TextView(context);
        sendingLabel.setText(context.getString(R.string.msg_attachment_sending));
        sendingLabel.setTextSize(11);
        sendingLabel.setTextColor(dark ? 0xffb4c6d6 : 0xff687982);
        sendingLabel.setVisibility(GONE);

        messageField.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submit();
                return true;
            }
            return false;
        });
        messageField.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (!suppressTypingCallback && ChatActivityEnterView.this.listener != null) {
                    ChatActivityEnterView.this.listener.onTyping(!TextUtils.isEmpty(s));
                }
                updateSendEnabled();
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        updateSendEnabled();
    }

    public void setListener(Listener value) {
        listener = value;
    }

    public String getDraft() {
        return messageField.getText().toString();
    }

    public void clearDraft() {
        suppressTypingCallback = true;
        messageField.setText("");
        suppressTypingCallback = false;
        if (listener != null) listener.onTyping(false);
    }

    public EditText getMessageField() {
        return messageField;
    }

    public void setSending(boolean value) {
        sending = value;
        sendButton.setEnabled(!value && !TextUtils.isEmpty(getDraft().trim()));
        attachButton.setEnabled(!value);
        sendButton.setAlpha(value ? 0.45f : 1f);
        messageField.setEnabled(!value);
    }

    public void setDarkTheme(boolean value) {
        if (dark == value) return;
        dark = value;
        setBackgroundColor(dark ? 0xff212d3b : Color.WHITE);
        messageField.setTextColor(dark ? 0xfff5f5f5 : 0xff212121);
        messageField.setHintTextColor(dark ? 0xff8493a2 : 0xff8a959e);
    }

    private void submit() {
        String text = getDraft().trim();
        if (sending || text.isEmpty() || listener == null) return;
        listener.onSend(text);
    }

    private void updateSendEnabled() {
        sendButton.setEnabled(!sending && !TextUtils.isEmpty(getDraft().trim()));
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
