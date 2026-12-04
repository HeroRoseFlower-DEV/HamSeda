package com.hamseda.walkie

import com.hamseda.walkie.data.normalizeLanguageCode
import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsValidationTest {
    @Test
    fun `language preference accepts only explicit supported locales`() {
        assertEquals("fa", normalizeLanguageCode("fa"))
        assertEquals("en", normalizeLanguageCode("en"))
        assertEquals("", normalizeLanguageCode(null))
        assertEquals("", normalizeLanguageCode(""))
        assertEquals("", normalizeLanguageCode("fa-IR"))
        assertEquals("", normalizeLanguageCode("../../en"))
    }
}