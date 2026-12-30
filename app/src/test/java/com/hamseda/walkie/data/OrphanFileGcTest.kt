package com.hamseda.walkie.data

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Orphan GC must reclaim plaintext files the DB no longer references
 * without ever deleting a referenced, young, or out-of-scope file.
 */
class OrphanFileGcTest {

    private lateinit var dir: File
    private val now = 1_700_000_000_000L
    private val dayMs = 24L * 60 * 60 * 1000

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("orphan-gc").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun file(name: String, ageMs: Long): File {
        val f = File(dir, name)
        f.writeBytes(byteArrayOf(1, 2, 3))
        check(f.setLastModified(now - ageMs))
        return f
    }

    private fun collect(referenced: Set<String> = emptySet()): Int =
        OrphanFileGc.collect(
            directories = listOf(dir),
            referencedPaths = referenced,
            extensions = setOf("bin"),
            nowMs = now,
            minAgeMs = dayMs,
        )

    @Test
    fun `old unreferenced file is deleted`() {
        val orphan = file("a.bin", ageMs = 2 * dayMs)
        assertEquals(1, collect())
        assertFalse(orphan.exists())
    }

    @Test
    fun `referenced file is kept however old`() {
        val live = file("live.bin", ageMs = 30 * dayMs)
        assertEquals(0, collect(referenced = setOf(live.absolutePath)))
        assertTrue(live.exists())
    }

    @Test
    fun `young file is kept - it may be staged or awaiting insert`() {
        val staged = file("staged.bin", ageMs = 60_000)
        assertEquals(0, collect())
        assertTrue(staged.exists())
    }

    @Test
    fun `future mtime is kept - clock skew`() {
        val skewed = file("skewed.bin", ageMs = -dayMs)
        assertEquals(0, collect())
        assertTrue(skewed.exists())
    }

    @Test
    fun `other extensions and subdirectories are untouched`() {
        val keep = file("keep.jpg", ageMs = 30 * dayMs)
        val sub = File(dir, "sub").apply { mkdirs() }
        val nested = File(sub, "nested.bin").apply {
            writeBytes(byteArrayOf(1))
            check(setLastModified(now - 30 * dayMs))
        }
        assertEquals(0, collect())
        assertTrue(keep.exists())
        assertTrue(nested.exists())
    }

    @Test
    fun `missing directory is a no-op`() {
        assertEquals(
            0,
            OrphanFileGc.collect(
                directories = listOf(File(dir, "nope")),
                referencedPaths = emptySet(),
                extensions = setOf("bin"),
                nowMs = now,
                minAgeMs = dayMs,
            ),
        )
    }
}
