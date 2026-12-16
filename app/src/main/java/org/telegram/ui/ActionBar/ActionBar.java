/*
 * Adapted ActionBar based on Telegram for Android.
 * Upstream revision: 4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7
 * Copyright Nikolai Kudashov, 2013-2018. GNU GPL v2 or later.
 *
 * HamSeda adaptation: retains the core title/subtitle, back-button, menu,
 * search-visibility and theme-host contracts. Account, fragment, blur,
 * avatar/media, holiday-effect and navigation-layout services are excluded.
 */
package org.telegram.ui.ActionBar;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.ImageView;


public class ActionBar extends FrameLayout implements ActionBarMenu.Host, Theme.Colorable {
    public static class ActionBarMenuOnItemClick {
        public void onItemClick(int id) {}
        public boolean canOpenMenu() { return true; }
    }

    private final Theme.ResourcesProvider resourcesProvider;
    private final ImageView backButtonImageView;
    private final BackDrawable backButtonDrawable;
    private final SimpleTextView titleTextView;
    private SimpleTextView subtitleTextView;
    private ActionBarMenu menu;
    private ActionBarMenuOnItemClick menuClickListener;
    private View.OnClickListener backClickListener;
    private OnSearchFieldVisibilityListener searchVisibilityListener;
    private CharSequence title;
    private CharSequence subtitle;
    private boolean occupyStatusBar = true;
    private boolean searchFieldVisible;
    private boolean centeredTitle;
    private int statusBarInset;
    private int customTitleColor;
    private int customSubtitleColor;
    private int itemsBackgroundColor;
    private int itemsColor;
    private int titleStartInset = 72;

    public interface OnSearchFieldVisibilityListener {
        void onSearchFieldVisibilityChanged(boolean visible);
    }

    public ActionBar(Context context) {
        this(context, null);
    }

    public ActionBar(Context context, Theme.ResourcesProvider resourcesProvider) {
        super(context);
        this.resourcesProvider = resourcesProvider;
        setClipChildren(false);
        setClipToPadding(false);
        setBackgroundColor(color(Theme.key_actionBarDefault));

        backButtonDrawable = new BackDrawable(false);
        backButtonDrawable.setColor(itemsColor != 0 ? itemsColor : color(Theme.key_actionBarDefaultIcon));
        backButtonImageView = new ImageView(context);
        backButtonImageView.setScaleType(ImageView.ScaleType.CENTER);
        backButtonImageView.setImageDrawable(backButtonDrawable);
        backButtonImageView.setContentDescription("Back");
        backButtonImageView.setBackground(Theme.createSelectorDrawable(
            color(Theme.key_dialogButtonSelector), Theme.RIPPLE_MASK_CIRCLE_20DP));
        backButtonImageView.setOnClickListener(v -> {
            if (backClickListener != null) backClickListener.onClick(v);
        });
        addView(backButtonImageView, new FrameLayout.LayoutParams(dp(56), dp(56), Gravity.LEFT | Gravity.CENTER_VERTICAL));

        titleTextView = new SimpleTextView(context);
        titleTextView.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        titleTextView.setTextSize(20);
        titleTextView.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        titleTextView.setPadding(0, dp(4), 0, dp(4));
        titleTextView.setTextColor(color(Theme.key_actionBarDefaultTitle));
        addView(titleTextView, new FrameLayout.LayoutParams(
            LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.LEFT | Gravity.CENTER_VERTICAL));

        updateTitleBounds();
        setMinimumHeight(dp(56));
        if (Build.VERSION.SDK_INT >= 20) {
            setOnApplyWindowInsetsListener((view, insets) -> {
                statusBarInset = occupyStatusBar ? insets.getSystemWindowInsetTop() : 0;
                updateTopInset();
                return insets;
            });
        }
    }

    private int color(int key) {
        return Theme.getColor(key, resourcesProvider);
    }

    private void updateTopInset() {
        setPadding(getPaddingLeft(), statusBarInset, getPaddingRight(), getPaddingBottom());
        requestLayout();
    }

    private void updateTitleBounds() {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) titleTextView.getLayoutParams();
        lp.leftMargin = dp(titleStartInset);
        lp.rightMargin = menu == null ? dp(16) : menu.getMeasuredWidth() + dp(8);
        lp.gravity = (centeredTitle ? Gravity.CENTER_HORIZONTAL : Gravity.LEFT) | Gravity.CENTER_VERTICAL;
        titleTextView.setLayoutParams(lp);
    }

    private void ensureSubtitle() {
        if (subtitleTextView != null) return;
        subtitleTextView = new SimpleTextView(getContext());
        subtitleTextView.setGravity(centeredTitle ? Gravity.CENTER : Gravity.LEFT | Gravity.CENTER_VERTICAL);
        subtitleTextView.setTextSize(14);
        subtitleTextView.setTextColor(customSubtitleColor != 0 ? customSubtitleColor : color(Theme.key_actionBarDefaultSubtitle));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
            (centeredTitle ? Gravity.CENTER_HORIZONTAL : Gravity.LEFT) | Gravity.CENTER_VERTICAL);
        lp.leftMargin = dp(72);
        lp.topMargin = dp(19);
        lp.bottomMargin = dp(2);
        addView(subtitleTextView, lp);
        titleTextView.setPadding(0, 0, 0, dp(20));
        updateTitleBounds();
    }

    public void setTitle(CharSequence value) {
        title = value;
        titleTextView.setText(value);
        titleTextView.setVisibility(searchFieldVisible ? GONE : (value == null ? INVISIBLE : VISIBLE));
    }

    public String getTitle() {
        return title == null ? null : title.toString();
    }

    public void setSubtitle(CharSequence value) {
        subtitle = value;
        if (value != null && subtitleTextView == null) ensureSubtitle();
        if (subtitleTextView != null) {
            subtitleTextView.setText(value);
            subtitleTextView.setVisibility(value == null || value.length() == 0 || searchFieldVisible ? GONE : VISIBLE);
        }
    }

    public String getSubtitle() {
        return subtitle == null ? null : subtitle.toString();
    }

    public SimpleTextView getTitleTextView() {
        return titleTextView;
    }

    public SimpleTextView getSubtitleTextView() {
        return subtitleTextView;
    }

    public ImageView getBackButton() {
        return backButtonImageView;
    }

    public void setBackButtonImage(int resource) {
        if (resource == 0) {
            backButtonImageView.setVisibility(GONE);
        } else {
            backButtonImageView.setVisibility(VISIBLE);
            backButtonImageView.setImageResource(resource);
        }
    }

    public void setBackButtonDrawable(Drawable drawable) {
        backButtonImageView.setImageDrawable(drawable);
    }

    public void setBackButtonOnClickListener(View.OnClickListener listener) {
        backClickListener = listener;
    }

    public ActionBarMenu createMenu() {
        if (menu != null) return menu;
        menu = new ActionBarMenu(getContext(), this);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT, Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        addView(menu, lp);
        updateTitleBounds();
        return menu;
    }

    public ActionBarMenu getMenu() {
        return menu;
    }

    public void setActionBarMenuOnItemClick(ActionBarMenuOnItemClick listener) {
        menuClickListener = listener;
    }

    public ActionBarMenuOnItemClick getActionBarMenuOnItemClick() {
        return menuClickListener;
    }

    @Override
    public void onItemClick(int id) {
        if (menuClickListener != null && menuClickListener.canOpenMenu()) {
            menuClickListener.onItemClick(id);
        }
    }

    @Override
    public boolean canOpenMenu() {
        return menuClickListener == null || menuClickListener.canOpenMenu();
    }

    @Override
    public int getItemBackgroundColor(boolean actionMode) {
        return itemsBackgroundColor != 0 ? itemsBackgroundColor
            : color(actionMode ? Theme.key_actionBarActionModeDefault : Theme.key_actionBarDefault);
    }

    @Override
    public int getItemIconColor(boolean actionMode) {
        return itemsColor != 0 ? itemsColor : color(Theme.key_actionBarDefaultIcon);
    }

    @Override
    public void checkMenuItemsWidth() {
        updateTitleBounds();
    }

    @Override
    public void onSearchFieldVisibilityChanged(boolean visible) {
        searchFieldVisible = visible;
        titleTextView.setVisibility(visible ? GONE : (title == null ? INVISIBLE : VISIBLE));
        if (subtitleTextView != null) {
            subtitleTextView.setVisibility(visible || subtitle == null || subtitle.length() == 0 ? GONE : VISIBLE);
        }
        if (searchVisibilityListener != null) searchVisibilityListener.onSearchFieldVisibilityChanged(visible);
        requestLayout();
    }

    public void setOnSearchFieldVisibilityListener(OnSearchFieldVisibilityListener listener) {
        searchVisibilityListener = listener;
    }

    public boolean isSearchFieldVisible() {
        return searchFieldVisible;
    }

    public void openSearchField(boolean showKeyboard) {
        if (menu != null) menu.openSearchField(true, showKeyboard, "", true);
    }

    public void openSearchField(String text, boolean showKeyboard) {
        if (menu != null) menu.openSearchField(true, showKeyboard, text, true);
    }

    public void closeSearchField() {
        closeSearchField(true);
    }

    public void closeSearchField(boolean closeKeyboard) {
        if (menu != null) menu.closeSearchField(closeKeyboard);
        else onSearchFieldVisibilityChanged(false);
    }

    public void setSearchFieldText(String text) {
        if (menu != null) menu.setSearchFieldText(text);
    }

    public void setSearchTextColor(int color, boolean placeholder) {
        if (menu != null) menu.setSearchTextColor(color, placeholder);
    }

    public void setSearchCursorColor(int color) {
        if (menu != null) menu.setSearchCursorColor(color);
    }

    public void setPopupItemsColor(int color, boolean icon) {
        if (menu != null) menu.setPopupItemsColor(color, icon);
    }

    public void setPopupItemsSelectorColor(int color) {
        if (menu != null) menu.setPopupItemsSelectorColor(color);
    }

    public void setPopupBackgroundColor(int color) {
        if (menu != null) menu.redrawPopup(color);
    }

    public void setTitleColor(int color) {
        customTitleColor = color;
        titleTextView.setTextColor(color);
    }

    public void setSubtitleColor(int color) {
        customSubtitleColor = color;
        if (subtitleTextView != null) subtitleTextView.setTextColor(color);
    }

    public void setTitleStartInset(int valueDp) {
        titleStartInset = Math.max(56, valueDp);
        updateTitleBounds();
        if (subtitleTextView != null) {
            FrameLayout.LayoutParams subtitleParams =
                (FrameLayout.LayoutParams) subtitleTextView.getLayoutParams();
            subtitleParams.leftMargin = dp(titleStartInset);
            subtitleTextView.setLayoutParams(subtitleParams);
        }
        requestLayout();
    }

    public int getTitleStartInset() {
        return titleStartInset;
    }

    public void centerTitle() {
        centeredTitle = true;
        titleTextView.setGravity(Gravity.CENTER);
        if (subtitleTextView != null) subtitleTextView.setGravity(Gravity.CENTER);
        updateTitleBounds();
    }

    public void setOccupyStatusBar(boolean value) {
        occupyStatusBar = value;
        if (!value) statusBarInset = 0;
        requestApplyInsetsCompat();
        updateTopInset();
    }

    public boolean getOccupyStatusBar() {
        return occupyStatusBar;
    }

    private void requestApplyInsetsCompat() {
        if (Build.VERSION.SDK_INT >= 20) requestApplyInsets();
    }

    public void setItemsColor(int color, boolean isActionMode) {
        if (isActionMode) return;
        itemsColor = color;
        if (menu != null) menu.updateItemsColor();
        backButtonDrawable.setColor(color);
        invalidate();
    }

    public void setItemsBackgroundColor(int color, boolean isActionMode) {
        if (isActionMode) return;
        itemsBackgroundColor = color;
        if (menu != null) menu.updateItemsBackgroundColor();
    }

    public void onMenuButtonPressed() {
        if (menu != null && canOpenMenu()) menu.onMenuButtonPressed();
    }

    @Override
    public void updateColors() {
        setBackgroundColor(color(Theme.key_actionBarDefault));
        titleTextView.setTextColor(customTitleColor != 0 ? customTitleColor : color(Theme.key_actionBarDefaultTitle));
        if (subtitleTextView != null) {
            subtitleTextView.setTextColor(customSubtitleColor != 0 ? customSubtitleColor : color(Theme.key_actionBarDefaultSubtitle));
        }
        backButtonDrawable.setColor(color(Theme.key_actionBarDefaultIcon));
        backButtonImageView.invalidate();
        if (menu != null) {
            menu.updateItemsBackgroundColor();
            menu.updateItemsColor();
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int desiredHeight = dp(56) + getPaddingTop() + getPaddingBottom();
        int height = resolveSize(desiredHeight, heightMeasureSpec);
        int width = MeasureSpec.getSize(widthMeasureSpec);
        int childWidth = Math.max(0, width - getPaddingLeft() - getPaddingRight());
        int childHeight = Math.max(0, height - getPaddingTop() - getPaddingBottom());
        int childWidthSpec = MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.AT_MOST);
        int childHeightSpec = MeasureSpec.makeMeasureSpec(childHeight, MeasureSpec.AT_MOST);
        measureChild(backButtonImageView, childWidthSpec, childHeightSpec);
        measureChild(titleTextView, childWidthSpec, childHeightSpec);
        if (subtitleTextView != null) measureChild(subtitleTextView, childWidthSpec, childHeightSpec);
        if (menu != null) measureChild(menu, childWidthSpec, childHeightSpec);
        setMeasuredDimension(resolveSize(width, widthMeasureSpec), height);
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        int width = right - left;
        int contentTop = getPaddingTop();
        int contentBottom = bottom - top - getPaddingBottom();
        int centerY = contentTop + (contentBottom - contentTop) / 2;
        int backLeft = getLayoutDirection() == LAYOUT_DIRECTION_RTL ? width - dp(56) : 0;
        backButtonImageView.layout(backLeft, centerY - dp(28), backLeft + dp(56), centerY + dp(28));
        int menuWidth = menu == null ? 0 : menu.getMeasuredWidth();
        if (menu != null) {
            int menuLeft = getLayoutDirection() == LAYOUT_DIRECTION_RTL ? 0 : width - menuWidth;
            menu.layout(menuLeft, contentTop, menuLeft + menuWidth, contentBottom);
        }
        int titleLeft = getLayoutDirection() == LAYOUT_DIRECTION_RTL ? menuWidth + dp(8) : dp(titleStartInset);
        int titleRight = getLayoutDirection() == LAYOUT_DIRECTION_RTL ? width - dp(titleStartInset) : width - menuWidth - dp(8);
        int titleWidth = Math.max(0, titleRight - titleLeft);
        int titleHeight = titleTextView.getMeasuredHeight();
        int titleTop = subtitleTextView == null ? centerY - titleHeight / 2 : centerY - dp(19);
        titleTextView.layout(titleLeft, titleTop, titleLeft + titleWidth, titleTop + titleHeight);
        if (subtitleTextView != null) {
            int subHeight = subtitleTextView.getMeasuredHeight();
            int subTop = centerY + dp(2);
            subtitleTextView.layout(titleLeft, subTop, titleLeft + titleWidth, subTop + subHeight);
        }
    }

    @Override
    public void onViewAdded(View child) {
        super.onViewAdded(child);
        if (child == menu) updateTitleBounds();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        requestLayout();
    }
}
