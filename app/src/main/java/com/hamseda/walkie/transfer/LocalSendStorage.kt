package com.hamseda.walkie.transfer

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.hamseda.walkie.data.SettingsRepository
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

internal data class LocalSendFileMetadata(
    val id: String,
    val fileName: String,
    val size: Long,
    val fileType: String,
    val sha256: String?,
)

internal class PendingDownload internal constructor(
    val output: OutputStream,
    private val commitBlock: () -> Uri,
    private val abortBlock: () -> Unit,
) {
    private var finished = false

    fun commit(): Uri {
        check(!finished) { "download destination is already closed" }
        val uri = commitBlock()
        finished = true
        return uri
    }

    fun abort() {
        if (finished) return
        finished = true
        runCatching { abortBlock() }
    }
}

/**
 * Publishes received bytes unencrypted, preserving their exact content.
 * Android 10+ uses a pending MediaStore.Downloads row so other apps cannot
 * see an incomplete file. Older Android versions use a hidden .part file
 * and publish it only after checksum verification.
 */
internal class LocalSendStorage(
    private val context: Context,
    private val settings: SettingsRepository,
) {
    suspend fun createPending(metadata: LocalSendFileMetadata): PendingDownload =
        withContext(Dispatchers.IO) {
            val safeName = safeFileName(metadata.fileName)
            val customTree = settings.downloadTreeUriFlow.first()
                ?.takeIf { it.isNotBlank() }
                ?.let(Uri::parse)

            when {
                customTree != null -> createCustomFolderPending(customTree, metadata, safeName)
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                    createMediaStorePending(metadata, safeName)
                else -> createLegacyDownloadsPending(metadata, safeName)
            }
        }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun createMediaStorePending(
        metadata: LocalSendFileMetadata,
        fileName: String,
    ): PendingDownload {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, safeMimeType(metadata.fileType))
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            values,
        ) ?: throw IOException("Android could not create a Downloads entry")
        val output = try {
            context.contentResolver.openOutputStream(uri, "w")
                ?: throw IOException("Android could not open the Downloads entry")
        } catch (error: Exception) {
            context.contentResolver.delete(uri, null, null)
            throw error
        }
        return PendingDownload(
            output = output,
            commitBlock = {
                output.flush()
                output.close()
                val published = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                if (context.contentResolver.update(uri, published, null, null) != 1) {
                    throw IOException("Android could not publish the completed Downloads file")
                }
                uri
            },
            abortBlock = {
                runCatching { output.close() }
                context.contentResolver.delete(uri, null, null)
            },
        )
    }

    private fun createLegacyDownloadsPending(
        metadata: LocalSendFileMetadata,
        fileName: String,
    ): PendingDownload {
        if (ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            throw IOException("Storage permission is required to save files in Downloads on Android 8 and 9")
        }
        @Suppress("DEPRECATION")
        val downloads = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS,
        )
        if (!downloads.exists() && !downloads.mkdirs()) {
            throw IOException("Downloads folder is not available")
        }
        val temporary = File(downloads, ".hamseda-${UUID.randomUUID()}.part")
        val output = FileOutputStream(temporary, false)
        return PendingDownload(
            output = output,
            commitBlock = {
                output.flush()
                output.close()
                // Atomically move the verified temporary file into Downloads.
                // Files.move without REPLACE_EXISTING prevents name collisions
                // from overwriting an existing file or exposing a partial file.
                val target = publishUniqueFile(temporary, downloads, fileName)
                val values = ContentValues().apply {
                    @Suppress("DEPRECATION")
                    put(MediaStore.MediaColumns.DATA, target.absolutePath)
                    put(MediaStore.MediaColumns.DISPLAY_NAME, target.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, safeMimeType(metadata.fileType))
                    put(MediaStore.MediaColumns.SIZE, metadata.size)
                }
                val uri = context.contentResolver.insert(
                    MediaStore.Files.getContentUri("external"),
                    values,
                ) ?: run {
                    target.delete()
                    throw IOException("Android could not index the completed Downloads file")
                }
                uri
            },
            abortBlock = {
                runCatching { output.close() }
                temporary.delete()
            },
        )
    }

    /**
     * SAF providers do not offer a portable pending-file flag. Stage the raw
     * bytes in app cache, verify them first, then create the final document.
     * The staging bytes are not encrypted and are removed after publication.
     */
    private fun createCustomFolderPending(
        treeUri: Uri,
        metadata: LocalSendFileMetadata,
        fileName: String,
    ): PendingDownload {
        val persisted = context.contentResolver.persistedUriPermissions.any {
            it.uri == treeUri && it.isWritePermission
        }
        if (!persisted) {
            throw IOException("The selected download folder permission is no longer available")
        }
        val stagingDir = File(context.cacheDir, "localsend-staging")
        if (!stagingDir.exists() && !stagingDir.mkdirs()) {
            throw IOException("Could not create temporary transfer storage")
        }
        val stagingFile = File(stagingDir, "${metadata.id}.part")
        val output = FileOutputStream(stagingFile, false)
        return PendingDownload(
            output = output,
            commitBlock = {
                output.flush()
                output.close()
                val documentId = DocumentsContract.getTreeDocumentId(treeUri)
                val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
                val target = DocumentsContract.createDocument(
                    context.contentResolver,
                    parent,
                    safeMimeType(metadata.fileType),
                    fileName,
                ) ?: throw IOException("The selected folder could not create a file")
                try {
                    val destination = context.contentResolver.openOutputStream(target, "w")
                        ?: throw IOException("The selected folder could not open the new file")
                    destination.use { out -> stagingFile.inputStream().use { it.copyTo(out, 64 * 1024) } }
                } catch (error: Exception) {
                    DocumentsContract.deleteDocument(context.contentResolver, target)
                    throw error
                } finally {
                    stagingFile.delete()
                }
                target
            },
            abortBlock = {
                runCatching { output.close() }
                stagingFile.delete()
            },
        )
    }

    private fun publishUniqueFile(temporary: File, directory: File, requestedName: String): File {
        val extension = requestedName.substringAfterLast('.', "")
            .takeIf { it.isNotEmpty() && it.length <= 16 }
        val base = if (extension == null) requestedName else requestedName.dropLast(extension.length + 1)
        var suffix = 0
        while (true) {
            val candidateName = when {
                suffix == 0 -> requestedName
                extension == null -> "$base ($suffix)"
                else -> "$base ($suffix).$extension"
            }
            val candidate = File(directory, candidateName)
            try {
                // Source and destination are in the same Downloads directory,
                // so the filesystem can publish by rename without copying bytes.
                Files.move(temporary.toPath(), candidate.toPath())
                return candidate
            } catch (_: FileAlreadyExistsException) {
                suffix++
            } catch (error: IOException) {
                throw IOException("Could not publish the completed Downloads file", error)
            }
        }
    }

    private fun safeFileName(value: String): String {
        val cleaned = value
            .replace(Regex("[\\\\/\\u0000-\\u001F]"), "_")
            .trim()
            .take(180)
        return cleaned.ifBlank { "received-file" }
    }

    private fun safeMimeType(value: String): String =
        value.takeIf {
            it.length in 3..128 && it.contains('/') &&
                it.none { ch -> ch.isWhitespace() || ch == '\r' || ch == '\n' }
        } ?: "application/octet-stream"
}
