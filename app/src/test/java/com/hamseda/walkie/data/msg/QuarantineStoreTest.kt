package com.hamseda.walkie.data.msg

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Key-loss recovery quarantines, never deletes: the database files
 * and the plaintext directories they reference move together, so a
 * later manual/forensic recovery still has everything, and orphan GC
 * on the fresh store cannot delete the referenced files.
 */
class QuarantineStoreTest {

    private fun tempRoot(): File = Files.createTempDirectory("hamseda-quarantine").toFile()

    @Test
    fun `database files and referenced directories move together`() {
        val root = tempRoot()
        try {
            val filesDir = File(root, "files").apply { mkdirs() }
            val dbDir = File(root, "databases").apply { mkdirs() }
            val dbFile = File(dbDir, "hamseda_messages.db").apply { writeText("db") }
            File(dbDir, "hamseda_messages.db-wal").writeText("wal")
            File(dbDir, "hamseda_messages.db-shm").writeText("shm")
            // No -journal file: missing files are skipped, not an error.
            val attachment = File(filesDir, "attachments/incoming/a.bin").apply {
                parentFile.mkdirs()
                writeText("attachment-bytes")
            }
            val peerPhoto = File(filesDir, "profile/peers/peer.jpg").apply {
                parentFile.mkdirs()
                writeText("photo-bytes")
            }
            val ownPhoto = File(filesDir, "profile/own.jpg").apply { writeText("mine") }

            val quarantineDir = QuarantineStore.moveStoreFiles(dbFile, filesDir, nowMs = 42L)

            assertEquals(File(filesDir, "quarantine/hamseda-42"), quarantineDir)
            assertEquals("db", File(quarantineDir, "hamseda_messages.db").readText())
            assertEquals("wal", File(quarantineDir, "hamseda_messages.db-wal").readText())
            assertEquals("shm", File(quarantineDir, "hamseda_messages.db-shm").readText())
            assertEquals(
                "attachment-bytes",
                File(quarantineDir, "attachments/incoming/a.bin").readText(),
            )
            assertEquals(
                "photo-bytes",
                File(quarantineDir, "profile_peers/peer.jpg").readText(),
            )
            // Originals are gone (moved, not copied)...
            assertFalse(dbFile.exists())
            assertFalse(attachment.exists())
            assertFalse(peerPhoto.exists())
            // ...but the own profile photo, not referenced by the DB, stays.
            assertTrue(ownPhoto.exists())
            assertEquals("mine", ownPhoto.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `empty store quarantines to an empty directory`() {
        val root = tempRoot()
        try {
            val filesDir = File(root, "files").apply { mkdirs() }
            val dbFile = File(root, "databases/hamseda_messages.db")
            val quarantineDir = QuarantineStore.moveStoreFiles(dbFile, filesDir, nowMs = 7L)
            assertTrue(quarantineDir.isDirectory)
            assertEquals(0, quarantineDir.listFiles()?.size ?: 0)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `second quarantine does not clobber the first`() {
        val root = tempRoot()
        try {
            val filesDir = File(root, "files").apply { mkdirs() }
            val dbDir = File(root, "databases").apply { mkdirs() }
            val dbFile = File(dbDir, "hamseda_messages.db")

            dbFile.writeText("first")
            val first = QuarantineStore.moveStoreFiles(dbFile, filesDir, nowMs = 1L)
            dbFile.writeText("second")
            val second = QuarantineStore.moveStoreFiles(dbFile, filesDir, nowMs = 2L)

            assertEquals("first", File(first, "hamseda_messages.db").readText())
            assertEquals("second", File(second, "hamseda_messages.db").readText())
        } finally {
            root.deleteRecursively()
        }
    }
}
