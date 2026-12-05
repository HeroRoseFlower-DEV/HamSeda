package com.hamseda.walkie.data.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-256-GCM field encryption backed by a non-exportable Android Keystore key.
 * Ciphertext is version-prefixed so future key rotation can be explicit.
 */
object LocalContentCipher {
    private const val KEY_ALIAS = "hamseda.local-content.v1"
    private const val PREFIX = "hsenc1:"
    private const val NONCE_BYTES = 12
    private const val TAG_BITS = 128
    @Volatile private var cachedKey: SecretKey? = null

    fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        // Android Keystore requires the provider to generate the IV when
        // randomizedEncryptionRequired is enabled on the key.
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val nonce = cipher.iv
            ?: throw IllegalStateException("Android Keystore did not generate an AES-GCM nonce")
        if (nonce.size != NONCE_BYTES) {
            throw IllegalStateException("Android Keystore generated an unexpected AES-GCM nonce length")
        }
        val encrypted = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return PREFIX + Base64.encodeToString(nonce + encrypted, Base64.NO_WRAP)
    }

    /**
     * Strictly decodes an authenticated value. Callers must never fall back
     * to plaintext for database fields after the atomic migration marker is set.
     */
    fun decrypt(value: String): String {
        if (!value.startsWith(PREFIX)) {
            throw IllegalStateException("Stored HamSeda content is missing its encryption marker")
        }
        val payload = try {
            Base64.decode(value.removePrefix(PREFIX), Base64.NO_WRAP)
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException("Stored HamSeda content is malformed", e)
        }
        if (payload.isEmpty()) {
            throw IllegalStateException("Stored HamSeda content uses the unauthenticated legacy empty marker")
        }
        if (payload.size < NONCE_BYTES + 16) {
            throw IllegalStateException("Stored HamSeda content is truncated")
        }
        val nonce = payload.copyOfRange(0, NONCE_BYTES)
        val ciphertext = payload.copyOfRange(NONCE_BYTES, payload.size)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, nonce))
            cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
        } catch (e: Exception) {
            throw IllegalStateException("Could not authenticate encrypted HamSeda content", e)
        } finally {
            nonce.fill(0)
            ciphertext.fill(0)
            payload.fill(0)
        }
    }

    /** Old builds represented empty values with the unauthenticated bare prefix. */
    fun isLegacyEmpty(value: String): Boolean = value == PREFIX

    /** Format check for callers that have a separate, trusted migration marker. */
    fun isEncrypted(value: String): Boolean = value.startsWith(PREFIX)

    /** Legacy helper retained for migrations that explicitly know a value is plaintext or ciphertext. */
    fun decryptIfEncrypted(value: String): String =
        if (isEncrypted(value)) decrypt(value) else value


    private fun key(): SecretKey {
        cachedKey?.let { return it }
        synchronized(this) {
            cachedKey?.let { return it }
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existing = store.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) {
                cachedKey = existing
                return existing
            }
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
            return generator.generateKey().also { cachedKey = it }
        }
    }
}
