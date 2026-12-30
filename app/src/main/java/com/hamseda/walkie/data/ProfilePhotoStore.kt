package com.hamseda.walkie.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import com.hamseda.walkie.proto.Protocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import android.system.Os
import java.security.MessageDigest

/**
 * App-private profile photo storage. Photos never leave the device except
 * over the E2E-encrypted control channel (PROFILE_PHOTO frames) — they are
 * never uploaded anywhere, never in shared storage.
 *
 * - Own photo: `filesDir/profile/own.jpg`, downscaled to ~256px on import.
 * - Peer photos: `filesDir/profile/peers/<fingerprint>.jpg`, written only
 *   after the reassembled bytes verify against the SHA-256 advertised in
 *   the peer's PROFILE frame.
 */
class ProfilePhotoStore(private val appContext: Context) {

    private fun profileDir(): File = File(appContext.filesDir, "profile").apply { mkdirs() }
    private fun peersDir(): File = File(profileDir(), "peers").apply { mkdirs() }

    fun ownPhotoFile(): File? =
        File(profileDir(), "own.jpg").takeIf { it.exists() && it.length() > 0 }

    /**
     * The one path derivation for a peer's photo, used by save / read /
     * delete alike. Real identity fingerprints are 64 hex chars and pass
     * through unchanged. For FALLBACK ids (transport names, "peer") the
     * sanitized form drops characters, so two distinct ids could sanitize
     * to the same prefix and share (or delete) each other's file — those
     * get a hash suffix of the FULL id, which cannot collide.
     */
    private fun peerPhotoFileName(fingerprint: String): String? {
        val safe = fingerprint.filter { it.isLetterOrDigit() }.take(64)
        if (safe.isEmpty()) return null
        if (safe == fingerprint) return "$safe.jpg"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(fingerprint.toByteArray(Charsets.UTF_8))
        val suffix = digest.joinToString("") { "%02x".format(it) }.take(16)
        return "$safe-$suffix.jpg"
    }

    private fun peerPhotoTarget(fingerprint: String): File? =
        peerPhotoFileName(fingerprint)?.let { File(peersDir(), it) }

    /**
     * Writes beside the destination and atomically renames over it. Readers
     * therefore observe either the previous complete JPEG or the new one,
     * never a truncated intermediate file.
     */
    private fun writeAtomically(target: File, bytes: ByteArray) {
        val temp = File(target.parentFile, "${target.name}.tmp")
        try {
            FileOutputStream(temp, false).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            Os.rename(temp.absolutePath, target.absolutePath)
        } catch (error: Exception) {
            temp.delete()
            throw error
        }
    }

    fun peerPhotoFile(fingerprint: String): File? =
        peerPhotoTarget(fingerprint)?.takeIf { it.exists() && it.length() > 0 }

    /**
     * Imports the user's photo from the system picker: downscales so the
     * long edge is at most [MAX_EDGE_PX], writes JPEG to app-private files.
     * Returns the file, or null on failure.
     */
    suspend fun importOwnPhoto(uri: Uri): File? = withContext(Dispatchers.IO) {
        try {
            val bytes = downscale(uri, MAX_EDGE_PX) ?: return@withContext null
            try {
                val out = File(profileDir(), "own.jpg")
                // Under the shared lock (round-7 L7): a session-up read of
                // own.jpg (sendProfile) must never observe a half-written
                // file — the advertised hash is computed over the read
                // bytes, so torn bytes would verify and stick.
                synchronized(FILE_LOCK) {
                    writeAtomically(out, bytes)
                }
                out
            } finally {
                bytes.fill(0)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w(TAG, "importOwnPhoto failed", e)
            null
        }
    }

    suspend fun removeOwnPhoto(): Boolean = withContext(Dispatchers.IO) {
        synchronized(FILE_LOCK) {
            val file = File(profileDir(), "own.jpg")
            try {
                !file.exists() || file.delete()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "removeOwnPhoto failed", error)
                false
            }
        }
    }

    /**
     * Reads the own photo's bytes under [FILE_LOCK], so the read can
     * never interleave with an import's write or a remove's delete
     * (round-7 L7). Returns null when no photo is set.
     */
    fun readOwnPhotoBytes(): ByteArray? = synchronized(FILE_LOCK) {
        try {
            // Bounded read: a corrupted/replaced own.jpg must not be
            // loaded (and then hashed/sent) without a size check.
            ownPhotoFile()
                ?.takeIf { it.length() <= Protocol.PROFILE_PHOTO_MAX_BYTES }
                ?.readBytes()
        } catch (e: Exception) {
            Log.w(TAG, "readOwnPhotoBytes failed", e)
            null
        }
    }

    /**
     * Saves a peer's photo after verifying [bytes] against the SHA-256
     * [expectedHash] from their PROFILE frame. Returns the file or null.
     */
    suspend fun savePeerPhoto(fingerprint: String, bytes: ByteArray, expectedHash: ByteArray): File? =
        withContext(Dispatchers.IO) {
            // Serialized with deleteIfHashMatches/removePeerPhoto on the
            // shared static lock: several store instances exist, and a
            // delete racing this write must not interleave with it.
            synchronized(FILE_LOCK) {
                try {
                    // Defense in depth: callers cap reassembly, but the
                    // store must never persist an oversize photo.
                    if (bytes.size > Protocol.PROFILE_PHOTO_MAX_BYTES) {
                        Log.w(TAG, "peer photo over size cap; discarding")
                        return@withContext null
                    }
                    val out = peerPhotoTarget(fingerprint) ?: return@withContext null
                    val actual = MessageDigest.getInstance("SHA-256").digest(bytes)
                    val matches = MessageDigest.isEqual(actual, expectedHash)
                    actual.fill(0)
                    if (!matches) {
                        Log.w(TAG, "peer photo hash mismatch; discarding")
                        return@withContext null
                    }
                    writeAtomically(out, bytes)
                    out
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    Log.w(TAG, "savePeerPhoto failed", e)
                    null
                }
            }
        }

    suspend fun removePeerPhoto(fingerprint: String): Unit = withContext(Dispatchers.IO) {
        synchronized(FILE_LOCK) {
            runCatching { peerPhotoFile(fingerprint)?.delete() }
        }
    }

    /**
     * Deletes [file] only if it still holds [expectedHash] bytes. Peer photo
     * transfers share one path per peer (`<fingerprint>.jpg`), so a stale
     * transfer must never blindly delete: a newer transfer may have
     * overwritten the path since our save. Returns true if deleted.
     *
     * The hash check and the delete run under the same static lock as
     * [savePeerPhoto]'s write, so a fresh save cannot complete between
     * the check and the delete and have its bytes deleted underneath a
     * live DB link (check-then-delete TOCTOU).
     */
    suspend fun deleteIfHashMatches(file: File, expectedHash: ByteArray): Boolean =
        withContext(Dispatchers.IO) {
            synchronized(FILE_LOCK) {
                try {
                    if (!file.isFile) return@withContext false
                    // Bounded read: a corrupted/replaced photo file must
                    // not be loaded whole just to hash-compare it. An
                    // oversize file cannot match a valid photo hash, so
                    // it is left in place (never blindly deleted).
                    val fileBytes = readBytesCapped(file, Protocol.PROFILE_PHOTO_MAX_BYTES)
                        ?: return@withContext false
                    val actual = try {
                        MessageDigest.getInstance("SHA-256").digest(fileBytes)
                    } finally {
                        fileBytes.fill(0)
                    }
                    val matches = MessageDigest.isEqual(actual, expectedHash)
                    actual.fill(0)
                    if (!matches) return@withContext false
                    file.delete()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    Log.w(TAG, "deleteIfHashMatches failed", e)
                    false
                }
            }
        }

    /**
     * Deletes peer photos no peer row references anymore (hash changed
     * before the replacement transfer linked, crash between save and
     * DB link, …) and stale atomic-write temp files. The own photo is
     * never collected — it is not DB-referenced. [referencedPaths]
     * must come from a successful DAO query; see OrphanFileGc.
     * Returns files deleted.
     */
    fun collectOrphans(
        referencedPaths: Set<String>,
        nowMs: Long = System.currentTimeMillis(),
    ): Int = synchronized(FILE_LOCK) {
        OrphanFileGc.collect(
            directories = listOf(peersDir()),
            referencedPaths = referencedPaths,
            extensions = setOf("jpg"),
            nowMs = nowMs,
            minAgeMs = ORPHAN_MIN_AGE_MS,
        ) + OrphanFileGc.collect(
            directories = listOf(profileDir(), peersDir()),
            referencedPaths = referencedPaths,
            extensions = setOf("tmp"),
            nowMs = nowMs,
            minAgeMs = STAGING_MAX_AGE_MS,
        )
    }

    /** SHA-256 of raw bytes; used to advertise the own photo in PROFILE. */
    fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    /**
     * Decodes [uri] with downsampling so the long edge is <= [maxEdge] px,
     * then re-encodes as JPEG. Pure I/O; caller chooses dispatcher.
     */
    private fun downscale(uri: Uri, maxEdge: Int): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        appContext.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while (w / sample > maxEdge || h / sample > maxEdge) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp: Bitmap = appContext.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, opts)
        } ?: return null
        // Final exact scale so the long edge is maxEdge (cheap for 256px).
        val longEdge = maxOf(bmp.width, bmp.height)
        val scaled = if (longEdge > maxEdge) {
            val s = maxEdge.toFloat() / longEdge
            Bitmap.createScaledBitmap(
                bmp,
                (bmp.width * s).toInt().coerceAtLeast(1),
                (bmp.height * s).toInt().coerceAtLeast(1),
                true,
            ).also { if (it != bmp) bmp.recycle() }
        } else bmp
        try {
            val out = ByteArrayOutputStream()
            var quality = JPEG_QUALITY
            while (true) {
                out.reset()
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                    Log.w(TAG, "Bitmap compression failed")
                    return null
                }
                if (out.size() <= Protocol.PROFILE_PHOTO_MAX_BYTES || quality <= MIN_JPEG_QUALITY) {
                    break
                }
                quality = (quality - 15).coerceAtLeast(MIN_JPEG_QUALITY)
            }
            return out.toByteArray().takeIf { it.size <= Protocol.PROFILE_PHOTO_MAX_BYTES }
        } finally {
            // Recycle both the original and the scaled bitmap (they may be
            // the same instance) even when compression throws.
            if (!scaled.isRecycled) scaled.recycle()
        }
    }

    companion object {
        private const val TAG = "ProfilePhotoStore"
        private const val MAX_EDGE_PX = 256
        private const val JPEG_QUALITY = 85
        private const val MIN_JPEG_QUALITY = 35

        /** Grace period before an unreferenced peer photo is collected. */
        private const val ORPHAN_MIN_AGE_MS = 24L * 60 * 60 * 1000

        /** Atomic-write temp files older than this are abandoned. */
        private const val STAGING_MAX_AGE_MS = 60L * 60 * 1000

        /**
         * Serializes photo file mutations across ALL store instances
         * (engine + view models each build their own): a delete must never
         * interleave with another instance's save on the shared paths.
         * Covers the peer-photo paths and, since round-7 L7, own.jpg
         * (import write / remove delete / session-up read).
         */
        private val FILE_LOCK = Any()
    }
}

/**
 * Reads [file] fully only if it is at most [maxBytes] long; returns
 * null without loading the whole file when it exceeds the cap. The
 * length pre-check is backed by a bounded stream read so a file that
 * grows between check and read still cannot exceed the cap in memory.
 */
internal fun readBytesCapped(file: File, maxBytes: Int): ByteArray? {
    if (maxBytes < 0 || file.length() > maxBytes) return null
    val out = ByteArrayOutputStream()
    file.inputStream().use { input ->
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (out.size() + read > maxBytes) return null
            out.write(buffer, 0, read)
        }
    }
    return out.toByteArray()
}
