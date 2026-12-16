package org.telegram.messenger;

import android.content.Context;
import android.content.res.Configuration;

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

    /**
     * Android-independent RTL language/script detection so the locale policy
     * is also testable in local JVM tests without Android framework stubs.
     */
    public static boolean isRtl(Locale locale) {
        Locale value = locale == null ? Locale.getDefault() : locale;
        String script = value.getScript();
        if ("Arab".equalsIgnoreCase(script) ||
            "Hebr".equalsIgnoreCase(script) ||
            "Thaa".equalsIgnoreCase(script) ||
            "Nkoo".equalsIgnoreCase(script) ||
            "Adlm".equalsIgnoreCase(script) ||
            "Rohg".equalsIgnoreCase(script) ||
            "Syrc".equalsIgnoreCase(script)) {
            return true;
        }

        String language = value.getLanguage();
        switch (language) {
            case "ar":
            case "fa":
            case "he":
            case "iw":
            case "ur":
            case "ps":
            case "sd":
            case "ug":
            case "yi":
            case "dv":
            case "ku":
                return true;
            default:
                return false;
        }
    }
}
