/*
 * Native host that now composes Telegram's migrated ActionBar instead of a
 * parallel hand-built toolbar. HamSeda adds only avatar/typing overlays and
 * navigation callbacks; title/subtitle/menu/back geometry comes from ActionBar.
 */
package com.hamseda.walkie.ui.telegram;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.Menu;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.PopupMenu;
import android.widget.TextView;

import com.hamseda.walkie.R;
import com.hamseda.walkie.telegrambridge.TelegramUiAndroidUtilities;

import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.BackDrawable;
import org.telegram.ui.ActionBar.MenuDrawable;
import org.telegram.ui.ActionBar.Theme;

public final class TelegramActionBarView extends FrameLayout {
    private static final int ID_SEARCH = 2001;
    private final ActionBar actionBar;
    private final BackDrawable backDrawable;
    private final MenuDrawable menuDrawable;
    private final FrameLayout avatarFrame;
    private final ImageView avatarImage;
    private final TextView avatarInitial;
    private final TelegramTypingDotsView typingDotsView;
    private View.OnClickListener discoverListener;
    private View.OnClickListener settingsListener;
    private View.OnClickListener backListener;
    private View.OnClickListener searchListener;

    public TelegramActionBarView(Context context) {
        super(context);
        setLayoutDirection(View.LAYOUT_DIRECTION_LOCALE);
        TelegramUiAndroidUtilities.initialize(context);
        actionBar = new ActionBar(context);
        actionBar.setOccupyStatusBar(false);
        actionBar.setTitleStartInset(72);
        addView(actionBar, new FrameLayout.LayoutParams(
            LayoutParams.MATCH_PARENT, dp(56), Gravity.TOP));

        backDrawable = new BackDrawable(false);
        menuDrawable = new MenuDrawable();
        menuDrawable.setRoundCap();

        avatarFrame = new FrameLayout(context);
        avatarInitial = new TextView(context);
        avatarInitial.setGravity(Gravity.CENTER);
        avatarInitial.setTextSize(17f);
        avatarInitial.setTypeface(android.graphics.Typeface.create(
            "sans-serif-medium", android.graphics.Typeface.NORMAL));
        avatarImage = new ImageView(context);
        avatarImage.setScaleType(ImageView.ScaleType.CENTER_CROP);
        avatarImage.setClipToOutline(true);
        FrameLayout.LayoutParams avatarContent = new FrameLayout.LayoutParams(dp(42), dp(42), Gravity.CENTER);
        avatarFrame.addView(avatarInitial, avatarContent);
        avatarFrame.addView(avatarImage, new FrameLayout.LayoutParams(dp(42), dp(42), Gravity.CENTER));
        FrameLayout.LayoutParams avatarParams = new FrameLayout.LayoutParams(
            dp(42), dp(42), Gravity.START | Gravity.CENTER_VERTICAL);
        avatarParams.setMarginStart(dp(58));
        addView(avatarFrame, avatarParams);

        typingDotsView = new TelegramTypingDotsView(context);
        typingDotsView.setVisibility(GONE);
        addView(typingDotsView, new FrameLayout.LayoutParams(dp(18), dp(18)));
        setMinimumHeight(dp(56));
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
        Theme.setDarkTheme(dark);
        this.discoverListener = discoverListener;
        this.settingsListener = settingsListener;
        this.backListener = backListener;
        this.searchListener = searchListener;

        int surface = Theme.getColor(Theme.key_actionBarDefault);
        int titleColor = Theme.getColor(Theme.key_actionBarDefaultTitle);
        int subtitleColor = subtitleAccent
            ? Theme.getColor(Theme.key_actionBarAccent)
            : Theme.getColor(Theme.key_actionBarDefaultSubtitle);
        actionBar.setTitle(title == null ? "" : title);
        actionBar.setSubtitle(subtitle == null ? "" : subtitle);
        actionBar.setTitleStartInset(showAvatar ? 112 : 72);
        actionBar.setBackgroundColor(surface);
        actionBar.setTitleColor(titleColor);
        actionBar.setSubtitleColor(subtitleColor);
        actionBar.setItemsColor(titleColor, false);
        actionBar.setItemsBackgroundColor(surface, false);

        View back = actionBar.getBackButton();
        back.setVisibility(showBack || showMenu ? VISIBLE : GONE);
        if (showMenu) {
            menuDrawable.setIconColor(titleColor);
            menuDrawable.setBackColor(surface);
            actionBar.setBackButtonDrawable(menuDrawable);
            back.setContentDescription(getContext().getString(R.string.msg_more_options));
            actionBar.setBackButtonOnClickListener(this::showOverflowMenu);
        } else {
            backDrawable.setColor(titleColor);
            backDrawable.setRotatedColor(subtitleColor);
            backDrawable.setArrowRotation(getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? 180 : 0);
            actionBar.setBackButtonDrawable(backDrawable);
            back.setContentDescription("Back");
            actionBar.setBackButtonOnClickListener(v -> {
                if (this.backListener != null) this.backListener.onClick(v);
            });
        }

        ActionBarMenu menu = actionBar.createMenu();
        menu.clearItems();
        if (showSearch) {
            menu.addItem(ID_SEARCH, new TelegramActionBarIconDrawable(
                TelegramActionBarIconDrawable.SEARCH))
                .setContentDescription(getContext().getString(R.string.msg_search_conversations));
        }
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override public void onItemClick(int id) {
                if (id == ID_SEARCH && TelegramActionBarView.this.searchListener != null) {
                    TelegramActionBarView.this.searchListener.onClick(actionBar);
                }
            }
        });

        avatarFrame.setVisibility(showAvatar ? VISIBLE : GONE);
        if (showAvatar) {
            GradientDrawable placeholder = new GradientDrawable();
            placeholder.setShape(GradientDrawable.OVAL);
            placeholder.setColor(avatarColor(title));
            avatarInitial.setText(firstCharacter(title));
            avatarInitial.setTextColor(titleColor);
            avatarInitial.setBackground(placeholder);
            avatarImage.setBackground(placeholder);
            TelegramAvatarLoader.bind(avatarImage, avatarInitial, avatarPath, avatarColor(title));
        }
        typingDotsView.setActive(typing, subtitleColor);
        updateTypingDotsPosition();
        actionBar.updateColors();
        setBackgroundColor(surface);
        setElevation(dp(2));
    }

    private void updateTypingDotsPosition() {
        if (actionBar.getSubtitleTextView() == null) return;
        actionBar.getSubtitleTextView().post(() -> {
            if (typingDotsView.getVisibility() != VISIBLE) return;
            int inset = dp(actionBar.getTitleStartInset());
            int textWidth = actionBar.getSubtitleTextView().getTextWidth();
            boolean rtl = getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
            float x = rtl
                ? getWidth() - inset - textWidth - dp(22)
                : inset + textWidth + dp(5);
            typingDotsView.setX(Math.max(0, x));
            typingDotsView.setY(dp(34));
        });
    }

    private void showOverflowMenu(View anchor) {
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
}
