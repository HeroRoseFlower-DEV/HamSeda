package com.hamseda.walkie.data

import java.io.File

/**
 * Garbage collection for app-owned plaintext files (attachment .bin,
 * peer profile .jpg, staging .part/.tmp) that are no longer referenced
 * by the database.
 *
 * Orphans arise whenever the process dies between the file write and
 * the DB write that references it (or between the DB delete and the
 * file delete): a committed incoming attachment whose insert never ran,
 * a staged outgoing file whose queueing crashed, a peer photo whose
 * PROFILE hash changed before linking, a deleted message whose file
 * unlink never happened. Without GC these plaintext files accumulate
 * forever.
 *
 * Safety rules, all mandatory:
 * - Only direct children of the given app-owned directories are
 *   considered (never recursive, never following into subdirectories).
 * - Only the given extensions are eligible.
 * - A file whose canonical path is in [referencedPaths] is never
 *   deleted. Callers must obtain that set from a SUCCESSFUL database
 *   query; if the query fails, GC must not run at all (an empty set
 *   from a failed query would delete live files).
 * - A file younger than [minAgeMs] is never deleted: it may be staged
 *   or committed-but-not-yet-inserted by an in-flight transfer (those
 *   windows are seconds; the default age is a day). Files with a
 *   future mtime (clock skew) are also kept.
 */
object OrphanFileGc {

    /**
     * Deletes eligible orphans; returns how many files were deleted.
     * Best-effort per file: one undeletable file does not stop the rest.
     */
    fun collect(
        directories: List<File>,
        referencedPaths: Set<String>,
        extensions: Set<String>,
        nowMs: Long,
        minAgeMs: Long,
    ): Int {
        val referenced = referencedPaths.mapNotNullTo(HashSet()) { path ->
            runCatching { File(path).canonicalPath }.getOrNull()
        }
        var deleted = 0
        for (directory in directories) {
            val children = runCatching { directory.listFiles() }.getOrNull() ?: continue
            for (file in children) {
                if (!isOrphan(file, referenced, extensions, nowMs, minAgeMs)) continue
                if (runCatching { file.delete() }.getOrDefault(false)) deleted++
            }
        }
        return deleted
    }

    /** Pure eligibility check, unit-tested. [referencedCanonicalPaths] must be canonical. */
    fun isOrphan(
        file: File,
        referencedCanonicalPaths: Set<String>,
        extensions: Set<String>,
        nowMs: Long,
        minAgeMs: Long,
    ): Boolean {
        if (!file.isFile) return false
        if (file.extension !in extensions) return false
        val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return false
        if (canonical in referencedCanonicalPaths) return false
        val ageMs = nowMs - file.lastModified()
        // ageMs < 0 means a future mtime (clock skew): keep the file.
        return ageMs >= minAgeMs
    }
}
