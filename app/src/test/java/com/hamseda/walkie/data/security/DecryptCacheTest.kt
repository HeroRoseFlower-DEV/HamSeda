package com.hamseda.walkie.data.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The decrypt cache is what stops every Flow emission from re-running a
 * Keystore decrypt over the full history, and what isolates one corrupt
 * row from the rest of the conversation.
 */
class DecryptCacheTest {

    @Test
    fun `unchanged ciphertext decrypts only once`() {
        var calls = 0
        val cache = DecryptCache(decryptor = { calls++; "plain-$it" }, onFirstFailure = {})
        repeat(50) {
            assertEquals("plain-a", cache.decryptOrNull("a"))
            assertEquals("plain-b", cache.decryptOrNull("b"))
        }
        assertEquals(2, calls)
    }

    @Test
    fun `corrupt value returns null, is cached, and reports once`() {
        var calls = 0
        var failures = 0
        val cache = DecryptCache(
            decryptor = { calls++; throw IllegalStateException("bad tag") },
            onFirstFailure = { failures++ },
        )
        repeat(10) { assertNull(cache.decryptOrNull("corrupt")) }
        // Neither the Keystore nor the failure counter is hit per emission.
        assertEquals(1, calls)
        assertEquals(1, failures)
    }

    @Test
    fun `one corrupt value does not affect neighbours`() {
        val cache = DecryptCache(
            decryptor = { if (it == "bad") throw IllegalStateException() else "ok-$it" },
            onFirstFailure = {},
        )
        assertEquals("ok-1", cache.decryptOrNull("1"))
        assertNull(cache.decryptOrNull("bad"))
        assertEquals("ok-2", cache.decryptOrNull("2"))
        assertEquals("ok-1", cache.decryptOrNull("1"))
    }

    @Test
    fun `char budget evicts least recently used`() {
        var calls = 0
        // Each entry retains key+value = 2 chars for 1-char inputs.
        val cache = DecryptCache(
            maxChars = 4,
            decryptor = { calls++; it },
            onFirstFailure = {},
        )
        cache.decryptOrNull("a")
        cache.decryptOrNull("b")
        cache.decryptOrNull("a") // touch a; b is now LRU
        cache.decryptOrNull("c") // over budget: evicts b
        assertEquals(3, calls)
        cache.decryptOrNull("a")
        cache.decryptOrNull("c")
        assertEquals(3, calls) // a and c survived
        cache.decryptOrNull("b")
        assertEquals(4, calls) // b had been evicted
    }

    @Test
    fun `empty plaintext is cached, not confused with failure`() {
        var calls = 0
        var failures = 0
        val cache = DecryptCache(
            decryptor = { calls++; "" },
            onFirstFailure = { failures++ },
        )
        repeat(5) { assertEquals("", cache.decryptOrNull("empty-cipher")) }
        assertEquals(1, calls)
        assertEquals(0, failures)
    }

    @Test
    fun `evicted failure is retried and reported again`() {
        var calls = 0
        var failures = 0
        // Budget holds one 1-char entry (key+value = 2 chars); the
        // failure entry retains only its key.
        val cache = DecryptCache(
            maxChars = 2,
            decryptor = {
                calls++
                if (it == "x") throw IllegalStateException("bad tag") else it
            },
            onFirstFailure = { failures++ },
        )
        assertNull(cache.decryptOrNull("x"))
        assertEquals("y", cache.decryptOrNull("y")) // evicts the failure
        assertNull(cache.decryptOrNull("x")) // retried after eviction
        assertEquals(3, calls)
        assertEquals(2, failures)
    }

    @Test
    fun `concurrent readers all get correct results`() {
        val cache = DecryptCache(
            decryptor = { "plain-$it" },
            onFirstFailure = {},
        )
        val failures = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val threads = (1..8).map { t ->
            Thread {
                repeat(200) { i ->
                    val key = "k${(i + t) % 16}"
                    val got = cache.decryptOrNull(key)
                    if (got != "plain-$key") failures.add("$key -> $got")
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(emptyList<String>(), failures.toList())
    }

    @Test
    fun `single oversize value is kept rather than thrashing`() {
        var calls = 0
        val cache = DecryptCache(
            maxChars = 4,
            decryptor = { calls++; "x".repeat(100) },
            onFirstFailure = {},
        )
        repeat(3) { assertEquals(100, cache.decryptOrNull("big")?.length) }
        assertEquals(1, calls)
    }
}
