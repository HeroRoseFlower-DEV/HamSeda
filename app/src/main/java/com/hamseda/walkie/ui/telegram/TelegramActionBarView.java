/*
 * Native Android action bar host for HamSeda. The navigation Drawable is the
 * upstream Telegram BackDrawable; HamSeda supplies text, colors and callbacks.
 */
package com.hamseda.walkie.ui.telegram;

import com.hamseda.walkie.R;
import com.hamseda.walkie.telegrambridge.TelegramUiAndroidUtilities;
import org.telegram.ui.ActionBar.BackDrawable;
import org.telegram.ui.ActionBar.MenuDrawable;
import org.telegram.ui.ActionBar.Theme;
import com.hamseda.walkie.ui.telegram.TelegramTypingDotsView;
import android.text.TextUtils;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.Menu;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.PopupMenu;

public final class TelegramActionBarView extends LinearLayout {
    private final ImageView backButton;
    private final BackDrawable backDrawable;
    private final MenuDrawable menuDrawable;
    private final FrameLayout avatarFrame;
    private final ImageView avatarImage;
    private final TextView avatarInitial;
    private final TextView titleView;
    private final TextView subtitleView;
    private final TelegramTypingDotsView typingDotsView;
    private final SearchIconView searchButton;
    private String currentAvatarPath;

    public TelegramActionBarView(Context context) {
        super(context);
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setLayoutDirection(View.LAYOUT_DIRECTION_LOCALE);
        setMinimumHeight(dp(56));
        setPadding(dp(4), 0, dp(8), 0);
        setElevation(dp(2));

        TelegramUiAndroidUtilities.initialize(context);
        backDrawable = new BackDrawable(false);
        menuDrawable = new MenuDrawable();
        menuDrawable.setRoundCap();
        backButton = new ImageView(context);
        backButton.setScaleType(ImageView.ScaleType.CENTER);
        backButton.setImageDrawable(backDrawable);
        backButton.setContentDescription("Back");
        addView(backButton, new LayoutParams(dp(48), dp(48)));

        avatarFrame = new FrameLayout(context);
        avatarInitial = new TextView(context);
        avatarInitial.setGravity(Gravity.CENTER);
        avatarInitial.setTextSize(17f);
        avatarInitial.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        avatarImage = new ImageView(context);
        avatarImage.setScaleType(ImageView.ScaleType.CENTER_CROP);
        avatarImage.setClipToOutline(true);
        FrameLayout.LayoutParams avatarLp = new FrameLayout.LayoutParams(dp(42), dp(42), Gravity.CENTER);
        avatarFrame.addView(avatarInitial, avatarLp);
        avatarFrame.addView(avatarImage, new FrameLayout.LayoutParams(dp(42), dp(42), Gravity.CENTER));
        LayoutParams avatarRowLp = new LayoutParams(dp(46), dp(46));
        avatarRowLp.setMargins(dp(2), 0, dp(10), 0);
        addView(avatarFrame, avatarRowLp);

        LinearLayout textColumn = new LinearLayout(context);
        textColumn.setOrientation(VERTICAL);
        textColumn.setGravity(Gravity.CENTER_VERTICAL);
        titleView = new TextView(context);
        titleView.setSingleLine(true);
        titleView.setTextSize(16f);
        titleView.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        titleView.setIncludeFontPadding(false);
        LinearLayout subtitleRow = new LinearLayout(context);
        subtitleRow.setOrientation(HORIZONTAL);
        subtitleRow.setGravity(Gravity.CENTER_VERTICAL);
        subtitleRow.setLayoutDirection(View.LAYOUT_DIRECTION_LOCALE);
        subtitleView = new TextView(context);
        subtitleView.setSingleLine(true);
        subtitleView.setEllipsize(TextUtils.TruncateAt.END);
        subtitleView.setTextSize(13f);
        subtitleView.setIncludeFontPadding(false);
        typingDotsView = new TelegramTypingDotsView(context);
        typingDotsView.setVisibility(View.GONE);
        subtitleRow.addView(subtitleView, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        subtitleRow.addView(typingDotsView, new LayoutParams(dp(18), dp(18)));
        LayoutParams textLp = new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        addView(textColumn, textLp);
        textColumn.addView(titleView, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        LayoutParams subLp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(3);
        textColumn.addView(subtitleRow, subLp);

        searchButton = new SearchIconView(context);
        LayoutParams searchLp = new LayoutParams(dp(44), dp(48));
        searchLp.leftMargin = dp(4);
        addView(searchButton, searchLp);
        bind("", "", false, false, false, false, false, false, false, null, null, null, null, null);
    }

    public void bind(
        String title,
        String subtitle,
        boolean dark,
        boolean subtitleAccent,
        boolean typing,
        boolean showBack,
        boolean showMenu,
        boolean showSearch,
        boolean showAvatar,
        String avatarPath,
        View.OnClickListener discoverListener,
        View.OnClickListener settingsListener,
        View.OnClickListener backListener,
        View.OnClickListener searchListener
    ) {
        int surface = Theme.getColor(Theme.key_actionBarDefault);
        int titleColor = Theme.getColor(Theme.key_actionBarDefaultTitle);
        int secondaryColor = Theme.getColor(Theme.key_actionBarDefaultSubtitle);
        int accentColor = Theme.getColor(Theme.key_actionBarAccent);
        setBackgroundColor(surface);
        titleView.setText(title == null ? "" : title);
        String subtitleText = subtitle == null ? "" : subtitle;
        if (typing) {
            subtitleText = subtitleText.replaceAll("[.…]+\\s*$", "");
        }
        subtitleView.setText(subtitleText);
        titleView.setTextColor(titleColor);
        subtitleView.setTextColor(subtitleAccent ? accentColor : secondaryColor);
        typingDotsView.setActive(typing, accentColor);

        backButton.setVisibility(showBack || showMenu ? View.VISIBLE : View.GONE);
        backDrawable.setColor(titleColor);
        backDrawable.setRotatedColor(secondaryColor);
        backDrawable.setArrowRotation(getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? 180 : 0);
        if (showMenu) {
            backButton.setImageDrawable(menuDrawable);
            backButton.setContentDescription(getContext().getString(R.string.msg_more_options));
            menuDrawable.setIconColor(titleColor);
            menuDrawable.setBackColor(surface);
            backButton.setOnClickListener(v -> showOverflowMenu(v, discoverListener, settingsListener));
            backButton.invalidate();
        } else {
            backButton.setImageDrawable(backDrawable);
            backButton.setContentDescription("Back");
            backButton.setOnClickListener(backListener);
        }

        avatarFrame.setVisibility(showAvatar ? View.VISIBLE : View.GONE);
        if (showAvatar) {
            avatarInitial.setText(firstCharacter(title));
            avatarInitial.setTextColor(titleColor);
            GradientDrawable placeholder = new GradientDrawable();
            placeholder.setShape(GradientDrawable.OVAL);
            placeholder.setColor(avatarColor(title));
            avatarInitial.setBackground(placeholder);
            avatarImage.setBackground(placeholder);
            if (avatarPath == null ? currentAvatarPath != null : !avatarPath.equals(currentAvatarPath)) {
                currentAvatarPath = avatarPath;
            }
            TelegramAvatarLoader.bind(avatarImage, avatarInitial, avatarPath, avatarColor(title));
        }
        searchButton.setVisibility(showSearch ? View.VISIBLE : View.GONE);
        searchButton.setColor(titleColor);
        searchButton.setContentDescription("Search");
        searchButton.setOnClickListener(searchListener);
    }

    private void showOverflowMenu(
        View anchor,
        View.OnClickListener discoverListener,
        View.OnClickListener settingsListener
    ) {
        PopupMenu popup = new PopupMenu(getContext(), anchor);
        popup.getMenu().add(Menu.NONE, 1, 0, getContext().getString(R.string.discovery_title));
        popup.getMenu().add(Menu.NONE, 2, 1, getContext().getString(R.string.settings_title));

        menuDrawable.setRotation(1.0f, true);
        popup.setOnDismissListener(ignored -> menuDrawable.setRotation(0.0f, true));
        popup.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1 && discoverListener != null) {
                discoverListener.onClick(anchor);
                return true;
            }
            if (item.getItemId() == 2 && settingsListener != null) {
                settingsListener.onClick(anchor);
                return true;
            }
            return false;
        });
        popup.show();
    }

    private static String firstCharacter(String value) {
        if (value == null || value.trim().isEmpty()) return "•";
        return value.trim().substring(0, 1).toUpperCase();
    }

    private static int avatarColor(String value) {
        int[] colors = {0xffd5e8f7, 0xffdcedd8, 0xffffe0c2, 0xffe6def7, 0xfff7dce5, 0xffd5ece9};
        int index = Math.abs(value == null ? 0 : value.hashCode()) % colors.length;
        return colors[index];
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static final class SearchIconView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float density;
        private int color = 0xff212121;

        SearchIconView(Context context) {
            super(context);
            density = context.getResources().getDisplayMetrics().density;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2f * density);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        void setColor(int value) { color = value; invalidate(); }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            paint.setColor(color);
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            canvas.drawCircle(cx - 2f * density, cy - 2f * density, 7f * density, paint);
            Path handle = new Path();
            handle.moveTo(cx + 3f * density, cy + 3f * density);
            handle.lineTo(cx + 9f * density, cy + 9f * density);
            canvas.drawPath(handle, paint);
        }
    }
}
