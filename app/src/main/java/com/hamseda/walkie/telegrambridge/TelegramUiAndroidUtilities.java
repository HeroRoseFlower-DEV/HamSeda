package com.hamseda.walkie.telegrambridge;

import android.content.Context;
import android.content.res.Resources;

/**
 * Narrow AndroidUtilities compatibility surface used by directly imported
 * Telegram UI drawables. It deliberately avoids Telegram's messenger runtime,
 * account, theme, notification, network, and storage layers.
 */
public final class TelegramUiAndroidUtilities {
    private static volatile float density =
        Resources.getSystem().getDisplayMetrics().density;

    private TelegramUiAndroidUtilities() {
    }

    public static void initialize(Context context) {
        if (context != null) {
            density = context.getResources().getDisplayMetrics().density;
        }
    }

    public static int dp(float value) {
        return (int) Math.ceil(density * value);
    }

    public static float density() {
        return density;
    }

    public static float dpf2(float value) {
        return value == 0 ? 0 : density * value;
    }

    /** Exact arithmetic equivalent of Telegram AndroidUtilities.getOffsetColor. */
    public static int getOffsetColor(int color1, int color2, float offset, float alpha) {
        int rF = android.graphics.Color.red(color2);
        int gF = android.graphics.Color.green(color2);
        int bF = android.graphics.Color.blue(color2);
        int aF = android.graphics.Color.alpha(color2);
        int rS = android.graphics.Color.red(color1);
        int gS = android.graphics.Color.green(color1);
        int bS = android.graphics.Color.blue(color1);
        int aS = android.graphics.Color.alpha(color1);
        return android.graphics.Color.argb(
            (int) ((aS + (aF - aS) * offset) * alpha),
            (int) (rS + (rF - rS) * offset),
            (int) (gS + (gF - gS) * offset),
            (int) (bS + (bF - bS) * offset)
        );
    }

    /** Exact positive-angle normalizer used by Telegram's media progress drawable. */
    public static float getCircleValue(float value) {
        while (value > 360) {
            value -= 360;
        }
        return value;
    }

    public static float lerp(float start, float end, float amount) {
        return start + (end - start) * amount;
    }
}
