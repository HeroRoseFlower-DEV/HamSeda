/*
 * Adapted ActionBarMenuItem based on Telegram for Android.
 * Upstream revision: 4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7
 * Copyright Nikolai Kudashov, 2013-2018. GNU GPL v2 or later.
 *
 * The menu-button, submenu, icon/text and search-field contracts are retained.
 * Telegram account, reaction, animated-media, message-filter and blur services
 * are intentionally excluded; operations are dispatched to the HamSeda host.
 */
package org.telegram.ui.ActionBar;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;

import java.util.ArrayList;
import java.util.List;

public class ActionBarMenuItem extends FrameLayout {
    public interface ActionBarMenuItemSearchListener {
        default boolean canCollapseSearch() { return true; }
        default void onPreToggleSearch() {}
        default void onSearchExpand() {}
        default void onSearchCollapse() {}
        default void onTextChanged(EditText editText) {}
        default void onSearchPressed(EditText editText) {}
    }

    private final ActionBarMenu parentMenu;
    private final ImageView iconView;
    private final TextView textView;
    private final List<SubItem> subItems = new ArrayList<>();
    private final Theme.ResourcesProvider resourcesProvider;
    private EditText searchField;
    private ActionBarPopupWindow.ActionBarPopupWindowLayout popupLayout;
    private ActionBarPopupWindow popupWindow;
    private ActionBarMenuItemSearchListener searchListener;
    private boolean searchFieldItem;
    private boolean searchVisible;
    private boolean overrideMenuClick;
    private boolean allowCloseAnimation = true;
    private int iconColor;
    private int backgroundColor;
    private int menuXOffset;
    private int menuYOffset;

    public ActionBarMenuItem(Context context, ActionBarMenu parentMenu,
                             int backgroundColor, int iconColor, boolean textItem,
                             Theme.ResourcesProvider resourcesProvider) {
        super(context);
        this.parentMenu = parentMenu;
        this.backgroundColor = backgroundColor;
        this.iconColor = iconColor;
        this.resourcesProvider = resourcesProvider;

        setClickable(true);
        setFocusable(true);
        setBackground(Theme.createSelectorDrawable(backgroundColor));
        setClipToPadding(false);

        iconView = new ImageView(context);
        iconView.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iconView.setColorFilter(iconColor, PorterDuff.Mode.SRC_IN);
        LayoutParams iconParams = new LayoutParams(dp(24), dp(24), Gravity.CENTER);
        addView(iconView, iconParams);

        textView = new TextView(context);
        textView.setGravity(Gravity.CENTER);
        textView.setSingleLine(true);
        textView.setTextSize(14);
        textView.setTextColor(iconColor);
        textView.setVisibility(textItem ? VISIBLE : GONE);
        iconView.setVisibility(textItem ? GONE : VISIBLE);
        LayoutParams textParams = new LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT);
        textParams.leftMargin = dp(12);
        textParams.rightMargin = dp(12);
        addView(textView, textParams);
        setMinimumWidth(textItem ? dp(48) : dp(48));
    }

    public void setIconColor(int color) {
        iconColor = color;
        iconView.setColorFilter(color, PorterDuff.Mode.SRC_IN);
        textView.setTextColor(color);
        if (searchField != null) {
            searchField.setTextColor(color);
        }
    }

    public void setBackgroundColorCompat(int color) {
        backgroundColor = color;
        setBackground(Theme.createSelectorDrawable(color));
    }

    public void setIcon(Drawable drawable) {
        iconView.setImageDrawable(drawable);
        iconView.setVisibility(drawable == null ? GONE : VISIBLE);
    }

    public void setIcon(int resourceId) {
        if (resourceId == 0) {
            setIcon((Drawable) null);
        } else {
            iconView.setImageResource(resourceId);
            iconView.setVisibility(VISIBLE);
        }
    }

    public void setText(CharSequence text) {
        textView.setText(text);
        textView.setVisibility(TextUtils.isEmpty(text) ? GONE : VISIBLE);
        iconView.setVisibility(TextUtils.isEmpty(text) ? VISIBLE : GONE);
    }

    public ImageView getIconView() {
        return iconView;
    }

    public TextView getTextView() {
        return textView;
    }

    public View getContentView() {
        return this;
    }

    public void setOverrideMenuClick(boolean value) {
        overrideMenuClick = value;
    }

    public boolean isOverrideMenuClick() {
        return overrideMenuClick;
    }

    public void setAllowCloseAnimation(boolean value) {
        allowCloseAnimation = value;
    }

    public boolean isAllowCloseAnimation() {
        return allowCloseAnimation;
    }

    public void setTransitionOffset(float offset) {
        setTranslationX(offset);
    }

    public boolean hasSubMenu() {
        return !subItems.isEmpty();
    }

    public ActionBarPopupWindow.ActionBarPopupWindowLayout getPopupLayout() {
        return popupLayout;
    }

    public void addSubItem(int id, int icon, CharSequence text) {
        addSubItem(id, icon, text, true);
    }

    public void addSubItem(int id, int icon, CharSequence text, boolean dismiss) {
        SubItem item = new SubItem(id, icon, text, dismiss);
        subItems.add(item);
    }

    public View addSubItem(int id, View view) {
        if (view == null) return null;
        ensurePopupLayout();
        view.setTag(id);
        popupLayout.addView(view);
        return view;
    }

    public View addDivider(int color) {
        ensurePopupLayout();
        View divider = new View(getContext());
        divider.setBackgroundColor(color);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        params.topMargin = dp(4);
        params.bottomMargin = dp(4);
        popupLayout.addView(divider, params);
        return divider;
    }

    public View addGap() {
        ensurePopupLayout();
        View gap = new View(getContext());
        popupLayout.addView(gap, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(6)));
        return gap;
    }

    private void ensurePopupLayout() {
        if (popupLayout != null) return;
        popupLayout = new ActionBarPopupWindow.ActionBarPopupWindowLayout(
            getContext(), resourcesProvider);
        popupLayout.setFitItems(true);
        for (SubItem item : subItems) {
            addSubItemView(item);
        }
    }

    private void addSubItemView(SubItem item) {
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumWidth(dp(196));
        row.setPadding(dp(14), dp(10), dp(16), dp(10));
        row.setBackground(Theme.createSelectorDrawable(
            Theme.getColor(Theme.key_dialogButtonSelector, resourcesProvider),
            Theme.RIPPLE_MASK_ROUNDRECT_6DP));

        if (item.icon != 0) {
            ImageView image = new ImageView(getContext());
            image.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            image.setImageResource(item.icon);
            image.setColorFilter(Theme.getColor(
                Theme.key_actionBarDefaultSubmenuItemIcon, resourcesProvider),
                PorterDuff.Mode.SRC_IN);
            row.addView(image, new LinearLayout.LayoutParams(dp(20), dp(20)));
        }

        TextView label = new TextView(getContext());
        label.setText(item.title);
        label.setTextSize(14);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setTextColor(Theme.getColor(
            Theme.key_actionBarDefaultSubmenuItem, resourcesProvider));
        LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (item.icon != 0) textParams.leftMargin = dp(14);
        row.addView(label, textParams);
        row.setContentDescription(item.title);

        row.setOnClickListener(v -> {
            if (parentMenu != null) {
                parentMenu.onSubMenuItemClick(item.id);
            }
            if (item.dismiss) closeSubMenu();
        });
        popupLayout.addView(row, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    public void prepareSubMenu() {
        ensurePopupLayout();
    }

    public void toggleSubMenu() {
        if (popupWindow != null && popupWindow.isShowing()) {
            closeSubMenu();
            return;
        }
        showSubMenu();
    }

    public void toggleSubMenu(View topView, View fromView) {
        toggleSubMenu();
    }

    private void showSubMenu() {
        ensurePopupLayout();
        if (popupLayout.getViewsCount() == 0) return;
        popupWindow = new ActionBarPopupWindow(getContext());
        popupWindow.setContentView(popupLayout);
        popupWindow.setWidth(ViewGroup.LayoutParams.WRAP_CONTENT);
        popupWindow.setHeight(ViewGroup.LayoutParams.WRAP_CONTENT);
        popupWindow.setOutsideTouchable(true);
        popupWindow.setFocusable(true);
        popupWindow.setAnimationEnabled(true);
        popupWindow.showAsDropDown(this, menuXOffset, menuYOffset);
    }

    public void closeSubMenu() {
        if (popupWindow != null) {
            popupWindow.dismiss(allowCloseAnimation);
            popupWindow = null;
        }
    }

    public boolean isSubMenuShowing() {
        return popupWindow != null && popupWindow.isShowing();
    }

    public void setMenuXOffset(int offset) {
        menuXOffset = offset;
    }

    public void setMenuYOffset(int offset) {
        menuYOffset = offset;
    }

    public void setPopupItemsColor(int color, boolean icon) {
        if (popupLayout == null) return;
        for (int i = 0; i < popupLayout.getViewsCount(); i++) {
            View child = popupLayout.getItemAt(i);
            if (!(child instanceof ViewGroup)) continue;
            ViewGroup row = (ViewGroup) child;
            for (int j = 0; j < row.getChildCount(); j++) {
                View sub = row.getChildAt(j);
                if (sub instanceof TextView && !icon) {
                    ((TextView) sub).setTextColor(color);
                } else if (sub instanceof ImageView && icon) {
                    ((ImageView) sub).setColorFilter(color, PorterDuff.Mode.SRC_IN);
                }
            }
        }
    }

    public void setPopupItemsSelectorColor(int color) {
        if (popupLayout == null) return;
        popupLayout.setupRadialSelectors(color);
    }

    public void redrawPopup(int color) {
        if (popupLayout != null) popupLayout.setPopupBackgroundColor(color);
    }

    public void setIsSearchField(boolean value) {
        setIsSearchField(value, false);
    }

    public void setIsSearchField(boolean value, boolean wrapInScrollView) {
        searchFieldItem = value;
        if (value) {
            ensureSearchField();
            searchField.setVisibility(GONE);
            iconView.setVisibility(VISIBLE);
            textView.setVisibility(GONE);
        } else if (searchField != null) {
            searchField.setVisibility(GONE);
        }
    }

    public boolean isSearchField() {
        return searchFieldItem;
    }

    private void ensureSearchField() {
        if (searchField != null) return;
        searchField = new EditText(getContext());
        searchField.setSingleLine(true);
        searchField.setTextSize(16);
        searchField.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        searchField.setTextColor(iconColor);
        searchField.setHintTextColor(Theme.getColor(
            Theme.key_actionBarDefaultSubtitle, resourcesProvider));
        searchField.setPadding(dp(4), 0, dp(4), 0);
        searchField.setBackgroundColor(Color.TRANSPARENT);
        searchField.setVisibility(GONE);
        LayoutParams params = new LayoutParams(dp(224), ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.CENTER_VERTICAL);
        addView(searchField, params);
        searchField.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                onSearchPressed();
                return true;
            }
            return false;
        });
        searchField.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (searchListener != null) searchListener.onTextChanged(searchField);
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        });
    }

    public void setSearchFieldHint(CharSequence hint) {
        ensureSearchField();
        searchField.setHint(hint);
    }

    public void setSearchFieldText(CharSequence text, boolean animated) {
        ensureSearchField();
        searchField.setText(text);
        searchField.setSelection(searchField.length());
    }

    public EditText getSearchField() {
        ensureSearchField();
        return searchField;
    }

    public View getSearchContainer() {
        return searchField;
    }

    public void setActionBarMenuItemSearchListener(ActionBarMenuItemSearchListener listener) {
        searchListener = listener;
    }

    public boolean toggleSearch(boolean openKeyboard) {
        if (!searchFieldItem) return false;
        boolean next = !searchVisible;
        if (!next && searchListener != null && !searchListener.canCollapseSearch()) {
            return true;
        }
        if (searchListener != null) searchListener.onPreToggleSearch();
        searchVisible = next;
        ensureSearchField();
        searchField.setVisibility(next ? VISIBLE : GONE);
        ViewGroup.LayoutParams itemParams = getLayoutParams();
        if (itemParams != null) {
            itemParams.width = dp(next ? 224 : 48);
            setLayoutParams(itemParams);
        }
        iconView.setVisibility(next ? GONE : VISIBLE);
        if (next) {
            textView.setVisibility(GONE);
            searchField.requestFocus();
            if (openKeyboard) AndroidUtilities.showKeyboard(searchField);
            if (searchListener != null) searchListener.onSearchExpand();
        } else {
            AndroidUtilities.hideKeyboard(searchField);
            clearFocus();
            if (searchListener != null) searchListener.onSearchCollapse();
        }
        if (parentMenu != null) parentMenu.onSearchFieldVisibilityChanged(next);
        requestLayout();
        return next;
    }

    public void openSearch(boolean openKeyboard) {
        if (!searchVisible) toggleSearch(openKeyboard);
        else if (openKeyboard) AndroidUtilities.showKeyboard(searchField);
    }

    public boolean isSearchFieldVisible() {
        return searchVisible;
    }

    public boolean isSearchFieldVisible2() {
        return searchVisible;
    }

    public void onSearchPressed() {
        if (searchListener != null) searchListener.onSearchPressed(getSearchField());
    }

    public void setSearchCursorColor(int color) {
        ensureSearchField();
        if (Build.VERSION.SDK_INT >= 29) {
            searchField.setTextCursorDrawable(new ColorDrawable(color));
        }
    }

    public void setSearchTextColor(int color, boolean placeholder) {
        ensureSearchField();
        if (placeholder) searchField.setHintTextColor(color);
        else searchField.setTextColor(color);
    }

    private static final class SubItem {
        final int id;
        final int icon;
        final CharSequence title;
        final boolean dismiss;

        SubItem(int id, int icon, CharSequence title, boolean dismiss) {
            this.id = id;
            this.icon = icon;
            this.title = title;
            this.dismiss = dismiss;
        }
    }
}
