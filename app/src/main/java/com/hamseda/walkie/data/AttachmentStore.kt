package com.hamseda.walkie.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.hamseda.walkie.proto.Protocol
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Private, bounded storage for one-to-one chat attachments.
 *
 * The picker URI is copied immediately: the app never depends on a temporary
 * URI grant while a message is queued offline. Received files are assembled
 * into a private .part file, SHA-256 verified, then renamed before the message
 * is acknowledged.
 */
class AttachmentStore(context: Context) {
    private val appContext = context.applicationContext
    private val root = File(appContext.filesDir, "attachments")

    data class Imported(
        val file: File,
        val displayName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val sha256: ByteArray,
    )

    class TooLargeException : IOException("Attachment exceeds the 2 MiB limit")

    suspend fun importOutgoing(uri: Uri, messageId: String): Imported =
        withContext(Dispatchers.IO) {
            val id = UUID.fromString(messageId).toString()
            val outDir = File(root, "outgoing").apply { mkdirs() }
            val part = File(outDir, id + ".part")
            val target = File(outDir, id + ".bin")
            val name = sanitizeName(readDisplayName(uri) ?: "attachment")
            val mime = sanitizeMime(appContext.contentResolver.getType(uri))
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            try {
                val input = appContext.contentResolver.openInputStream(uri)
                    ?: throw IOException("Cannot open selected attachment")
                input.use { source ->
                    FileOutputStream(part).use { sink ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val count = source.read(buffer)
                            if (count < 0) break
                            if (count == 0) continue
                            size += count
                            if (size > Protocol.ATTACHMENT_MAX_BYTES) throw TooLargeException()
                            digest.update(buffer, 0, count)
                            sink.write(buffer, 0, count)
                        }
                        sink.fd.sync()
                    }
                }
                if (size <= 0L) throw IOException("Empty attachments are not supported")
                if (target.exists() && !target.delete()) throw IOException("Cannot replace outgoing attachment")
                if (!part.renameTo(target)) throw IOException("Cannot finalize outgoing attachment")
                Imported(target, name, mime, size, digest.digest())
            } catch (error: Exception) {
                part.delete()
                throw error
            }
        }

    /** Returns only an existing app-private outgoing file; arbitrary paths are rejected. */
    fun outgoingFile(path: String?): File? {
        if (path.isNullOrBlank()) return null
        return runCatching {
            val file = File(path).canonicalFile
            val base = File(root, "outgoing").canonicalFile.path + File.separator
            file.takeIf {
                it.path.startsWith(base) && it.isFile &&
                    it.length() in 1..Protocol.ATTACHMENT_MAX_BYTES.toLong()
            }
        }.getOrNull()
    }

    suspend fun createIncomingPart(peerId: String, messageId: String, sizeBytes: Long): File =
        withContext(Dispatchers.IO) {
            require(sizeBytes in 1..Protocol.ATTACHMENT_MAX_BYTES.toLong())
            val id = UUID.fromString(messageId).toString()
            val dir = peerDirectory(peerId).apply { mkdirs() }
            val part = File(dir, id + ".part")
            if (part.exists() && !part.delete()) throw IOException("Cannot reset partial attachment")
            RandomAccessFile(part, "rw").use { it.setLength(sizeBytes) }
            part
        }

    suspend fun writeIncomingChunk(part: File, index: Int, bytes: ByteArray) =
        withContext(Dispatchers.IO) {
            require(index >= 0)
            require(bytes.isNotEmpty() && bytes.size <= Protocol.ATTACHMENT_CHUNK_BYTES)
            require(isPrivateChild(part))
            RandomAccessFile(part, "rw").use { file ->
                val offset = index.toLong() * Protocol.ATTACHMENT_CHUNK_BYTES
                require(offset >= 0 && offset + bytes.size <= file.length())
                file.seek(offset)
                file.write(bytes)
            }
        }

    /**
     * Verifies exact file length and SHA-256, then promotes the temporary file
     * to its stable private path. Returns null on integrity failure.
     */
    suspend fun verifyAndPromote(
        part: File,
        peerId: String,
        messageId: String,
        expectedSize: Long,
        expectedSha256: ByteArray,
    ): File? = withContext(Dispatchers.IO) {
        if (!isPrivateChild(part) || !part.isFile || part.length() != expectedSize ||
            expectedSha256.size != Protocol.PROFILE_HASH_BYTES
        ) return@withContext null

        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(part).use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        if (!MessageDigest.isEqual(digest.digest(), expectedSha256)) {
            part.delete()
            return@withContext null
        }

        val dir = peerDirectory(peerId).apply { mkdirs() }
        val target = File(dir, UUID.fromString(messageId).toString() + ".bin")
        if (target.exists() && !target.delete()) return@withContext null
        if (!part.renameTo(target)) return@withContext null
        target
    }

    /** Remove abandoned transfer .part files left behind by a process kill or reboot. */
    suspend fun pruneStalePartials(
        maxAgeMs: Long = Protocol.ATTACHMENT_REASSEMBLY_TIMEOUT_MS,
    ) = withContext(Dispatchers.IO) {
        val cutoff = System.currentTimeMillis() - maxAgeMs
        if (!root.exists()) return@withContext
        root.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".part") && it.lastModified() < cutoff }
            .forEach { stale -> runCatching { stale.delete() } }
    }

    suspend fun deletePartial(part: File?) = withContext(Dispatchers.IO) {
        if (part != null && isPrivateChild(part)) part.delete()
    }

    fun isPrivateChild(file: File): Boolean = runCatching {
        val base = root.canonicalFile.path + File.separator
        file.canonicalFile.path.startsWith(base)
    }.getOrDefault(false)

    private fun peerDirectory(peerId: String): File {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(peerId.toByteArray(Charsets.UTF_8))
            .take(16)
            .joinToString("") { "%02x".format(it) }
        return File(File(root, "received"), hash)
    }

    private fun readDisplayName(uri: Uri): String? =
        appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) cursor.getString(index) else null
                } else null
            }

    private fun sanitizeName(raw: String): String {
        var safe = raw.substringAfterLast('/').substringAfterLast('\\')
            .filterNot { it.isISOControl() || it == '/' || it == '\\' || it == ':' }
            .trim()
            .ifEmpty { "attachment" }
            .take(96)
        while (safe.toByteArray(Charsets.UTF_8).size > Protocol.ATTACHMENT_NAME_MAX_BYTES) {
            safe = safe.dropLast(1)
        }
        return safe.ifEmpty { "attachment" }
    }

    private fun sanitizeMime(raw: String?): String {
        val value = raw?.trim()?.substringBefore(';').orEmpty()
        val valid = Regex("^[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]{0,62}/[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]{0,62}$")
        return if (value.length <= Protocol.ATTACHMENT_MIME_MAX_BYTES && valid.matches(value)) {
            value.lowercase()
        } else {
            "application/octet-stream"
        }
    }
}
