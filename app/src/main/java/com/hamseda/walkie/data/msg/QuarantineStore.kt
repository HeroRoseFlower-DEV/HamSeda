package com.hamseda.walkie.data.msg

import java.io.File

/**
 * File-moving half of the content-key-loss recovery (see
 * MessageDatabase.quarantineEncryptedStore), split out as pure
 * java.io so it is unit-testable on the JVM without Android/Room
 * classloading.
 */
object QuarantineStore {

    /**
     * Moves the database files and the plaintext directories they
     * reference into `filesDir/quarantine/hamseda-<nowMs>/` and
     * returns that directory. Nothing is deleted; missing files are
     * skipped (a store that never wrote attachments has no such
     * directory). Plaintext files referenced by the quarantined
     * database move with it — leaving them behind would let orphan GC
     * delete them once the fresh store has no references. The own
     * profile photo is not referenced by the DB and stays.
     */
    fun moveStoreFiles(dbFile: File, filesDir: File, nowMs: Long): File {
        val quarantineDir = File(
            File(filesDir, "quarantine"),
            "hamseda-$nowMs",
        ).apply { mkdirs() }
        for (suffix in listOf("", "-wal", "-shm", "-journal")) {
            val source = File(dbFile.path + suffix)
            if (source.exists()) {
                check(source.renameTo(File(quarantineDir, source.name))) {
                    "could not quarantine ${source.name}"
                }
            }
        }
        for (relative in listOf("attachments", "profile/peers")) {
            val source = File(filesDir, relative)
            if (source.exists()) {
                val target = File(quarantineDir, relative.replace('/', '_'))
                check(source.renameTo(target)) { "could not quarantine $relative" }
            }
        }
        return quarantineDir
    }
}
