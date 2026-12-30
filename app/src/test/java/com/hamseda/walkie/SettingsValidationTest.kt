package com.hamseda.walkie

import androidx.datastore.core.CorruptionException
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import com.hamseda.walkie.data.normalizeLanguageCode
import com.hamseda.walkie.data.recoverWithDefaults
import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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

    @Test
    fun `corrupted settings file recovers to empty preferences`() = runBlocking {
        // CorruptionException is what DataStore throws for an unreadable
        // preferences file; collectors must see defaults, not crash-loop.
        var reported: IOException? = null
        val recovered = flow<Preferences> { throw CorruptionException("bad file", IOException("crc")) }
            .recoverWithDefaults { reported = it }
            .first()
        assertEquals(emptyPreferences(), recovered)
        assertTrue(reported is CorruptionException)
    }

    @Test
    fun `io read failure recovers to empty preferences`() = runBlocking {
        val recovered = flow<Preferences> { throw IOException("disk error") }
            .recoverWithDefaults()
            .first()
        assertEquals(emptyPreferences(), recovered)
    }

    @Test
    fun `readable settings pass through unchanged`() = runBlocking {
        val key = booleanPreferencesKey("speakerphone")
        val stored = preferencesOf(key to false)
        val values = flowOf(stored).recoverWithDefaults().toList()
        assertEquals(listOf(stored), values)
        assertEquals(false, values.single()[key])
    }

    @Test
    fun `non-io errors still propagate`() = runBlocking {
        try {
            flow<Preferences> { throw IllegalStateException("bug") }
                .recoverWithDefaults()
                .first()
            fail("expected IllegalStateException to propagate")
        } catch (expected: IllegalStateException) {
            assertEquals("bug", expected.message)
        }
    }
}
