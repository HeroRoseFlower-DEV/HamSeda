package com.hamseda.walkie.telegrambridge;

import android.content.Context;
import android.content.res.Resources;

/**
 * Minimal compatibility surface for the upstream Telegram BackDrawable.
 *
 * It intentionally exposes only the two AndroidUtilities helpers actually
 * consumed by that source file. It does not import Telegram's messenger
 * runtime, account, network, or storage layer.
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
        return (int) (density * value + 0.5f);
    }

    public static float density() {
        return density;
    }

    public static float lerp(float start, float end, float amount) {
        return start + (end - start) * amount;
    }
}
