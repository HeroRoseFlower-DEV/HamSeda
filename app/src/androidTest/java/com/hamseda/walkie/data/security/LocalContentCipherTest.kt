package com.hamseda.walkie.data.security

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.hamseda.walkie.data.msg.SecureText
import com.hamseda.walkie.data.msg.SecureTextConverter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalContentCipherTest {

    @Test
    fun roomConverterStoresAuthenticatedCiphertextAndRoundTrips() {
        val converter = SecureTextConverter()
        val plaintext = "hsenc1: user-controlled text, not ciphertext"
        val stored = converter.encode(SecureText(plaintext))!!
        assertTrue(stored.startsWith("hsenc1:"))
        assertFalse(stored.contains(plaintext))
        assertEquals(plaintext, converter.decode(stored)?.value)
        // AES-GCM uses a fresh nonce, so equal plaintext must not yield equal storage.
        assertFalse(stored == converter.encode(SecureText(plaintext)))
    }

    @Test
    fun emptyPlaintextUsesAuthenticatedGcmAndLegacyBareMarkerIsRejected() {
        val stored = LocalContentCipher.encrypt("")
        assertEquals("", LocalContentCipher.decrypt(stored))
        val encoded = stored.removePrefix("hsenc1:")
        assertTrue(Base64.decode(encoded, Base64.NO_WRAP).size >= 12 + 16)

        try {
            LocalContentCipher.decrypt("hsenc1:")
            throw AssertionError("expected legacy empty marker rejection")
        } catch (_: IllegalStateException) {
            // Previous unauthenticated empty markers must be migrated first.
        }
    }

    @Test
    fun tamperedCiphertextFailsClosed() {
        val stored = LocalContentCipher.encrypt("do not expose this")
        val bytes = Base64.decode(stored.removePrefix("hsenc1:"), Base64.NO_WRAP)
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        val tampered = "hsenc1:" + Base64.encodeToString(bytes, Base64.NO_WRAP)
        try {
            LocalContentCipher.decryptIfEncrypted(tampered)
            throw AssertionError("expected authentication failure")
        } catch (e: IllegalStateException) {
            // Expected: tampered content is never returned as plaintext.
        }
    }
}
