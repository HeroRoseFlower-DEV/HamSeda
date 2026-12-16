package org.telegram.messenger;

import android.content.Context;

import com.hamseda.walkie.telegrambridge.TelegramUiAndroidUtilities;

/**
 * Minimal AndroidUtilities compatibility facade for directly ported Telegram
 * UI layout primitives. Methods are intentionally limited to the supported
 * UI dependency closure; Telegram account, notification, network and storage
 * services are not represented here.
 */
public final class AndroidUtilities {
    private AndroidUtilities() {}

    public static void initialize(Context context) {
        TelegramUiAndroidUtilities.initialize(context);
    }

    public static int dp(float value) {
        return TelegramUiAndroidUtilities.dp(value);
    }

    public static int dp(int value) {
        return TelegramUiAndroidUtilities.dp(value);
    }

    public static float dpf2(float value) {
        return TelegramUiAndroidUtilities.dpf2(value);
    }

    public static float lerp(float start, float end, float amount) {
        return TelegramUiAndroidUtilities.lerp(start, end, amount);
    }
}
