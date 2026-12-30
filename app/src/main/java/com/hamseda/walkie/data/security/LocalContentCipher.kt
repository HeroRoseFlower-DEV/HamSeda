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
    @Volatile private var keyCreationLocked = false

    /**
     * Call once encrypted values have been persisted. If the Keystore alias
     * later disappears (for example after key invalidation/data restore), new
     * ciphertext must not be written under a replacement key: that would make
     * every older value permanently unreadable.
     */
    fun requireExistingKey() {
        synchronized(this) { keyCreationLocked = true }
    }

    /** True when a previously generated app-scoped AES key is still present. */
    fun hasExistingKey(): Boolean = synchronized(this) {
        cachedKey?.let { return@synchronized true }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) cachedKey = existing
        existing != null
    }

    /**
     * Like [hasExistingKey] but bypasses the in-process cache, so key
     * loss that happens while the process is alive is still detected
     * (the cache would otherwise report a deleted key as present).
     * Also drops a stale cached key when the alias is gone, so later
     * encrypt/decrypt attempts fail closed instead of using a key the
     * Keystore no longer holds.
     */
    fun hasExistingKeyUncached(): Boolean = synchronized(this) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(KEY_ALIAS, null) as? SecretKey
        cachedKey = existing
        existing != null
    }

    /**
     * Prepares for a fresh encrypted store after the old one was
     * quarantined (see MessageDatabase.quarantineEncryptedStore):
     * forgets the cached key and re-allows key creation. Must ONLY be
     * called once no live database references ciphertext under the old
     * key — otherwise new writes would be encrypted under a replacement
     * key and mixed with unreadable old rows.
     */
    fun resetAfterQuarantine() {
        synchronized(this) {
            cachedKey = null
            keyCreationLocked = false
        }
    }

    /** Creates the key only when no persisted ciphertext is known to depend on it. */
    fun ensureKeyForMigration() {
        key()
    }

    fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        // Android Keystore requires the provider to generate the IV when
        // randomizedEncryptionRequired is enabled on the key.
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val nonce = cipher.iv
            ?: throw IllegalStateException("Android Keystore did not generate an AES-GCM nonce")
        if (nonce.size != NONCE_BYTES) {
            nonce.fill(0)
            throw IllegalStateException("Android Keystore generated an unexpected AES-GCM nonce length")
        }
        val plaintextBytes = plaintext.toByteArray(Charsets.UTF_8)
        try {
            val encrypted = cipher.doFinal(plaintextBytes)
            val payload = ByteArray(nonce.size + encrypted.size)
            try {
                nonce.copyInto(payload)
                encrypted.copyInto(payload, nonce.size)
                return PREFIX + Base64.encodeToString(payload, Base64.NO_WRAP)
            } finally {
                payload.fill(0)
                encrypted.fill(0)
                nonce.fill(0)
            }
        } finally {
            plaintextBytes.fill(0)
        }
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
            payload.fill(0)
            throw IllegalStateException("Stored HamSeda content is truncated")
        }
        val nonce = payload.copyOfRange(0, NONCE_BYTES)
        val ciphertext = payload.copyOfRange(NONCE_BYTES, payload.size)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(requireExisting = true), GCMParameterSpec(TAG_BITS, nonce))
            val plaintext = cipher.doFinal(ciphertext)
            try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(plaintext))
                    .toString()
            } finally {
                plaintext.fill(0)
            }
        } catch (e: Exception) {
            throw IllegalStateException("Could not authenticate or decode encrypted HamSeda content", e)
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


    private fun key(requireExisting: Boolean = false): SecretKey {
        cachedKey?.let { return it }
        synchronized(this) {
            cachedKey?.let { return it }
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existing = store.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) {
                cachedKey = existing
                return existing
            }
            if (requireExisting || keyCreationLocked) {
                keyCreationLocked = true
                throw IllegalStateException("The existing HamSeda encryption key is missing; refusing to replace it")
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
