package com.hamseda.walkie.data

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Publish guards: attachment bytes are fsynced before the rename that
 * publishes them, and profile-photo hash checks never load an
 * oversize file whole.
 */
class StorePublishGuardTest {

    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("store-publish-guard").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun fsyncBeforePublishPreservesBytes() {
        val temp = File(dir, "staged.tmp")
        val bytes = ByteArray(64 * 1024) { (it % 251).toByte() }
        temp.writeBytes(bytes)
        fsyncFileBeforePublish(temp)
        assertArrayEquals(bytes, temp.readBytes())
        val target = File(dir, "staged.bin")
        assertTrue(temp.renameTo(target))
        assertArrayEquals(bytes, target.readBytes())
    }

    @Test
    fun cappedReadReturnsBytesAtAndUnderCap() {
        val file = File(dir, "photo.jpg")
        file.writeBytes(ByteArray(100) { 7 })
        assertEquals(100, readBytesCapped(file, 100)?.size)
        assertEquals(100, readBytesCapped(file, 101)?.size)
        val empty = File(dir, "empty.jpg").apply { writeBytes(ByteArray(0)) }
        assertEquals(0, readBytesCapped(empty, 100)?.size)
    }

    @Test
    fun cappedReadRefusesOversizeFile() {
        val file = File(dir, "huge.jpg")
        file.writeBytes(ByteArray(101) { 7 })
        assertNull(readBytesCapped(file, 100))
        assertNull(readBytesCapped(file, 0))
    }
}
