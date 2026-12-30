package com.hamseda.walkie.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.hamseda.walkie.proto.Protocol
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Metadata for a file copied into HamSeda's private app storage. */
data class StoredAttachment(
    val file: File,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val sha256Hex: String,
)

/**
 * Private, bounded attachment staging and storage.
 *
 * SAF URIs are copied immediately; no persistable external URI or shared-storage
 * permission is retained. Incoming bytes remain in a .part file until their
 * exact size and SHA-256 have been verified. Files are private to the app and
 * excluded from Android backup; transfer encryption is provided by SessionCrypto.
 */
class AttachmentStore(private val context: Context) {
    init {
        // A process death may bypass the in-session cleanup callback. Remove
        // only abandoned staging files at startup; completed outgoing/incoming
        // .bin files remain referenced by message rows until local deletion.
        // Age-guarded: a second store instance created while a transfer is
        // live must not delete that transfer's staging file underneath it.
        // Anything younger is collected later by collectOrphans().
        val cutoff = System.currentTimeMillis() - STAGING_MAX_AGE_MS
        runCatching {
            File(context.filesDir, ROOT_NAME).resolve("incoming")
                .listFiles()
                ?.filter { it.isFile && it.extension == "part" && it.lastModified() < cutoff }
                ?.forEach { it.delete() }
            File(context.filesDir, ROOT_NAME).resolve("outgoing")
                .listFiles()
                ?.filter { it.isFile && it.extension == "tmp" && it.lastModified() < cutoff }
                ?.forEach { it.delete() }
        }
    }

    /**
     * Deletes attachment files no message row references anymore
     * (crash between file commit and DB insert, or between DB delete
     * and file unlink). [referencedPaths] must come from a successful
     * DAO query — see OrphanFileGc for the safety rules. Completed
     * .bin files get a long grace period; staging .part/.tmp a shorter
     * one (transfers time out in minutes). Returns files deleted.
     */
    fun collectOrphans(
        referencedPaths: Set<String>,
        nowMs: Long = System.currentTimeMillis(),
    ): Int {
        val dirs = listOf(
            File(root, "incoming"),
            File(root, "outgoing"),
        )
        return OrphanFileGc.collect(
            directories = dirs,
            referencedPaths = referencedPaths,
            extensions = setOf("bin"),
            nowMs = nowMs,
            minAgeMs = ORPHAN_MIN_AGE_MS,
        ) + OrphanFileGc.collect(
            directories = dirs,
            referencedPaths = referencedPaths,
            extensions = setOf("part", "tmp"),
            nowMs = nowMs,
            minAgeMs = STAGING_MAX_AGE_MS,
        )
    }

    private val root get() = File(context.filesDir, ROOT_NAME)
    private fun outgoingDir() = File(root, "outgoing").apply { mkdirs() }
    private fun incomingDir() = File(root, "incoming").apply { mkdirs() }

    suspend fun importFromUri(uri: Uri, id: java.util.UUID): StoredAttachment =
        withContext(Dispatchers.IO) {
            val resolver = context.contentResolver
            var suppliedName: String? = null
            var reportedSize: Long? = null
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0) suppliedName = cursor.getString(nameIndex)
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                        reportedSize = cursor.getLong(sizeIndex)
                    }
                }
            }
            // Some DocumentsProviders use -1 (rather than null) for unknown size.
            // Treat it as unknown and enforce the real byte count while copying.
            require(reportedSize == null || reportedSize < 0L || reportedSize in 1..Protocol.ATTACHMENT_MAX_BYTES) {
                "File must be between 1 byte and 8 MiB"
            }

            val name = sanitizeDisplayName(suppliedName ?: uri.lastPathSegment ?: "attachment")
            val mime = sanitizeMimeType(resolver.getType(uri))
            val directory = outgoingDir()
            val temp = File(directory, "$id.tmp")
            val target = File(directory, "$id.bin")
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            try {
                val input = resolver.openInputStream(uri)
                    ?: throw IOException("The selected document could not be opened")
                input.use { source ->
                    FileOutputStream(temp, false).buffered().use { output ->
                        val buffer = ByteArray(COPY_BUFFER_BYTES)
                        try {
                            while (true) {
                                val count = source.read(buffer)
                                if (count < 0) break
                                if (count == 0) continue
                                total += count
                                require(total <= Protocol.ATTACHMENT_MAX_BYTES) {
                                    "File exceeds the 8 MiB transfer limit"
                                }
                                digest.update(buffer, 0, count)
                                output.write(buffer, 0, count)
                            }
                        } finally {
                            buffer.fill(0)
                        }
                    }
                }
                require(total > 0L) { "Empty files cannot be sent" }
                // Flush file data to disk before the rename publishes it:
                // a crash just after rename must not expose a torn file.
                fsyncFileBeforePublish(temp)
                if (target.exists() && !target.delete()) throw IOException("Cannot replace staged file")
                if (!temp.renameTo(target)) throw IOException("Cannot finalize staged file")
                val hash = digest.digest()
                val hashHex = try {
                    hash.toHex()
                } finally {
                    hash.fill(0)
                }
                StoredAttachment(target, name, mime, total, hashHex)
            } catch (error: Throwable) {
                temp.delete()
                target.delete()
                throw error
            }
        }

    /** Creates a fresh, app-private incoming part file for one UUID transfer. */
    fun createIncomingTemp(id: java.util.UUID): File {
        val file = File(incomingDir(), "$id.part")
        if (file.exists() && !file.delete()) throw IOException("Cannot reset partial attachment")
        if (!file.createNewFile()) throw IOException("Cannot create partial attachment")
        return file
    }

    /**
     * Publishes an incoming file only after validating the exact length and
     * digest advertised in ATTACHMENT_START. Returns null on any mismatch.
     */
    suspend fun commitReceived(
        id: java.util.UUID,
        tempFile: File,
        expectedSize: Long,
        expectedSha256: ByteArray,
    ): File? = withContext(Dispatchers.IO) {
        val parent = incomingDir().canonicalFile
        if (tempFile.canonicalFile.parentFile != parent ||
            !tempFile.isFile ||
            expectedSize !in 1..Protocol.ATTACHMENT_MAX_BYTES ||
            tempFile.length() != expectedSize ||
            expectedSha256.size != SHA256_BYTES
        ) {
            tempFile.delete()
            return@withContext null
        }
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(tempFile).use { input ->
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            try {
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > 0) digest.update(buffer, 0, count)
                }
            } finally {
                buffer.fill(0)
            }
        }
        val actualHash = digest.digest()
        val matches = MessageDigest.isEqual(actualHash, expectedSha256)
        actualHash.fill(0)
        if (!matches) {
            tempFile.delete()
            return@withContext null
        }
        val target = File(parent, "$id.bin")
        // Same publish rule as import: fsync before rename so a crash
        // cannot publish a verified name over unflushed bytes.
        try {
            fsyncFileBeforePublish(tempFile)
        } catch (error: IOException) {
            tempFile.delete()
            return@withContext null
        }
        if (target.exists() && !target.delete()) {
            tempFile.delete()
            return@withContext null
        }
        if (!tempFile.renameTo(target)) {
            tempFile.delete()
            return@withContext null
        }
        target
    }

    /** Resolves only files under this app's attachment directory. */
    fun existingLocalFile(path: String?): File? {
        if (path.isNullOrBlank()) return null
        return runCatching {
            val base = root.canonicalFile
            val candidate = File(path).canonicalFile
            candidate.takeIf {
                it.isFile && it.path.startsWith(base.path + File.separator)
            }
        }.getOrNull()
    }

    fun deleteLocalFile(path: String?) {
        existingLocalFile(path)?.delete()
    }

    fun discardPartial(file: File) {
        runCatching {
            if (file.canonicalFile.parentFile == incomingDir().canonicalFile) file.delete()
        }
    }

    companion object {
        private const val ROOT_NAME = "attachments"

        /** Staging files older than this are abandoned (transfer timeout is 10 min). */
        private const val STAGING_MAX_AGE_MS = 60L * 60 * 1000

        /** Grace period before an unreferenced completed file is collected. */
        private const val ORPHAN_MIN_AGE_MS = 24L * 60 * 60 * 1000
        private const val COPY_BUFFER_BYTES = 16 * 1024
        private const val SHA256_BYTES = 32

        private fun validMimeType(value: String): Boolean {
            val parts = value.split('/')
            if (parts.size != 2) return false
            return parts.all { part ->
                part.isNotEmpty() && part.all { ch ->
                    ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' ||
                        ch in "!#$&^_.+-"
                }
            }
        }

        private fun sanitizeMimeType(value: String?): String {
            val candidate = value?.trim().orEmpty()
            return if (
                candidate.length in 3..Protocol.ATTACHMENT_MAX_MIME_BYTES &&
                validMimeType(candidate)
            ) candidate else "application/octet-stream"
        }

        private fun sanitizeDisplayName(value: String): String {
            val out = StringBuilder()
            var byteCount = 0
            var index = 0
            while (index < value.length) {
                val codePoint = value.codePointAt(index)
                val piece = String(Character.toChars(codePoint))
                val bytes = piece.toByteArray(Charsets.UTF_8).size
                val forbidden = Character.isISOControl(codePoint) ||
                    codePoint == '/'.code || codePoint == '\\'.code
                if (!forbidden && byteCount + bytes <= Protocol.ATTACHMENT_MAX_NAME_BYTES) {
                    out.append(piece)
                    byteCount += bytes
                }
                index += Character.charCount(codePoint)
            }
            return out.toString().trim().ifBlank { "attachment" }
        }

        private fun ByteArray.toHex(): String =
            joinToString("") { "%02x".format(it) }
    }
}

/**
 * Fsyncs [file]'s data and metadata before it is renamed into its
 * published name. Opens in append mode so existing bytes are untouched;
 * fsync on any descriptor for the file flushes its dirty pages.
 */
internal fun fsyncFileBeforePublish(file: File) {
    FileOutputStream(file, true).use { it.fd.sync() }
}
