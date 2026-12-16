package com.hamseda.walkie.telegrambridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.messenger.LocaleController
import java.util.Locale

class TelegramUiLocaleTest {
    @Test
    fun persianAndArabicAreRightToLeft() {
        assertTrue(LocaleController.isRtl(Locale("fa")))
        assertTrue(LocaleController.isRtl(Locale("ar")))
    }

    @Test
    fun englishAndGermanAreLeftToRight() {
        assertFalse(LocaleController.isRtl(Locale("en")))
        assertFalse(LocaleController.isRtl(Locale("de")))
    }
}
