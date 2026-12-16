package org.telegram.messenger;

import android.content.Context;
import android.content.res.Configuration;
import android.text.TextUtils;
import android.view.View;

import java.util.Locale;

/**
 * Locale-only compatibility surface needed by Telegram's native layout
 * primitives. It does not initialize Telegram account or localization state.
 */
public final class LocaleController {
    public static volatile boolean isRTL;

    private LocaleController() {}

    public static void initialize(Context context) {
        if (context == null) {
            isRTL = false;
            return;
        }
        Configuration configuration = context.getResources().getConfiguration();
        Locale locale = configuration.getLocales().isEmpty()
            ? Locale.getDefault()
            : configuration.getLocales().get(0);
        isRTL = isRtl(locale);
    }

    public static boolean isRtl(Locale locale) {
        return TextUtils.getLayoutDirectionFromLocale(locale == null ? Locale.getDefault() : locale)
            == View.LAYOUT_DIRECTION_RTL;
    }
}
