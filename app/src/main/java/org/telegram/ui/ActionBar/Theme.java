package org.telegram.ui.ActionBar;

import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.ShapeDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;

import com.hamseda.walkie.telegrambridge.TelegramUiPalette;

/**
 * HamSeda-owned compatibility facade for the subset of Telegram Theme used
 * by directly ported ActionBar UI. This is not Telegram's full Theme runtime:
 * it deliberately excludes theme files, accounts, wallpaper, media, and
 * remote theme/storage services.
 */
public final class Theme {
    private Theme() {}

    public interface ResourcesProvider {
        int getColor(int key);

        default int getColorOrDefault(int key) {
            return getColor(key);
        }

        default int getCurrentColor(int key) {
            return getColor(key);
        }

        default void setAnimatedColor(int key, int color) {}

        default Drawable getDrawable(String drawableKey) {
            return null;
        }

        default Paint getPaint(String paintKey) {
            return new Paint(Paint.ANTI_ALIAS_FLAG);
        }

        default boolean hasGradientService() {
            return false;
        }

        default boolean isDark() {
            return Theme.isCurrentThemeDark();
        }

        default boolean isCompactMode() {
            return false;
        }

        default ResourcesProvider getWindowsProvider() {
            return this;
        }
    }

    public interface Colorable {
        void updateColors();
        default void addColorKeys(java.util.HashSet<Integer> colors) {}
    }

    public static final int key_actionBarDefault = TelegramUiPalette.KEY_ACTION_BAR_DEFAULT;
    public static final int key_actionBarDefaultTitle = TelegramUiPalette.KEY_ACTION_BAR_TITLE;
    public static final int key_actionBarDefaultSubtitle = TelegramUiPalette.KEY_ACTION_BAR_SUBTITLE;
    public static final int key_actionBarDefaultIcon = TelegramUiPalette.KEY_ACTION_BAR_ICON;
    public static final int key_actionBarAccent = TelegramUiPalette.KEY_ACTION_BAR_ACCENT;
    public static final int key_actionBarActionModeDefault = TelegramUiPalette.KEY_ACTION_MODE_BACKGROUND;
    public static final int key_actionBarActionModeDefaultTop = TelegramUiPalette.KEY_ACTION_MODE_TOP;
    public static final int key_windowBackgroundGray = TelegramUiPalette.KEY_WINDOW_BACKGROUND_GRAY;
    public static final int key_actionBarDefaultSubmenuBackground = TelegramUiPalette.KEY_ACTION_BAR_SUBMENU_BACKGROUND;
    public static final int key_actionBarDefaultSubmenuItem = TelegramUiPalette.KEY_ACTION_BAR_SUBMENU_ITEM;
    public static final int key_actionBarDefaultSubmenuItemIcon = TelegramUiPalette.KEY_ACTION_BAR_SUBMENU_ICON;
    public static final int key_dialogButtonSelector = TelegramUiPalette.KEY_DIALOG_BUTTON_SELECTOR;

    public static final int RIPPLE_MASK_CIRCLE_20DP = 1;
    public static final int RIPPLE_MASK_ALL = 2;
    public static final int RIPPLE_MASK_CIRCLE_TO_BOUND_EDGE = 3;
    public static final int RIPPLE_MASK_CIRCLE_TO_BOUND_CORNER = 4;
    public static final int RIPPLE_MASK_CIRCLE_AUTO = 5;
    public static final int RIPPLE_MASK_ROUNDRECT_6DP = 7;

    private static volatile boolean darkTheme;
    private static final ResourcesProvider DEFAULT_PROVIDER = new ResourcesProvider() {
        @Override
        public int getColor(int key) {
            return TelegramUiPalette.colorForKey(key, darkTheme);
        }

        @Override
        public boolean isDark() {
            return darkTheme;
        }
    };

    private static final Paint FILLING_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);

    public static void setDarkTheme(boolean dark) {
        darkTheme = dark;
    }

    public static boolean isCurrentThemeDark() {
        return darkTheme;
    }

    public static ResourcesProvider getDefaultResourcesProvider() {
        return DEFAULT_PROVIDER;
    }

    public static int getColor(int key) {
        return DEFAULT_PROVIDER.getColor(key);
    }

    public static int getColor(int key, ResourcesProvider provider) {
        return (provider == null ? DEFAULT_PROVIDER : provider).getColor(key);
    }

    /** Recolors a drawable using Telegram's in-place tint semantics. */
    public static void setDrawableColor(Drawable drawable, int color) {
        if (drawable == null) {
            return;
        }
        if (drawable instanceof ShapeDrawable) {
            ((ShapeDrawable) drawable).getPaint().setColor(color);
        } else {
            drawable.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.MULTIPLY));
        }
    }

    public static Paint fillingPaint(int color) {
        synchronized (FILLING_PAINT) {
            if (FILLING_PAINT.getColor() != color) {
                FILLING_PAINT.setColor(color);
            }
            return FILLING_PAINT;
        }
    }

    public static int multAlpha(int color, float multiply) {
        if (multiply >= 1f) return color;
        if (multiply <= 0f) return color & 0x00ffffff;
        int alpha = Math.max(0, Math.min(255, Math.round(Color.alpha(color) * multiply)));
        return (color & 0x00ffffff) | (alpha << 24);
    }

    public static boolean canStartHolidayAnimation() {
        return false;
    }

    public static Drawable getCurrentHolidayDrawable() {
        return null;
    }

    public static int getCurrentHolidayDrawableXOffset() {
        return 0;
    }

    public static int getCurrentHolidayDrawableYOffset() {
        return 0;
    }

    public static Drawable createSelectorDrawable(int color) {
        return createSelectorDrawable(color, RIPPLE_MASK_CIRCLE_20DP);
    }

    public static Drawable createSelectorDrawable(int color, int maskType) {
        GradientDrawable mask = null;
        if (maskType == RIPPLE_MASK_CIRCLE_20DP ||
            maskType == RIPPLE_MASK_CIRCLE_TO_BOUND_EDGE ||
            maskType == RIPPLE_MASK_CIRCLE_TO_BOUND_CORNER ||
            maskType == RIPPLE_MASK_CIRCLE_AUTO) {
            mask = new GradientDrawable();
            mask.setShape(GradientDrawable.OVAL);
            mask.setColor(Color.WHITE);
        } else if (maskType == RIPPLE_MASK_ROUNDRECT_6DP) {
            mask = new GradientDrawable();
            mask.setCornerRadius(com.hamseda.walkie.telegrambridge.TelegramUiAndroidUtilities.dp(6));
            mask.setColor(Color.WHITE);
        }
        if (Build.VERSION.SDK_INT >= 21) {
            return new RippleDrawable(ColorStateList.valueOf(color), null, mask);
        }
        StateListDrawable stateList = new StateListDrawable();
        stateList.addState(new int[]{android.R.attr.state_pressed}, new android.graphics.drawable.ColorDrawable(color));
        stateList.addState(new int[]{}, new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        return stateList;
    }
}
