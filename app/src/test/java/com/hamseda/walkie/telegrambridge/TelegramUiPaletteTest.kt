package com.hamseda.walkie.telegrambridge

import org.junit.Assert.assertEquals
import org.junit.Test

class TelegramUiPaletteTest {
    @Test
    fun actionBarPaletteMatchesLightTheme() {
        assertEquals(0xffffffff.toInt(), TelegramUiPalette.colorForKey(TelegramUiPalette.KEY_ACTION_BAR_DEFAULT, false))
        assertEquals(0xff212121.toInt(), TelegramUiPalette.colorForKey(TelegramUiPalette.KEY_ACTION_BAR_TITLE, false))
        assertEquals(0xff707579.toInt(), TelegramUiPalette.colorForKey(TelegramUiPalette.KEY_ACTION_BAR_SUBTITLE, false))
        assertEquals(0xff3390ec.toInt(), TelegramUiPalette.colorForKey(TelegramUiPalette.KEY_ACTION_BAR_ACCENT, false))
    }

    @Test
    fun actionBarPaletteMatchesDarkTheme() {
        assertEquals(0xff212d3b.toInt(), TelegramUiPalette.colorForKey(TelegramUiPalette.KEY_ACTION_BAR_DEFAULT, true))
        assertEquals(0xfff5f5f5.toInt(), TelegramUiPalette.colorForKey(TelegramUiPalette.KEY_ACTION_BAR_TITLE, true))
        assertEquals(0xff9ba7b2.toInt(), TelegramUiPalette.colorForKey(TelegramUiPalette.KEY_ACTION_BAR_SUBTITLE, true))
        assertEquals(0xff70b7f5.toInt(), TelegramUiPalette.colorForKey(TelegramUiPalette.KEY_ACTION_BAR_ACCENT, true))
    }
}
