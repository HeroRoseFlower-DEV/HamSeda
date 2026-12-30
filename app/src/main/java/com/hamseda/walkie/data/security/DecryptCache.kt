package com.hamseda.walkie.data.security

/**
 * Bounded LRU cache from stored ciphertext to decrypted plaintext.
 *
 * Room re-runs a Flow query on every table invalidation and the
 * [com.hamseda.walkie.data.msg.SecureText] type converter used to run a
 * Keystore AES-GCM decrypt for every row of the full history on every
 * emission (a single state tick re-decrypted the whole conversation).
 * Callers now read raw ciphertext rows and decode through this cache:
 * unchanged rows are map hits, only genuinely new/changed ciphertext
 * reaches the Keystore. Ciphertext is a safe key — AES-GCM with a fresh
 * nonce makes every stored value unique, so a changed row always has a
 * different key.
 *
 * Failure isolation: a value that fails to decrypt (corrupt row, lost
 * key) returns null instead of throwing, so one bad row degrades to a
 * placeholder instead of killing the whole Flow. Failures are cached
 * too — a corrupt row must not re-hit the Keystore on every emission —
 * and [onFirstFailure] fires once per distinct bad value so the damage
 * can be counted/surfaced. A process restart clears the cache, which is
 * also when a restored key would take effect.
 *
 * Memory bound is by total retained characters (ciphertext + plaintext),
 * not entry count: message bodies can be ~61 KiB, so a count-only cap
 * could retain hundreds of MiB. Plaintext retention is not a new
 * exposure class — the UI list already holds the same strings — but it
 * is capped regardless.
 */
class DecryptCache(
    private val maxChars: Int = DEFAULT_MAX_CHARS,
    private val decryptor: (String) -> String = LocalContentCipher::decrypt,
    private val onFirstFailure: () -> Unit = { ContentKeyHealth.reportCorruptValue() },
) {
    // Access-ordered; guarded by `this`. Values are nullable: a present
    // key with a null value is a cached failure.
    private val entries = LinkedHashMap<String, String?>(64, 0.75f, true)
    private var retainedChars = 0

    /** Plaintext for [ciphertext], or null if it cannot be decrypted. */
    fun decryptOrNull(ciphertext: String): String? {
        synchronized(this) {
            if (entries.containsKey(ciphertext)) return entries[ciphertext]
        }
        // Decrypt outside the lock: Keystore work must not serialize
        // unrelated readers. A racing duplicate decrypt is harmless —
        // both produce the same plaintext and the second insert wins.
        val plaintext = try {
            decryptor(ciphertext)
        } catch (error: Exception) {
            null
        }
        synchronized(this) {
            if (!entries.containsKey(ciphertext)) {
                if (plaintext == null) onFirstFailure()
                entries[ciphertext] = plaintext
                retainedChars += ciphertext.length + (plaintext?.length ?: 0)
                evictLocked()
            }
            return entries[ciphertext]
        }
    }

    private fun evictLocked() {
        val iterator = entries.entries.iterator()
        while (retainedChars > maxChars && iterator.hasNext()) {
            val eldest = iterator.next()
            // Never evict the entry just inserted (it is the MRU, so it
            // is last; this guard only matters for a single value larger
            // than the whole budget, which we keep rather than thrash).
            if (entries.size == 1) break
            retainedChars -= eldest.key.length + (eldest.value?.length ?: 0)
            iterator.remove()
        }
    }

    companion object {
        /** ~2M chars ≈ a few MiB worst case; covers thousands of normal rows. */
        const val DEFAULT_MAX_CHARS = 2_000_000

        /** Shared instance for all message/peer decoding in the process. */
        val shared = DecryptCache()
    }
}
