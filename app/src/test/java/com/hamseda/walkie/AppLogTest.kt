package com.hamseda.walkie

import com.hamseda.walkie.util.AppLog
import org.junit.After
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

class AppLogTest {

    @After
    fun clearLog() {
        AppLog.clear()
    }

    @Test
    fun `diagnostics redact Bluetooth MAC and local IPv4 addresses`() {
        AppLog.clear()
        AppLog.log("test", "peer=192.168.49.1 bluetooth=aa:bb:cc:11:22:33")

        val dump = AppLog.dump()
        assertFalse(dump.contains("192.168.49.1"))
        assertFalse(dump.contains("aa:bb:cc:11:22:33"))
        assertTrue(dump.contains("[IP]"))
        assertTrue(dump.contains("[MAC]"))
    }

    @Test
    fun `diagnostics redact IPv6 literals and zone identifiers`() {
        AppLog.clear()
        AppLog.log("test", "compressed=2001:db8::1 local=fe80::1%wlan0 loopback=::1")

        val dump = AppLog.dump()
        assertFalse(dump.contains("2001:db8::1"))
        assertFalse(dump.contains("fe80::1%wlan0"))
        assertFalse(dump.contains("::1"))
        assertTrue(dump.contains("[IPv6]"))
    }

    @Test
    fun `IPv6 redaction preserves ordinary colons and time-like values`() {
        AppLog.clear()
        AppLog.log(
            "test",
            "IOException: read failed; preflight: sdk=36; status=10:30:00; address=fe80::1%wlan0",
        )

        val dump = AppLog.dump()
        assertTrue(dump.contains("IOException: read failed"))
        assertTrue(dump.contains("preflight: sdk=36"))
        assertTrue(dump.contains("status=10:30:00"))
        assertFalse(dump.contains("fe80::1%wlan0"))
        assertTrue(dump.contains("[IPv6]"))
    }

    @Test
    fun `diagnostics redact hyphenated MAC addresses`() {
        AppLog.clear()
        AppLog.log("test", "device=AA-BB-CC-11-22-33")
        assertFalse(AppLog.dump().contains("AA-BB-CC-11-22-33"))
        assertTrue(AppLog.dump().contains("[MAC]"))
    }

    @Test
    fun `diagnostics redact explicitly labeled key nonce and SAS fields`() {
        AppLog.clear()
        AppLog.log(
            "test",
            "privateKey=deadbeef derived_key:0123456789abcdef nonce=00112233445566778899aabb " +
                "sas=123456 sas_code:654321 audio-key=abcdef controlKey=feedface",
        )

        val dump = AppLog.dump()
        listOf(
            "deadbeef", "0123456789abcdef", "00112233445566778899aabb",
            "123456", "654321", "abcdef", "feedface",
        ).forEach { assertFalse("secret leaked: $it", dump.contains(it)) }
        assertTrue(dump.contains("privateKey=[REDACTED]"))
        assertTrue(dump.contains("nonce=[REDACTED]"))
        assertTrue(dump.contains("sas=[REDACTED]"))
    }

    @Test
    fun `diagnostics normalize control characters and cap message length`() {
        AppLog.clear()
        AppLog.log("test", "before\r\nafter\u0000" + "x".repeat(5000))

        val message = AppLog.entries.value.single().message
        assertFalse(message.contains('\n'))
        assertFalse(message.contains('\r'))
        assertFalse(message.any { it.code < 0x20 || it.code == 0x7F })
        assertTrue(message.length <= 1024)
        assertTrue(message.endsWith("[truncated]"))
    }

    @Test
    fun `diagnostic entry ids remain unique and ordered after ring buffer wraps`() {
        AppLog.clear()
        repeat(350) { index -> AppLog.log("test", "event-$index") }
        val entries = AppLog.entries.value
        val ids = entries.map { it.id }
        assertEquals(300, entries.size)
        assertEquals(300, ids.toSet().size)
        assertTrue(ids.zipWithNext().all { (previous, next) -> previous < next })
        assertEquals(299L, entries.last().id - entries.first().id)
    }

    @Test
    fun `clearing diagnostics never reuses a previous entry id`() {
        AppLog.clear()
        AppLog.log("test", "before-clear")
        val firstId = AppLog.entries.value.single().id
        AppLog.clear()
        AppLog.log("test", "after-clear")
        val nextId = AppLog.entries.value.single().id
        assertTrue(nextId > firstId)
    }

    @Test
    fun `diagnostics bound long input before retaining it`() {
        AppLog.clear()
        AppLog.log("test", "aa:bb:cc:dd:ee:ff " + "z".repeat(100_000))
        val message = AppLog.entries.value.single().message
        assertTrue(message.length <= 1024)
        assertTrue(message.startsWith("[MAC]"))
        assertTrue(message.endsWith("[truncated]"))
    }
}
