/*
 * Adapted from Telegram for Android ActionBarPopupWindow.
 * Upstream revision: 4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7
 * Copyright Nikolai Kudashov, 2013-2018. GNU GPL v2 or later.
 *
 * HamSeda adaptation: retains the PopupWindow lifecycle, submenu container,
 * fit-width layout and short scale/fade transitions. Account notification
 * lockers, Telegram resources, swipe-back overlays and reaction/blur services
 * are intentionally not part of this UI-only layer.
 */
package org.telegram.ui.ActionBar;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;

import org.telegram.messenger.AndroidUtilities;

public class ActionBarPopupWindow extends PopupWindow {
    public interface OnDispatchKeyEventListener {
        void onDispatchKeyEvent(KeyEvent event);
    }

    private boolean animationEnabled = true;
    private boolean closing;
    private int dismissAnimationDuration = 150;

    public ActionBarPopupWindow() {
        super();
        init();
    }

    public ActionBarPopupWindow(Context context) {
        super(context);
        init();
    }

    public ActionBarPopupWindow(int width, int height) {
        super(width, height);
        init();
    }

    public ActionBarPopupWindow(View contentView) {
        super(contentView);
        init();
    }

    public ActionBarPopupWindow(View contentView, int width, int height, boolean focusable) {
        super(contentView, width, height, focusable);
        init();
    }

    private void init() {
        setBackgroundDrawable(null);
        setOutsideTouchable(true);
        setFocusable(true);
        setClippingEnabled(true);
        setAnimationStyle(0);
    }

    public void setAnimationEnabled(boolean enabled) {
        animationEnabled = enabled;
    }

    public void setDismissAnimationDuration(int durationMillis) {
        dismissAnimationDuration = Math.max(0, durationMillis);
    }

    @Override
    public void showAsDropDown(View anchor, int xoff, int yoff) {
        prepareForShow();
        super.showAsDropDown(anchor, xoff, yoff);
        animateIn();
    }

    @Override
    public void showAtLocation(View parent, int gravity, int x, int y) {
        prepareForShow();
        super.showAtLocation(parent, gravity, x, y);
        animateIn();
    }

    private void prepareForShow() {
        closing = false;
        View content = getContentView();
        if (content != null && animationEnabled) {
            content.setAlpha(0f);
            content.setScaleX(0.96f);
            content.setScaleY(0.96f);
            content.setTranslationY(dp(4));
        }
    }

    private void animateIn() {
        View content = getContentView();
        if (content == null || !animationEnabled) {
            return;
        }
        content.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .translationY(0f)
            .setDuration(160)
            .setInterpolator(new DecelerateInterpolator())
            .start();
    }

    @Override
    public void dismiss() {
        dismiss(true);
    }

    public void dismiss(boolean animated) {
        if (!isShowing() || closing) {
            return;
        }
        View content = getContentView();
        if (!animated || !animationEnabled || content == null || dismissAnimationDuration == 0) {
            super.dismiss();
            return;
        }
        closing = true;
        content.animate()
            .alpha(0f)
            .scaleX(0.96f)
            .scaleY(0.96f)
            .translationY(dp(3))
            .setDuration(dismissAnimationDuration)
            .setInterpolator(new DecelerateInterpolator())
            .withEndAction(() -> {
                if (isShowing()) {
                    ActionBarPopupWindow.super.dismiss();
                }
                closing = false;
            })
            .start();
    }

    /** Telegram's popup content contract, with a compact native scroll container. */
    public static class ActionBarPopupWindowLayout extends FrameLayout {
        public static final int FLAG_SHOWN_FROM_BOTTOM = 1;
        public static final int FLAG_DONT_USE_SCROLLVIEW = 2;
        public static final int FLAG_USE_SWIPEBACK = 4;

        private final LinearLayout itemsLayout;
        private final ScrollView scrollView;
        private final GradientDrawable backgroundDrawable;
        private final android.graphics.Rect backgroundPadding = new android.graphics.Rect();
        private boolean fitItems;
        private OnDispatchKeyEventListener keyEventListener;

        public ActionBarPopupWindowLayout(Context context) {
            this(context, Theme.getDefaultResourcesProvider());
        }

        public ActionBarPopupWindowLayout(Context context, Theme.ResourcesProvider resourcesProvider) {
            super(context);
            setClipToPadding(false);
            setClipChildren(false);
            setLayerType(View.LAYER_TYPE_NONE, null);
            backgroundDrawable = new GradientDrawable();
            backgroundDrawable.setShape(GradientDrawable.RECTANGLE);
            backgroundDrawable.setCornerRadius(dp(12));
            backgroundDrawable.setColor(Theme.getColor(Theme.key_actionBarDefaultSubmenuBackground,
                resourcesProvider));
            backgroundDrawable.getPadding(backgroundPadding);
            setBackground(backgroundDrawable);
            setPadding(dp(4), dp(6), dp(4), dp(6));
            setElevation(dp(8));

            itemsLayout = new LinearLayout(context);
            itemsLayout.setOrientation(LinearLayout.VERTICAL);
            itemsLayout.setLayoutDirection(View.LAYOUT_DIRECTION_INHERIT);

            scrollView = new ScrollView(context);
            scrollView.setFillViewport(false);
            scrollView.setVerticalScrollBarEnabled(false);
            scrollView.setOverScrollMode(OVER_SCROLL_NEVER);
            scrollView.addView(itemsLayout, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            super.addView(scrollView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        public ActionBarPopupWindowLayout(Context context, int ignoredDrawableResource,
                                          Theme.ResourcesProvider resourcesProvider) {
            this(context, resourcesProvider);
        }

        public ActionBarPopupWindowLayout(Context context, int ignoredDrawableResource,
                                          Theme.ResourcesProvider resourcesProvider, int flags) {
            this(context, resourcesProvider);
            if ((flags & FLAG_SHOWN_FROM_BOTTOM) != 0) {
                setShownFromBottom(true);
            }
        }

        private boolean shownFromBottom;

        public void setShownFromBottom(boolean value) {
            shownFromBottom = value;
            scrollView.scrollTo(0, value ? itemsLayout.getMeasuredHeight() : 0);
        }

        public boolean isShownFromBottom() {
            return shownFromBottom;
        }

        public void addView(View child) {
            itemsLayout.addView(child);
        }

        public void addView(View child, LinearLayout.LayoutParams params) {
            itemsLayout.addView(child, params);
        }

        public void removeInnerViews() {
            itemsLayout.removeAllViews();
        }

        public int getViewsCount() {
            return itemsLayout.getChildCount();
        }

        public int getItemsCount() {
            return itemsLayout.getChildCount();
        }

        public View getItemAt(int index) {
            return itemsLayout.getChildAt(index);
        }

        public void setupRadialSelectors(int color) {
            for (int i = 0; i < itemsLayout.getChildCount(); i++) {
                View child = itemsLayout.getChildAt(i);
                child.setBackground(Theme.createSelectorDrawable(color,
                    Theme.RIPPLE_MASK_ROUNDRECT_6DP));
            }
        }

        public void updateRadialSelectors() {
            invalidate();
        }

        public void setFitItems(boolean value) {
            fitItems = value;
            requestLayout();
        }

        public void setPopupBackgroundColor(int color) {
            backgroundDrawable.setColor(color);
            invalidate();
        }

        public Drawable getBackgroundDrawable() {
            return backgroundDrawable;
        }

        public android.graphics.Rect getPadding() {
            return backgroundPadding;
        }

        public int precalculateHeight() {
            int spec = MeasureSpec.makeMeasureSpec(dp(1000), MeasureSpec.AT_MOST);
            measure(spec, spec);
            return getMeasuredHeight();
        }

        public void setDispatchKeyEventListener(OnDispatchKeyEventListener listener) {
            keyEventListener = listener;
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent event) {
            if (keyEventListener != null) {
                keyEventListener.onDispatchKeyEvent(event);
            }
            return super.dispatchKeyEvent(event);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            if (fitItems && itemsLayout.getChildCount() > 0) {
                int widthLimit = MeasureSpec.getSize(widthMeasureSpec);
                if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
                    widthLimit = dp(320);
                }
                int maxWidth = 0;
                for (int i = 0; i < itemsLayout.getChildCount(); i++) {
                    View child = itemsLayout.getChildAt(i);
                    if (child.getVisibility() == GONE) continue;
                    measureChild(child, MeasureSpec.makeMeasureSpec(widthLimit, MeasureSpec.AT_MOST),
                        heightMeasureSpec);
                    maxWidth = Math.max(maxWidth, child.getMeasuredWidth());
                }
                int exact = MeasureSpec.makeMeasureSpec(maxWidth, MeasureSpec.EXACTLY);
                for (int i = 0; i < itemsLayout.getChildCount(); i++) {
                    View child = itemsLayout.getChildAt(i);
                    if (child.getVisibility() != GONE) {
                        child.measure(exact, heightMeasureSpec);
                    }
                }
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }
    }
}
