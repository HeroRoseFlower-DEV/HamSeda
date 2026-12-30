package com.hamseda.walkie.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalSendStorageTest {

    private fun utf8Bytes(value: String): Int = value.toByteArray(Charsets.UTF_8).size

    @Test
    fun shortNamesAreUnchanged() {
        assertEquals("report.pdf", truncateFileNameToUtf8Bytes("report.pdf"))
        assertEquals("گزارش.pdf", truncateFileNameToUtf8Bytes("گزارش.pdf"))
        assertEquals("no-extension", truncateFileNameToUtf8Bytes("no-extension"))
    }

    @Test
    fun longAsciiNameTruncatesToByteBudgetPreservingExtension() {
        val name = "a".repeat(300) + ".pdf"
        val truncated = truncateFileNameToUtf8Bytes(name)
        assertEquals(MAX_FILE_NAME_BYTES, utf8Bytes(truncated))
        assertTrue(truncated.endsWith(".pdf"))
    }

    @Test
    fun longPersianNameTruncatesByBytesNotChars() {
        // 180 Persian chars would be ~360 UTF-8 bytes: past the 255-byte
        // filename limit, which previously made saving fail outright.
        val name = "گ".repeat(200) + ".pdf"
        val truncated = truncateFileNameToUtf8Bytes(name)
        assertTrue(utf8Bytes(truncated) <= MAX_FILE_NAME_BYTES)
        assertTrue(utf8Bytes(truncated) <= 255)
        assertTrue(truncated.endsWith(".pdf"))
        // The base must be whole Persian chars, not a split code point.
        assertTrue(truncated.removeSuffix(".pdf").all { it == 'گ' })
    }

    @Test
    fun truncationNeverSplitsSurrogatePairs() {
        val name = "😀".repeat(100) + ".png"
        val truncated = truncateFileNameToUtf8Bytes(name)
        assertTrue(utf8Bytes(truncated) <= MAX_FILE_NAME_BYTES)
        assertTrue(truncated.endsWith(".png"))
        // Round-tripping through UTF-8 must be lossless (no lone surrogates).
        assertEquals(truncated, String(truncated.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
    }

    @Test
    fun longNameWithoutExtensionTruncatesWithinBudget() {
        val truncated = truncateFileNameToUtf8Bytes("ف".repeat(500))
        assertTrue(utf8Bytes(truncated) <= MAX_FILE_NAME_BYTES)
        assertTrue(truncated.isNotBlank())
    }

    @Test
    fun overlongExtensionIsNotPreserved() {
        val name = "a".repeat(200) + "." + "b".repeat(100)
        val truncated = truncateFileNameToUtf8Bytes(name)
        assertTrue(utf8Bytes(truncated) <= MAX_FILE_NAME_BYTES)
    }

    @Test
    fun hiddenFileNameKeepsLeadingDot() {
        val truncated = truncateFileNameToUtf8Bytes("." + "a".repeat(300))
        assertTrue(utf8Bytes(truncated) <= MAX_FILE_NAME_BYTES)
        assertTrue(truncated.startsWith("."))
    }

    @Test
    fun transferFitsOnlyWithSafetyMargin() {
        val gib = 1024L * 1024 * 1024
        assertTrue(transferFitsInAvailableSpace(100L * 1024 * 1024, gib))
        // Exactly filling the volume is rejected: the margin must remain.
        assertFalse(transferFitsInAvailableSpace(gib, gib))
        assertFalse(transferFitsInAvailableSpace(2 * gib, gib))
        assertTrue(transferFitsInAvailableSpace(0L, gib))
    }

    @Test
    fun smallFilesStillFitOnNearlyFullVolume() {
        val twentyMiB = 20L * 1024 * 1024
        assertTrue(transferFitsInAvailableSpace(1024L, twentyMiB))
        assertFalse(transferFitsInAvailableSpace(twentyMiB, twentyMiB))
    }

    @Test
    fun negativeSizesNeverFit() {
        assertFalse(transferFitsInAvailableSpace(-1L, 1024L))
        assertFalse(transferFitsInAvailableSpace(1024L, -1L))
    }
}
