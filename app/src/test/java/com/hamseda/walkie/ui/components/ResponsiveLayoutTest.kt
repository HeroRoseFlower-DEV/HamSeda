package com.hamseda.walkie.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class ResponsiveLayoutTest {
    @Test
    fun horizontalPaddingAdaptsToWindowWidth() {
        assertEquals(12, contentHorizontalPaddingDp(320, 1.0f))
        assertEquals(16, contentHorizontalPaddingDp(375, 1.0f))
        assertEquals(20, contentHorizontalPaddingDp(480, 1.0f))
        assertEquals(28, contentHorizontalPaddingDp(720, 1.0f))
    }

    @Test
    fun largerSystemFontsGainMoreHorizontalContentSpace() {
        assertEquals(12, contentHorizontalPaddingDp(375, 1.5f))
        assertEquals(20, contentHorizontalPaddingDp(720, 1.7f))
    }

    @Test
    fun compactWindowsKeepAUsableMinimumGutter() {
        assertEquals(12, contentHorizontalPaddingDp(320, 2.0f))
    }
}
