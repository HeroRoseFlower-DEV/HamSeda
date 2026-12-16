package com.hamseda.walkie.telegrambridge;

/**
 * Small, pure-Java palette mapping for the Telegram UI compatibility layer.
 * Values mirror HamSeda's existing light/dark action-bar colors.
 */
public final class TelegramUiPalette {
    private TelegramUiPalette() {}

    public static final int KEY_ACTION_BAR_DEFAULT = 0x710001;
    public static final int KEY_ACTION_BAR_TITLE = 0x710002;
    public static final int KEY_ACTION_BAR_SUBTITLE = 0x710003;
    public static final int KEY_ACTION_BAR_ICON = 0x710004;
    public static final int KEY_ACTION_BAR_ACCENT = 0x710005;
    public static final int KEY_ACTION_MODE_BACKGROUND = 0x710006;
    public static final int KEY_ACTION_MODE_TOP = 0x710007;
    public static final int KEY_WINDOW_BACKGROUND_GRAY = 0x710008;

    public static int colorForKey(int key, boolean dark) {
        switch (key) {
            case KEY_ACTION_BAR_DEFAULT:
                return dark ? 0xff212d3b : 0xffffffff;
            case KEY_ACTION_BAR_TITLE:
            case KEY_ACTION_BAR_ICON:
                return dark ? 0xfff5f5f5 : 0xff212121;
            case KEY_ACTION_BAR_SUBTITLE:
                return dark ? 0xff9ba7b2 : 0xff707579;
            case KEY_ACTION_BAR_ACCENT:
                return dark ? 0xff70b7f5 : 0xff3390ec;
            case KEY_ACTION_MODE_BACKGROUND:
                return dark ? 0xff17212b : 0xffe7f2fc;
            case KEY_ACTION_MODE_TOP:
                return dark ? 0xff212d3b : 0xfff4f4f5;
            case KEY_WINDOW_BACKGROUND_GRAY:
                return dark ? 0xff17212b : 0xfff4f4f5;
            default:
                return dark ? 0xff212d3b : 0xffffffff;
        }
    }
}
