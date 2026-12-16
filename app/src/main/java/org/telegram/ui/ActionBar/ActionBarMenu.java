/*
 * Adapted ActionBarMenu based on Telegram for Android.
 * Upstream revision: 4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7
 * Copyright Nikolai Kudashov, 2013-2018. GNU GPL v2 or later.
 *
 * The horizontal menu, item IDs, lazy insertion, search coordination and
 * measured-width helpers follow Telegram's ActionBarMenu contract. Host
 * callbacks are supplied by HamSeda; no Telegram account or data layer is used.
 */
package org.telegram.ui.ActionBar;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

public class ActionBarMenu extends LinearLayout {
    public interface Host {
        default int getItemBackgroundColor(boolean actionMode) {
            return Theme.getColor(actionMode
                ? Theme.key_actionBarActionModeDefault : Theme.key_actionBarDefault);
        }
        default int getItemIconColor(boolean actionMode) {
            return Theme.getColor(Theme.key_actionBarDefaultIcon);
        }
        default boolean canOpenMenu() { return true; }
        default void onItemClick(int id) {}
        default void onSearchFieldVisibilityChanged(boolean visible) {}
        default void checkMenuItemsWidth() {}
    }

    public interface ActionBarMenuOnItemClick {
        default boolean canOpenMenu() { return true; }
        void onItemClick(int id);
    }

    public interface ItemViewListener {
        void onView(ActionBarMenuItem item);
    }

    protected Host parentActionBar;
    protected boolean isActionMode;
    private ActionBarMenuOnItemClick itemClickListener;
    private final HashMap<Integer, ActionBarMenuItem> itemById = new HashMap<>();
    private final ArrayList<Integer> itemIds = new ArrayList<>();
    private Runnable onLayoutListener;
    private boolean glassMode;

    public ActionBarMenu(Context context) {
        this(context, null);
    }

    public ActionBarMenu(Context context, Host host) {
        super(context);
        parentActionBar = host;
        setOrientation(HORIZONTAL);
        setClipChildren(false);
        setClipToPadding(false);
    }

    public void setHost(Host host) {
        parentActionBar = host;
        updateItemsBackgroundColor();
        updateItemsColor();
    }

    public void setActionBarMenuOnItemClick(ActionBarMenuOnItemClick listener) {
        itemClickListener = listener;
    }

    public ActionBarMenuOnItemClick getActionBarMenuOnItemClick() {
        return itemClickListener;
    }

    private int itemBackgroundColor() {
        return parentActionBar != null
            ? parentActionBar.getItemBackgroundColor(isActionMode)
            : Theme.getColor(isActionMode
                ? Theme.key_actionBarActionModeDefault : Theme.key_actionBarDefault);
    }

    private int itemIconColor() {
        return parentActionBar != null
            ? parentActionBar.getItemIconColor(isActionMode)
            : Theme.getColor(Theme.key_actionBarDefaultIcon);
    }

    public ActionBarMenuItem addItem(int id, Drawable drawable) {
        return addItem(id, 0, null, itemBackgroundColor(), drawable, dp(48), null, null);
    }

    public ActionBarMenuItem addItem(int id, int icon) {
        return addItem(id, icon, itemBackgroundColor(), null);
    }

    public ActionBarMenuItem addItem(int id, int icon, Theme.ResourcesProvider resourcesProvider) {
        return addItem(id, icon, itemBackgroundColor(), resourcesProvider);
    }

    public ActionBarMenuItem addItem(int id, CharSequence text) {
        return addItem(id, 0, text, itemBackgroundColor(), null, 0, text, null);
    }

    public ActionBarMenuItem addItem(int id, int icon, int backgroundColor) {
        return addItem(id, icon, backgroundColor, null);
    }

    public ActionBarMenuItem addItem(int id, int icon, int backgroundColor,
                                     Theme.ResourcesProvider resourcesProvider) {
        return addItem(id, icon, null, backgroundColor, null, dp(48), null, resourcesProvider);
    }

    public ActionBarMenuItem addItemWithWidth(int id, int icon, int width) {
        return addItem(id, icon, null, itemBackgroundColor(), null, width, null, null);
    }

    public ActionBarMenuItem addItemWithWidth(int id, Drawable drawable, int width,
                                               CharSequence title) {
        return addItem(id, 0, null, itemBackgroundColor(), drawable, width, title, null);
    }

    public ActionBarMenuItem addItemWithWidth(int id, int icon, int width, CharSequence title) {
        return addItem(id, icon, null, itemBackgroundColor(), null, width, title, null);
    }

    public ActionBarMenuItem addItem(int id, int icon, CharSequence text, int backgroundColor,
                                     Drawable drawable, int width, CharSequence title) {
        return addItem(id, icon, text, backgroundColor, drawable, width, title, null);
    }

    public ActionBarMenuItem addItem(int id, int icon, CharSequence text, int backgroundColor,
                                     Drawable drawable, int width, CharSequence title,
                                     Theme.ResourcesProvider resourcesProvider) {
        return addItemAt(-1, id, icon, text, backgroundColor, drawable, width, title,
            resourcesProvider);
    }

    public ActionBarMenuItem addItemAt(int index, int id, int icon, CharSequence text,
                                       int backgroundColor, Drawable drawable, int width,
                                       CharSequence title,
                                       Theme.ResourcesProvider resourcesProvider) {
        ActionBarMenuItem item = new ActionBarMenuItem(getContext(), this, backgroundColor,
            itemIconColor(), text != null, resourcesProvider);
        item.setTag(id);
        if (drawable != null) {
            item.setIcon(drawable);
        } else if (icon != 0) {
            item.setIcon(icon);
        }
        if (text != null) item.setText(text);
        if (title != null) item.setContentDescription(title);

        int actualWidth = width != 0 ? width : ViewGroup.LayoutParams.WRAP_CONTENT;
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
            actualWidth, ViewGroup.LayoutParams.MATCH_PARENT);
        if (text != null) {
            params.leftMargin = dp(4);
            params.rightMargin = dp(4);
        }
        if (index < 0 || index > getChildCount()) index = getChildCount();
        addView(item, index, params);
        itemIds.add(index, id);
        itemById.put(id, item);
        item.setOnClickListener(view -> onItemPressed((ActionBarMenuItem) view));
        return item;
    }

    public LazyItem lazilyAddItem(int id, int icon, Theme.ResourcesProvider resourcesProvider) {
        return new LazyItem(this, id, icon, null, itemBackgroundColor(), null, dp(48),
            null, resourcesProvider);
    }

    public LazyItem lazilyAddItem(int id, Drawable drawable,
                                  Theme.ResourcesProvider resourcesProvider) {
        return new LazyItem(this, id, 0, null, itemBackgroundColor(), drawable, dp(48),
            null, resourcesProvider);
    }

    public LazyItem lazilyAddItem(int id, int icon, CharSequence text, int backgroundColor,
                                  Drawable drawable, int width, CharSequence title,
                                  Theme.ResourcesProvider resourcesProvider) {
        return new LazyItem(this, id, icon, text, backgroundColor, drawable, width, title,
            resourcesProvider);
    }

    private void onItemPressed(ActionBarMenuItem item) {
        Object tag = item.getTag();
        if (!(tag instanceof Integer)) return;
        if (item.hasSubMenu()) {
            boolean allowed = (parentActionBar == null || parentActionBar.canOpenMenu())
                && (itemClickListener == null || itemClickListener.canOpenMenu());
            if (allowed) item.toggleSubMenu();
        } else if (item.isSearchField()) {
            item.toggleSearch(true);
        } else {
            onItemClick((Integer) tag);
        }
    }

    public void onSubMenuItemClick(int id) {
        onItemClick(id);
    }

    public void onSearchFieldVisibilityChanged(boolean visible) {
        if (parentActionBar != null) {
            parentActionBar.onSearchFieldVisibilityChanged(visible);
        }
    }

    public void onItemClick(int id) {
        if (itemClickListener != null) {
            itemClickListener.onItemClick(id);
        } else if (parentActionBar != null) {
            parentActionBar.onItemClick(id);
        }
    }

    public void hideAllPopupMenus() {
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child instanceof ActionBarMenuItem) {
                ((ActionBarMenuItem) child).closeSubMenu();
            }
        }
    }

    public void setPopupItemsColor(int color, boolean icon) {
        forEachItem(item -> item.setPopupItemsColor(color, icon));
    }

    public void setPopupItemsSelectorColor(int color) {
        forEachItem(item -> item.setPopupItemsSelectorColor(color));
    }

    public void redrawPopup(int color) {
        forEachItem(item -> item.redrawPopup(color));
    }

    public void clearItems() {
        hideAllPopupMenus();
        removeAllViews();
        itemById.clear();
        itemIds.clear();
    }

    public void onMenuButtonPressed() {
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child instanceof ActionBarMenuItem && ((ActionBarMenuItem) child).hasSubMenu()) {
                ((ActionBarMenuItem) child).toggleSubMenu();
                return;
            }
        }
    }

    public void closeSearchField(boolean closeKeyboard) {
        forEachItem(item -> {
            if (item.isSearchField() && item.isSearchFieldVisible()) {
                item.toggleSearch(false);
                if (closeKeyboard) org.telegram.messenger.AndroidUtilities.hideKeyboard(
                    item.getSearchField());
            }
        });
    }

    public void setSearchCursorColor(int color) {
        forEachItem(item -> {
            if (item.isSearchField()) item.setSearchCursorColor(color);
        });
    }

    public void setSearchTextColor(int color, boolean placeholder) {
        forEachItem(item -> {
            if (item.isSearchField()) item.setSearchTextColor(color, placeholder);
        });
    }

    public void setSearchFieldText(String text) {
        forEachItem(item -> {
            if (item.isSearchField()) item.setSearchFieldText(text, false);
        });
    }

    public void onSearchPressed() {
        forEachItem(item -> {
            if (item.isSearchField()) item.onSearchPressed();
        });
    }

    public void openSearchField(boolean toggle, boolean showKeyboard, String text,
                                boolean animated) {
        forEachItem(item -> {
            if (!item.isSearchField()) return;
            if (toggle && !item.isSearchFieldVisible()) item.toggleSearch(showKeyboard);
            if (text != null) item.setSearchFieldText(text, animated);
            if (showKeyboard && item.isSearchFieldVisible()) {
                org.telegram.messenger.AndroidUtilities.showKeyboard(item.getSearchField());
            }
        });
    }

    public ActionBarMenuItem getItem(int id) {
        return itemById.get(id);
    }

    public void setItemVisibility(int id, int visibility) {
        ActionBarMenuItem item = getItem(id);
        if (item != null) item.setVisibility(visibility);
    }

    @Override
    public void setEnabled(boolean enabled) {
        super.setEnabled(enabled);
        forEachItem(item -> item.setEnabled(enabled));
    }

    public int getItemsMeasuredWidth(boolean ignoreAlpha) {
        int width = 0;
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (!ignoreAlpha && (child.getAlpha() == 0f || child.getVisibility() != VISIBLE)) {
                continue;
            }
            width += child.getMeasuredWidth();
        }
        return width;
    }

    public int getVisibleItemsMeasuredWidth() {
        int width = 0;
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child.getVisibility() != GONE) width += child.getMeasuredWidth();
        }
        return width;
    }

    public int getVisibleItemsMeasuredWidthWithAlpha() {
        float width = 0f;
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child.getVisibility() == VISIBLE) width += child.getMeasuredWidth() * child.getAlpha();
        }
        return (int) width;
    }

    public boolean searchFieldVisible() {
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child instanceof ActionBarMenuItem) {
                ActionBarMenuItem item = (ActionBarMenuItem) child;
                if (item.isSearchField() && item.isSearchFieldVisible()) return true;
            }
        }
        return false;
    }

    public void translateXItems(float offset) {
        forEachItem(item -> item.setTransitionOffset(offset));
    }

    public void clearSearchFilters() {
        // Telegram search filters are model-backed and are not part of HamSeda's
        // UI-only ActionBar menu contract.
    }

    public void setOnLayoutListener(Runnable listener) {
        onLayoutListener = listener;
    }

    public void setGlassMode(boolean enabled) {
        glassMode = enabled;
        requestLayout();
    }

    public boolean isGlassMode() {
        return glassMode;
    }

    public int getClosingSearchFieldWidth() {
        int width = 0;
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child instanceof ActionBarMenuItem) {
                ActionBarMenuItem item = (ActionBarMenuItem) child;
                if (item.isSearchField() && item.isSearchFieldVisible()) {
                    width += child.getMeasuredWidth();
                }
            }
        }
        return width;
    }

    public int getItemsWidth() {
        float left = Float.POSITIVE_INFINITY;
        float right = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child.getVisibility() == VISIBLE) {
                left = Math.min(left, child.getX());
                right = Math.max(right, child.getX() + child.getWidth());
            }
        }
        return right < left ? 0 : (int) (right - left);
    }

    public void updateItemsBackgroundColor() {
        int color = itemBackgroundColor();
        forEachItem(item -> item.setBackgroundColorCompat(color));
    }

    public void updateItemsColor() {
        int color = itemIconColor();
        forEachItem(item -> item.setIconColor(color));
    }

    private void forEachItem(java.util.function.Consumer<ActionBarMenuItem> action) {
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child instanceof ActionBarMenuItem) action.accept((ActionBarMenuItem) child);
        }
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (onLayoutListener != null) onLayoutListener.run();
        if (parentActionBar != null) parentActionBar.checkMenuItemsWidth();
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        return super.dispatchTouchEvent(event);
    }

    public static class LazyItem {
        private final ActionBarMenu parent;
        private final int id;
        private final int icon;
        private final CharSequence text;
        private final int backgroundColor;
        private final Drawable drawable;
        private final int width;
        private final CharSequence title;
        private final Theme.ResourcesProvider resourcesProvider;
        private int visibility = GONE;
        private float alpha = 1f;
        private Object tag;
        private ActionBarMenuItem cell;
        private final ArrayList<ItemViewListener> listeners = new ArrayList<>();

        LazyItem(ActionBarMenu parent, int id, int icon, CharSequence text,
                 int backgroundColor, Drawable drawable, int width, CharSequence title,
                 Theme.ResourcesProvider resourcesProvider) {
            this.parent = parent;
            this.id = id;
            this.icon = icon;
            this.text = text;
            this.backgroundColor = backgroundColor;
            this.drawable = drawable;
            this.width = width;
            this.title = title;
            this.resourcesProvider = resourcesProvider;
        }

        public void setVisibility(int value) {
            visibility = value;
            if (value == VISIBLE) add();
            if (cell != null) cell.setVisibility(value);
        }

        public int getVisibility() { return visibility; }
        public Object getTag() { return tag; }
        public void setTag(Object value) { tag = value; }
        public ActionBarMenuItem getView() { return cell; }

        public ActionBarMenuItem createView() {
            add();
            return cell;
        }

        public void setContentDescription(CharSequence description) {
            if (cell != null) cell.setContentDescription(description);
        }

        public void setAlpha(float value) {
            alpha = value;
            if (cell != null) cell.setAlpha(value);
        }

        public void onView(ItemViewListener listener) {
            if (listener == null) return;
            if (cell != null) listener.onView(cell);
            else listeners.add(listener);
        }

        public void add() {
            if (cell != null) return;
            cell = parent.addItem(parent.getChildCount(), id, icon, text, backgroundColor,
                drawable, width, title, resourcesProvider);
            cell.setAlpha(alpha);
            cell.setVisibility(visibility);
            cell.setTag(id);
            if (tag != null) cell.setTag(tag);
            for (ItemViewListener listener : listeners) listener.onView(cell);
            listeners.clear();
        }
    }

    private ActionBarMenuItem addItem(int index, int id, int icon, CharSequence text,
                                      int backgroundColor, Drawable drawable, int width,
                                      CharSequence title,
                                      Theme.ResourcesProvider resourcesProvider) {
        return addItemAt(index, id, icon, text, backgroundColor, drawable, width, title,
            resourcesProvider);
    }
}
