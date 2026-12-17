package com.hamseda.walkie.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Circular peer avatar. Shows the profile photo when [photoPath] points at
 * an existing file; otherwise a Telegram-style initial with a
 * deterministic background color derived from [name].
 */
@Composable
fun PeerAvatar(
    name: String,
    photoPath: String?,
    size: Dp = 52.dp,
    modifier: Modifier = Modifier,
    photoRevision: Long = 0L,
) {
    var bitmap by remember(photoPath, photoRevision) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(photoPath, photoRevision) {
        // Clear immediately so a previous peer's photo is never shown while
        // the next file is being resolved or decoded.
        bitmap = null
        bitmap = withContext(Dispatchers.IO) {
            val file = photoPath?.let(::File) ?: return@withContext null
            if (!file.isFile || !file.canRead() || file.length() == 0L) {
                return@withContext null
            }

            // Metadata in the key invalidates the cache when a profile photo
            // is replaced in-place, even if its path and revision are stable.
            val cacheKey = buildString {
                append(file.absolutePath)
                append('#')
                append(photoRevision)
                append('#')
                append(file.lastModified())
                append('#')
                append(file.length())
            }
            PeerAvatarBitmapCache.get(cacheKey)?.let { return@withContext it }

            try {
                // A fixed 256px ceiling keeps avatar decode cost bounded on
                // high-resolution source photos and is ample for UI scaling.
                val targetPx = 256
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                    return@withContext null
                }

                var sample = 1
                while (
                    bounds.outWidth / sample > targetPx ||
                    bounds.outHeight / sample > targetPx
                ) {
                    sample *= 2
                }

                val decoded = BitmapFactory.decodeFile(
                    file.absolutePath,
                    BitmapFactory.Options().apply { inSampleSize = sample },
                ) ?: return@withContext null

                PeerAvatarBitmapCache.put(cacheKey, decoded)
                decoded
            } catch (_: Exception) {
                null
            }
        }
    }

    val bmp = bitmap
    val imageBitmap = remember(bmp) { bmp?.asImageBitmap() }
    if (imageBitmap != null) {
        Image(
            bitmap = imageBitmap,
            contentDescription = null,
            modifier = modifier
                .size(size)
                .clip(CircleShape),
            contentScale = ContentScale.Crop,
        )
    } else {
        val initial = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "؟"
        Box(
            modifier = modifier
                .size(size)
                .clip(CircleShape)
                .background(avatarColor(name)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = initial,
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = (size.value * 0.42).sp,
            )
        }
    }
}

/**
 * Small process-wide avatar cache. Its budget is capped at 4 MiB and scales
 * down on low-heap devices, preventing repeated disk decoding while keeping
 * this optimization from competing aggressively with the chat message list.
 */
private object PeerAvatarBitmapCache {
    private val maxSizeKb = (Runtime.getRuntime().maxMemory() / 1024L / 32L)
        .coerceIn(1024L, 4L * 1024L)
        .toInt()

    private val cache = object : LruCache<String, Bitmap>(maxSizeKb) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.allocationByteCount / 1024).coerceAtLeast(1)
    }

    fun get(key: String): Bitmap? = cache.get(key)

    fun put(key: String, bitmap: Bitmap) {
        cache.put(key, bitmap)
    }
}

/** Telegram-style deterministic avatar colors. */
private fun avatarColor(name: String): Color {
    val palette = listOf(
        Color(0xFFE17076), // red
        Color(0xFF7BC862), // green
        Color(0xFFF5A623), // orange
        Color(0xFF5AA9E6), // blue
        Color(0xFF9B7EDE), // purple
        Color(0xFF4FC3C3), // teal
        Color(0xFFF27BB5), // pink
    )
    val idx = (name.hashCode() and Int.MAX_VALUE) % palette.size
    return palette[idx]
}
