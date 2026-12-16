package org.telegram.messenger;

import android.app.Activity;
import android.content.Context;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.inputmethod.InputMethodManager;
import android.widget.ImageView;

import androidx.core.view.WindowCompat;

import com.hamseda.walkie.telegrambridge.TelegramUiAndroidUtilities;

/**
 * Minimal AndroidUtilities compatibility facade for directly ported Telegram
 * UI layout and action-bar primitives.
 *
 * It intentionally implements only device/UI helpers. It does not expose
 * Telegram's ApplicationLoader, accounts, notifications, file system,
 * networking, controllers or storage.
 */
public final class AndroidUtilities {
    private static final Handler UI_HANDLER = new Handler(Looper.getMainLooper());

    public static final RectF rectTmp = new RectF();
    public static final Rect rectTmp2 = new Rect();
    public static final Point displaySize = new Point();

    public static volatile float density = 1f;
    public static volatile float touchSlop;
    public static volatile int statusBarHeight;
    private static volatile boolean tablet;

    private AndroidUtilities() {}

    public static void initialize(Context context) {
        if (context == null) return;
        Context appContext = context.getApplicationContext();
        Context safeContext = appContext != null ? appContext : context;
        TelegramUiAndroidUtilities.initialize(safeContext);
        density = safeContext.getResources().getDisplayMetrics().density;

        android.util.DisplayMetrics metrics = safeContext.getResources().getDisplayMetrics();
        displaySize.set(metrics.widthPixels, metrics.heightPixels);
        touchSlop = ViewConfiguration.get(safeContext).getScaledTouchSlop();
        tablet = safeContext.getResources().getConfiguration().smallestScreenWidthDp >= 600;

        int statusBarResource = safeContext.getResources().getIdentifier(
            "status_bar_height", "dimen", "android"
        );
        statusBarHeight = statusBarResource > 0
            ? safeContext.getResources().getDimensionPixelSize(statusBarResource)
            : 0;
    }

    public static int dp(float value) {
        if (value == 0f) return 0;
        return (int) Math.ceil(density * value);
    }

    public static int dp(int value) {
        return dp((float) value);
    }

    public static float dpf2(float value) {
        return value == 0f ? 0f : density * value;
    }

    public static int lerp(int start, int end, float amount) {
        return (int) (start + amount * (end - start));
    }

    public static float lerp(float start, float end, float amount) {
        return start + amount * (end - start);
    }

    public static float cascade(float progress, float position, float count, float waveLength) {
        if (count <= 0f) return progress;
        float waveDuration = 1f / count * Math.min(waveLength, count);
        float waveOffset = position / count * (1f - waveDuration);
        float value = (progress - waveOffset) / waveDuration;
        return Math.max(0f, Math.min(1f, value));
    }

    public static Typeface bold() {
        return Typeface.create("sans-serif-medium", Typeface.NORMAL);
    }

    public static boolean isTablet() {
        return tablet;
    }

    public static void setLightStatusBar(Activity activity, boolean enable) {
        if (activity == null) return;
        WindowCompat.getInsetsController(
            activity.getWindow(),
            activity.getWindow().getDecorView()
        ).setAppearanceLightStatusBars(enable);
    }

    /**
     * Telegram's text-arrow ImageSpan assets are not part of this UI subset.
     * Returning the localized text intact is safer than loading a Telegram
     * drawable/resource ID from the upstream app.
     */
    public static CharSequence replaceArrows(
        CharSequence text,
        boolean link,
        float translateX,
        float translateY
    ) {
        return text;
    }

    public static CharSequence replaceArrows(CharSequence text, boolean link) {
        return text;
    }

    public static void runOnUIThread(Runnable runnable) {
        runOnUIThread(runnable, 0);
    }

    public static void runOnUIThread(Runnable runnable, long delayMillis) {
        if (runnable == null) return;
        if (delayMillis <= 0) {
            UI_HANDLER.post(runnable);
        } else {
            UI_HANDLER.postDelayed(runnable, delayMillis);
        }
    }

    public static void cancelRunOnUIThread(Runnable runnable) {
        if (runnable != null) UI_HANDLER.removeCallbacks(runnable);
    }

    public static boolean showKeyboard(View view) {
        if (view == null) return false;
        try {
            InputMethodManager manager = (InputMethodManager) view.getContext()
                .getSystemService(Context.INPUT_METHOD_SERVICE);
            return manager != null && manager.showSoftInput(
                view, InputMethodManager.SHOW_IMPLICIT
            );
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    public static void hideKeyboard(View view) {
        if (view == null) return;
        try {
            InputMethodManager manager = (InputMethodManager) view.getContext()
                .getSystemService(Context.INPUT_METHOD_SERVICE);
            if (manager != null && manager.isActive()) {
                manager.hideSoftInputFromWindow(view.getWindowToken(), 0);
            }
        } catch (RuntimeException ignored) {
            // A detached view or a shutting-down IME must not crash UI teardown.
        }
    }

    public static void updateImageViewImageAnimated(ImageView imageView, int resourceId) {
        if (imageView == null) return;
        try {
            Drawable drawable = androidx.core.content.ContextCompat.getDrawable(
                imageView.getContext(), resourceId
            );
            updateImageViewImageAnimated(imageView, drawable);
        } catch (RuntimeException ignored) {
            imageView.setImageResource(resourceId);
        }
    }

    public static void updateImageViewImageAnimated(ImageView imageView, Drawable drawable) {
        if (imageView == null || imageView.getDrawable() == drawable) return;
        android.animation.ValueAnimator animator =
            android.animation.ValueAnimator.ofFloat(0f, 1f).setDuration(150);
        java.util.concurrent.atomic.AtomicBoolean changed =
            new java.util.concurrent.atomic.AtomicBoolean(false);
        animator.addUpdateListener(animation -> {
            float value = (float) animation.getAnimatedValue();
            float scale = 0.5f + Math.abs(value - 0.5f);
            imageView.setScaleX(scale);
            imageView.setScaleY(scale);
            if (value >= 0.5f && changed.compareAndSet(false, true)) {
                imageView.setImageDrawable(drawable);
            }
        });
        animator.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                imageView.setScaleX(1f);
                imageView.setScaleY(1f);
            }

            @Override
            public void onAnimationCancel(android.animation.Animator animation) {
                imageView.setScaleX(1f);
                imageView.setScaleY(1f);
            }
        });
        animator.start();
    }
}
